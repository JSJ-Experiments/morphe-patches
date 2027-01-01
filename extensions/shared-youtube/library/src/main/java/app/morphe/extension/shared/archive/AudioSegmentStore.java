package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Pure-Java append-only staging store for passively captured audio segments and byte ranges.
 *
 * <p>Features:
 * <ul>
 *   <li>Append-only {@code .aseg} files with per-record CRC32 integrity and automatic tail truncation
 *       on crash recovery.</li>
 *   <li>In-memory deduplication for repeated init segments, sequence numbers, and overlapping byte ranges,
 *       with {@code xtags} isolation so dubbed/DRC tracks never interleave.</li>
 *   <li>DRM init-segment rejection so encrypted/paid streams are never staged or exported.</li>
 *   <li>Streaming reassembly for both complete and partial listens (without loading full tracks in RAM).</li>
 *   <li>Quota enforcement with LRU eviction prioritizing server-ACKed tracks first.</li>
 * </ul>
 */
public final class AudioSegmentStore {
    private static final int FILE_MAGIC = 0x4D415544; // "MAUD"
    private static final short FILE_VERSION = 1;
    private static final int FILE_HEADER_BYTES = 16;
    private static final int RECORD_HEADER_BYTES = 42;

    private static final short CONTAINER_WEBM_CODE = 1;
    private static final short CONTAINER_M4A_CODE = 2;

    private static final byte TYPE_INIT_SEG = 1;
    private static final byte TYPE_MEDIA_SEG = 2;
    private static final byte TYPE_BYTE_RANGE = 3;

    private static final String FILE_SUFFIX = ".aseg";
    private static final int STREAM_COPY_BUFFER = 32 * 1024;
    private static final int DRM_PROBE_BYTES = 64 * 1024;
    private static final long HARD_MAX_TRACK_BYTES = 64L * 1024 * 1024;

    public enum WriteOutcome {
        WRITTEN,
        DUPLICATE,
        DRM_REJECTED,
        XTAGS_MISMATCH,
        OVER_TRACK_LIMIT,
        INVALID
    }

    public record TrackSummary(
            String videoId,
            int itag,
            String container,
            long fileBytes,
            long lastAccessMs,
            boolean serverAcked,
            boolean hasInitSeg,
            int segmentCount,
            boolean complete
    ) {}

    public record StoreStats(
            int trackCount,
            long totalBytes,
            int ackedTrackCount,
            long ackedBytes,
            long oldestTrackMs
    ) {}

    /**
     * Callback invoked only after a track is verified assemblable and non-DRM, preventing 0-byte entries.
     */
    public interface StreamConsumer {
        void accept(String container, StreamWriter writer) throws IOException;
    }

    public interface StreamWriter {
        void writeTo(OutputStream out) throws IOException;
    }

    private static final class TrackState {
        final String key;
        final String videoId;
        final int itag;
        final String container;
        final File file;

        long fileBytes;
        long lastAccessMs;
        boolean serverAcked;
        boolean indexLoaded;
        boolean hasMediaInitSeg;
        boolean hasRangeZero;
        long expectedTotalBytes = -1;
        int segmentCount;
        @Nullable
        String lockedXtags;

        final Set<Long> seenSequences = new HashSet<>();
        final Set<Long> seenStartRanges = new HashSet<>();
        final Set<Long> seenStartMs = new HashSet<>();
        // Merged half-open intervals [start, end) for plain HTTP byte-range deduplication.
        final TreeMap<Long, Long> byteRanges = new TreeMap<>();

        TrackState(String key, String videoId, int itag, String container, File file) {
            this.key = key;
            this.videoId = videoId;
            this.itag = itag;
            this.container = container;
            this.file = file;
        }

        boolean isRangeComplete() {
            if (expectedTotalBytes <= 0 || byteRanges.size() != 1) return false;
            Map.Entry<Long, Long> first = byteRanges.firstEntry();
            return first != null && first.getKey() == 0L && first.getValue() >= expectedTotalBytes;
        }
    }

    private record SegmentRecordRef(
            byte type,
            long sequenceNumber,
            long startRange,
            long startMs,
            long durationMs,
            long payloadOffset,
            int payloadLength
    ) {}

    private record ReadResult(List<SegmentRecordRef> records, long validEndOffset) {}

    private final File rootDir;
    private final Map<String, TrackState> tracks = new HashMap<>();
    private final Set<String> drmRejectedKeys = new HashSet<>();
    private final Set<String> ackedVideoIds = new HashSet<>();
    private final CRC32 writeCrc = new CRC32();
    private final byte[] headerWriteBuf = new byte[FILE_HEADER_BYTES + RECORD_HEADER_BYTES];
    private long totalBytes;

    public AudioSegmentStore(File rootDir) {
        this.rootDir = rootDir;
        if (!rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rootDir.mkdirs();
        }
        scanExistingFiles();
    }

    private void scanExistingFiles() {
        File[] files = rootDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (!name.endsWith(FILE_SUFFIX)) continue;
            String base = name.substring(0, name.length() - FILE_SUFFIX.length());
            int dot = base.lastIndexOf('.');
            if (dot <= 0 || dot >= base.length() - 1) continue;
            String videoId = base.substring(0, dot);
            if (!isSafeVideoId(videoId)) continue;
            int itag;
            try {
                itag = Integer.parseInt(base.substring(dot + 1));
            } catch (NumberFormatException ignored) {
                continue;
            }
            String container = AudioItags.containerForItag(itag);
            if (container == null) continue;
            String key = trackKey(videoId, itag);
            TrackState state = new TrackState(key, videoId, itag, container, f);
            state.fileBytes = f.length();
            state.lastAccessMs = f.lastModified();
            state.serverAcked = ackedVideoIds.contains(videoId);
            tracks.put(key, state);
            totalBytes += state.fileBytes;
        }
    }

    public synchronized WriteOutcome writeSegment(UmpAudioTap.CapturedSegment seg, long maxQuotaBytes) throws IOException {
        if (seg == null || !isSafeVideoId(seg.videoId()) || seg.length() <= 0
                || seg.data() == null || seg.length() > seg.data().length) {
            return WriteOutcome.INVALID;
        }
        String container = AudioItags.containerForItag(seg.itag());
        if (container == null) {
            return WriteOutcome.INVALID;
        }
        String key = trackKey(seg.videoId(), seg.itag());
        if (drmRejectedKeys.contains(key)) {
            return WriteOutcome.DRM_REJECTED;
        }

        TrackState track = getOrCreateTrack(key, seg.videoId(), seg.itag(), container);
        ensureIndexLoaded(track);

        // Lock xtags per (videoId, itag) so dubbed or DRC variants never interleave in one file.
        String xtags = seg.xtags() == null ? "" : seg.xtags();
        if (track.lockedXtags == null) {
            if (!xtags.isEmpty() || track.hasMediaInitSeg || track.segmentCount > 0) {
                track.lockedXtags = xtags;
            }
        } else if (!track.lockedXtags.equals(xtags)) {
            return WriteOutcome.XTAGS_MISMATCH;
        }

        if (seg.isInitSeg()) {
            if (DrmDetector.isEncryptedInitSegment(seg.data(), 0, seg.length(), container)) {
                rejectDrmTrack(track);
                return WriteOutcome.DRM_REJECTED;
            }
            if (track.hasMediaInitSeg) {
                touch(track);
                return WriteOutcome.DUPLICATE;
            }
        } else {
            if (isDuplicateMediaSegment(track, seg.sequenceNumber(), seg.startRange(), seg.startMs())) {
                touch(track);
                return WriteOutcome.DUPLICATE;
            }
        }

        long headerOverhead = (track.fileBytes == 0 ? FILE_HEADER_BYTES : 0) + RECORD_HEADER_BYTES;
        long maxTrackBytes = effectiveMaxTrackBytes(maxQuotaBytes);
        if (track.fileBytes + headerOverhead + seg.length() > maxTrackBytes) {
            return WriteOutcome.OVER_TRACK_LIMIT;
        }

        byte type = seg.isInitSeg() ? TYPE_INIT_SEG : TYPE_MEDIA_SEG;
        appendRecord(track, type, seg.sequenceNumber(), seg.startRange(), seg.startMs(), seg.durationMs(),
                seg.data(), 0, seg.length());

        if (track.lockedXtags == null) {
            track.lockedXtags = xtags;
        }
        if (seg.isInitSeg()) {
            track.hasMediaInitSeg = true;
        } else {
            recordSeenMediaKeys(track, seg.sequenceNumber(), seg.startRange(), seg.startMs());
            track.segmentCount++;
        }

        enforceQuotaLocked(maxQuotaBytes, key);
        return WriteOutcome.WRITTEN;
    }

    /**
     * Appends only the non-overlapping slices of a plain HTTP byte-range chunk.
     */
    public synchronized WriteOutcome writeByteRange(String videoId, int itag, long startRange,
                                                    long totalContentLength, byte[] data, int offset, int length,
                                                    long maxQuotaBytes) throws IOException {
        if (!isSafeVideoId(videoId) || startRange < 0 || data == null || offset < 0 || length <= 0
                || offset + length > data.length) {
            return WriteOutcome.INVALID;
        }
        String container = AudioItags.containerForItag(itag);
        if (container == null) {
            return WriteOutcome.INVALID;
        }
        String key = trackKey(videoId, itag);
        if (drmRejectedKeys.contains(key)) {
            return WriteOutcome.DRM_REJECTED;
        }

        TrackState track = getOrCreateTrack(key, videoId, itag, container);
        ensureIndexLoaded(track);

        if (totalContentLength > 0) {
            track.expectedTotalBytes = totalContentLength;
        }

        if (startRange == 0 && !track.hasRangeZero) {
            if (DrmDetector.isEncryptedInitSegment(data, offset, Math.min(length, DRM_PROBE_BYTES), container)) {
                rejectDrmTrack(track);
                return WriteOutcome.DRM_REJECTED;
            }
        }

        long rangeStart = startRange;
        long rangeEnd = startRange + length;
        List<long[]> uncovered = computeUncoveredSlices(track.byteRanges, rangeStart, rangeEnd);
        if (uncovered.isEmpty()) {
            touch(track);
            return WriteOutcome.DUPLICATE;
        }

        long maxTrackBytes = effectiveMaxTrackBytes(maxQuotaBytes);
        long addedEstimate = (track.fileBytes == 0 ? FILE_HEADER_BYTES : 0);
        for (long[] slice : uncovered) {
            addedEstimate += RECORD_HEADER_BYTES + (slice[1] - slice[0]);
        }
        if (track.fileBytes + addedEstimate > maxTrackBytes) {
            return WriteOutcome.OVER_TRACK_LIMIT;
        }

        for (long[] slice : uncovered) {
            long s = slice[0];
            int sliceLen = (int) (slice[1] - s);
            int sliceOff = offset + (int) (s - rangeStart);
            appendRecord(track, TYPE_BYTE_RANGE, -1, s, -1, 0, data, sliceOff, sliceLen);
            addInterval(track.byteRanges, s, slice[1]);
            track.segmentCount++;
            if (s == 0) {
                track.hasRangeZero = true;
            }
        }

        enforceQuotaLocked(maxQuotaBytes, key);
        return WriteOutcome.WRITTEN;
    }

    public synchronized boolean hasTrack(String videoId) {
        for (TrackState t : tracks.values()) {
            if (t.videoId.equals(videoId) && t.fileBytes > FILE_HEADER_BYTES) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    public synchronized TrackSummary getBestTrackSummary(String videoId) {
        TrackState best = findBestTrack(videoId);
        if (best == null) return null;
        ensureIndexLoadedQuiet(best);
        return toSummary(best);
    }

    /**
     * Returns one best track candidate per {@code videoId} (largest/most complete first)
     * using cached file metadata without performing full-file CRC scans under the store lock.
     */
    public synchronized List<TrackSummary> listBestTracksFast() {
        Map<String, TrackState> bestByVideo = new HashMap<>();
        for (TrackState t : tracks.values()) {
            if (t.fileBytes <= FILE_HEADER_BYTES) continue;
            TrackState cur = bestByVideo.get(t.videoId);
            if (cur == null || isBetterCandidate(t, cur)) {
                bestByVideo.put(t.videoId, t);
            }
        }
        List<TrackSummary> result = new ArrayList<>(bestByVideo.size());
        for (TrackState t : bestByVideo.values()) {
            result.add(toSummary(t));
        }
        result.sort(Comparator.comparingLong(TrackSummary::lastAccessMs).reversed());
        return result;
    }

    public synchronized StoreStats getStats() {
        int acked = 0;
        long ackedBytes = 0L;
        long oldest = 0L;
        for (TrackState t : tracks.values()) {
            if (t.serverAcked) {
                acked++;
                ackedBytes += t.fileBytes;
            }
            if (t.lastAccessMs > 0 && (oldest == 0L || t.lastAccessMs < oldest)) {
                oldest = t.lastAccessMs;
            }
        }
        return new StoreStats(tracks.size(), totalBytes, acked, ackedBytes, oldest);
    }

    public synchronized void markServerAcked(String videoId) {
        ackedVideoIds.add(videoId);
        for (TrackState t : tracks.values()) {
            if (t.videoId.equals(videoId)) {
                t.serverAcked = true;
            }
        }
    }

    public synchronized void deleteVideo(String videoId) {
        List<String> keysToRemove = new ArrayList<>();
        for (TrackState t : tracks.values()) {
            if (t.videoId.equals(videoId)) {
                keysToRemove.add(t.key);
            }
        }
        for (String key : keysToRemove) {
            TrackState t = tracks.remove(key);
            if (t != null) {
                deleteTrackFile(t);
            }
        }
    }

    public synchronized void enforceQuota(long maxQuotaBytes) {
        enforceQuotaLocked(maxQuotaBytes, null);
    }

    public synchronized void clear() {
        for (TrackState t : tracks.values()) {
            //noinspection ResultOfMethodCallIgnored
            t.file.delete();
        }
        tracks.clear();
        drmRejectedKeys.clear();
        ackedVideoIds.clear();
        totalBytes = 0;
    }

    /**
     * Reassembles the best staged audio track for {@code videoId} into {@code out}.
     *
     * @return The container extension ({@code "webm"} or {@code "m4a"}) if assembled, or {@code null}.
     */
    @Nullable
    public synchronized String assembleBest(String videoId, OutputStream out) throws IOException {
        TrackState best = findBestTrack(videoId);
        if (best == null) return null;
        return assemble(best.videoId, best.itag, out) ? best.container : null;
    }

    /**
     * Validates a staged track (including DRM check on the assembled header) before invoking
     * {@code consumer}, so callers like ZIP export never create empty or corrupt entries.
     */
    public synchronized boolean exportTrack(String videoId, int itag, StreamConsumer consumer) throws IOException {
        TrackState track = tracks.get(trackKey(videoId, itag));
        if (track == null || !track.file.isFile() || track.file.length() <= FILE_HEADER_BYTES) {
            return false;
        }
        AssemblyPlan plan = buildAssemblyPlan(track);
        if (plan == null) {
            return false;
        }
        consumer.accept(track.container, out -> executeAssemblyPlan(track.file, plan, out));
        return true;
    }

    /**
     * Reassembles staged segments/byte-ranges for {@code (videoId, itag)} into a valid playable stream.
     */
    public synchronized boolean assemble(String videoId, int itag, OutputStream out) throws IOException {
        TrackState track = tracks.get(trackKey(videoId, itag));
        if (track == null || !track.file.isFile() || track.file.length() <= FILE_HEADER_BYTES) {
            return false;
        }
        AssemblyPlan plan = buildAssemblyPlan(track);
        if (plan == null) {
            return false;
        }
        executeAssemblyPlan(track.file, plan, out);
        return true;
    }

    private record CopySpan(long fileOffset, int length) {}

    private record AssemblyPlan(List<CopySpan> spans) {}

    @Nullable
    private AssemblyPlan buildAssemblyPlan(TrackState track) throws IOException {
        ReadResult read = readValidRecords(track.file);
        if (read.records.isEmpty()) {
            return null;
        }

        SegmentRecordRef initSeg = null;
        List<SegmentRecordRef> mediaSegs = new ArrayList<>();
        List<SegmentRecordRef> byteRangeSegs = new ArrayList<>();
        for (SegmentRecordRef r : read.records) {
            if (r.type == TYPE_INIT_SEG) {
                if (initSeg == null) initSeg = r;
            } else if (r.type == TYPE_MEDIA_SEG) {
                mediaSegs.add(r);
            } else if (r.type == TYPE_BYTE_RANGE) {
                byteRangeSegs.add(r);
            }
        }

        List<CopySpan> spans = new ArrayList<>();
        if (initSeg != null && !mediaSegs.isEmpty()) {
            mediaSegs.sort(MEDIA_SEGMENT_ORDER);
            spans.add(new CopySpan(initSeg.payloadOffset, initSeg.payloadLength));
            Set<Long> emittedSeq = new HashSet<>();
            Set<Long> emittedRange = new HashSet<>();
            for (SegmentRecordRef seg : mediaSegs) {
                if (seg.sequenceNumber >= 0 && !emittedSeq.add(seg.sequenceNumber)) continue;
                if (seg.sequenceNumber < 0 && seg.startRange >= 0 && !emittedRange.add(seg.startRange)) continue;
                spans.add(new CopySpan(seg.payloadOffset, seg.payloadLength));
            }
        } else if (!byteRangeSegs.isEmpty()) {
            byteRangeSegs.sort(Comparator.comparingLong(SegmentRecordRef::startRange)
                    .thenComparingLong(SegmentRecordRef::payloadOffset));
            if (byteRangeSegs.get(0).startRange != 0L) {
                return null;
            }
            long cursor = 0;
            for (SegmentRecordRef seg : byteRangeSegs) {
                if (seg.startRange > cursor) {
                    break;
                }
                long segEnd = seg.startRange + seg.payloadLength;
                if (segEnd <= cursor) {
                    continue;
                }
                long skip = cursor - seg.startRange;
                int toWrite = (int) (segEnd - cursor);
                spans.add(new CopySpan(seg.payloadOffset + skip, toWrite));
                cursor = segEnd;
            }
            if (cursor <= 0) {
                return null;
            }
            // Re-verify DRM across up to DRM_PROBE_BYTES of the assembled contiguous prefix (catches chunked moov).
            if (isAssembledPrefixEncrypted(track.file, spans, track.container)) {
                rejectDrmTrack(track);
                return null;
            }
        } else {
            return null;
        }
        return new AssemblyPlan(spans);
    }

    private static boolean isAssembledPrefixEncrypted(File file, List<CopySpan> spans, String container)
            throws IOException {
        int probeLen = 0;
        for (CopySpan s : spans) {
            probeLen += s.length;
            if (probeLen >= DRM_PROBE_BYTES) {
                probeLen = DRM_PROBE_BYTES;
                break;
            }
        }
        if (probeLen < 8) return false;
        byte[] prefix = new byte[probeLen];
        int filled = 0;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            for (CopySpan span : spans) {
                if (filled >= probeLen) break;
                int toRead = Math.min(span.length, probeLen - filled);
                raf.seek(span.fileOffset);
                raf.readFully(prefix, filled, toRead);
                filled += toRead;
            }
        }
        return DrmDetector.isEncryptedInitSegment(prefix, 0, filled, container);
    }

    private static void executeAssemblyPlan(File file, AssemblyPlan plan, OutputStream out) throws IOException {
        byte[] copyBuf = new byte[STREAM_COPY_BUFFER];
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            for (CopySpan span : plan.spans) {
                copySlice(raf, span.fileOffset, span.length, out, copyBuf);
            }
        }
        out.flush();
    }

    /**
     * Strict total order for SABR/UMP media segments (satisfies TimSort transitivity).
     */
    private static final Comparator<SegmentRecordRef> MEDIA_SEGMENT_ORDER = (a, b) -> {
        boolean aHasSeq = a.sequenceNumber >= 0;
        boolean bHasSeq = b.sequenceNumber >= 0;
        if (aHasSeq != bHasSeq) return aHasSeq ? -1 : 1;
        if (aHasSeq) {
            int cmp = Long.compare(a.sequenceNumber, b.sequenceNumber);
            if (cmp != 0) return cmp;
        }

        boolean aHasRange = a.startRange >= 0;
        boolean bHasRange = b.startRange >= 0;
        if (aHasRange != bHasRange) return aHasRange ? -1 : 1;
        if (aHasRange) {
            int cmp = Long.compare(a.startRange, b.startRange);
            if (cmp != 0) return cmp;
        }

        boolean aHasMs = a.startMs >= 0;
        boolean bHasMs = b.startMs >= 0;
        if (aHasMs != bHasMs) return aHasMs ? -1 : 1;
        if (aHasMs) {
            int cmp = Long.compare(a.startMs, b.startMs);
            if (cmp != 0) return cmp;
        }

        return Long.compare(a.payloadOffset, b.payloadOffset);
    };

    private void appendRecord(TrackState track, byte type, long seq, long startRange, long startMs, long durationMs,
                              byte[] data, int offset, int length) throws IOException {
        if (!rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rootDir.mkdirs();
        }
        long preLength = track.fileBytes;
        boolean writeHeader = (preLength == 0);
        writeCrc.reset();
        writeCrc.update(data, offset, length);
        int crcValue = (int) writeCrc.getValue();

        int hdrPos = 0;
        if (writeHeader) {
            putInt(headerWriteBuf, hdrPos, FILE_MAGIC); hdrPos += 4;
            putShort(headerWriteBuf, hdrPos, FILE_VERSION); hdrPos += 2;
            putShort(headerWriteBuf, hdrPos, AudioItags.CONTAINER_WEBM.equals(track.container)
                    ? CONTAINER_WEBM_CODE : CONTAINER_M4A_CODE); hdrPos += 2;
            putInt(headerWriteBuf, hdrPos, track.itag); hdrPos += 4;
            putInt(headerWriteBuf, hdrPos, 0); hdrPos += 4;
        }
        headerWriteBuf[hdrPos++] = type;
        headerWriteBuf[hdrPos++] = 0;
        putLong(headerWriteBuf, hdrPos, seq); hdrPos += 8;
        putLong(headerWriteBuf, hdrPos, startRange); hdrPos += 8;
        putLong(headerWriteBuf, hdrPos, startMs); hdrPos += 8;
        putLong(headerWriteBuf, hdrPos, durationMs); hdrPos += 8;
        putInt(headerWriteBuf, hdrPos, length); hdrPos += 4;
        putInt(headerWriteBuf, hdrPos, crcValue); hdrPos += 4;

        try (FileOutputStream out = new FileOutputStream(track.file, true)) {
            out.write(headerWriteBuf, 0, hdrPos);
            out.write(data, offset, length);
        } catch (IOException ex) {
            // Roll back any partial write so future appends are never placed after a corrupt tail.
            truncateFileQuietly(track.file, preLength);
            throw ex;
        }

        long delta = hdrPos + (long) length;
        track.fileBytes += delta;
        totalBytes += delta;
        touch(track);
    }

    private TrackState getOrCreateTrack(String key, String videoId, int itag, String container) {
        TrackState track = tracks.get(key);
        if (track == null) {
            File file = new File(rootDir, videoId + "." + itag + FILE_SUFFIX);
            track = new TrackState(key, videoId, itag, container, file);
            track.serverAcked = ackedVideoIds.contains(videoId);
            track.indexLoaded = !file.exists();
            tracks.put(key, track);
        }
        return track;
    }

    private void ensureIndexLoaded(TrackState track) throws IOException {
        if (track.indexLoaded) return;
        track.indexLoaded = true;
        if (!track.file.isFile()) {
            reconcileFileBytes(track, 0L);
            return;
        }
        long physicalLen = track.file.length();
        if (physicalLen == 0) {
            reconcileFileBytes(track, 0L);
            return;
        }
        ReadResult read = readValidRecords(track.file);
        // Truncate any crash-corrupted tail before future appends so new records remain readable.
        if (read.validEndOffset < physicalLen) {
            truncateFileQuietly(track.file, read.validEndOffset);
        }
        reconcileFileBytes(track, read.validEndOffset);

        for (SegmentRecordRef r : read.records) {
            if (r.type == TYPE_INIT_SEG) {
                track.hasMediaInitSeg = true;
            } else if (r.type == TYPE_MEDIA_SEG) {
                recordSeenMediaKeys(track, r.sequenceNumber, r.startRange, r.startMs);
                track.segmentCount++;
            } else if (r.type == TYPE_BYTE_RANGE) {
                addInterval(track.byteRanges, r.startRange, r.startRange + r.payloadLength);
                if (r.startRange == 0) track.hasRangeZero = true;
                track.segmentCount++;
            }
        }
    }

    private void reconcileFileBytes(TrackState track, long newLen) {
        long delta = newLen - track.fileBytes;
        track.fileBytes = newLen;
        totalBytes = Math.max(0, totalBytes + delta);
    }

    private static void truncateFileQuietly(File file, long length) {
        if (length <= 0) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
            raf.setLength(length);
        } catch (IOException ignored) {
        }
    }

    private void ensureIndexLoadedQuiet(TrackState track) {
        try {
            ensureIndexLoaded(track);
        } catch (IOException ignored) {
        }
    }

    private ReadResult readValidRecords(File file) throws IOException {
        List<SegmentRecordRef> records = new ArrayList<>();
        long fileLen = file.length();
        if (fileLen < FILE_HEADER_BYTES) {
            return new ReadResult(records, 0L);
        }

        long validEnd = 0L;
        byte[] crcBuf = new byte[STREAM_COPY_BUFFER];
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file), 16384))) {
            int magic = in.readInt();
            short version = in.readShort();
            in.readShort(); // container code
            in.readInt();   // itag
            in.readInt();   // reserved
            if (magic != FILE_MAGIC || version != FILE_VERSION) {
                return new ReadResult(records, 0L);
            }

            long offset = FILE_HEADER_BYTES;
            validEnd = FILE_HEADER_BYTES;
            CRC32 crc = new CRC32();
            while (offset + RECORD_HEADER_BYTES <= fileLen) {
                byte type = in.readByte();
                in.readByte(); // flags
                long seq = in.readLong();
                long startRange = in.readLong();
                long startMs = in.readLong();
                long durationMs = in.readLong();
                int payloadLen = in.readInt();
                int expectedCrc = in.readInt();
                offset += RECORD_HEADER_BYTES;

                if (payloadLen < 0 || offset + payloadLen > fileLen) {
                    break; // Truncated trailing record after crash.
                }

                long payloadStart = offset;
                crc.reset();
                int remaining = payloadLen;
                while (remaining > 0) {
                    int read = in.read(crcBuf, 0, Math.min(remaining, crcBuf.length));
                    if (read < 0) {
                        return new ReadResult(records, validEnd);
                    }
                    crc.update(crcBuf, 0, read);
                    remaining -= read;
                }
                offset += payloadLen;

                if ((int) crc.getValue() != expectedCrc) {
                    break; // Corrupted trailing record.
                }
                records.add(new SegmentRecordRef(type, seq, startRange, startMs, durationMs, payloadStart, payloadLen));
                validEnd = offset;
            }
        } catch (EOFException ignored) {
            // Trailing partial write ignored safely.
        }
        return new ReadResult(records, validEnd);
    }

    private void rejectDrmTrack(TrackState track) {
        drmRejectedKeys.add(track.key);
        tracks.remove(track.key);
        deleteTrackFile(track);
    }

    private void deleteTrackFile(TrackState track) {
        if (!track.file.exists() || track.file.delete()) {
            totalBytes = Math.max(0, totalBytes - track.fileBytes);
            track.fileBytes = 0;
        }
    }

    private void enforceQuotaLocked(long maxQuotaBytes, @Nullable String protectKey) {
        if (maxQuotaBytes <= 0 || totalBytes <= maxQuotaBytes) {
            return;
        }
        List<TrackState> candidates = new ArrayList<>(tracks.values());
        // Evict server-ACKed tracks first, then oldest lastAccessMs first.
        candidates.sort((a, b) -> {
            if (a.serverAcked != b.serverAcked) {
                return a.serverAcked ? -1 : 1;
            }
            return Long.compare(a.lastAccessMs, b.lastAccessMs);
        });

        for (TrackState candidate : candidates) {
            if (totalBytes <= maxQuotaBytes) break;
            if (candidate.key.equals(protectKey)) continue;
            tracks.remove(candidate.key);
            deleteTrackFile(candidate);
        }
    }

    @Nullable
    private TrackState findBestTrack(String videoId) {
        TrackState best = null;
        for (TrackState t : tracks.values()) {
            if (!t.videoId.equals(videoId) || t.fileBytes <= FILE_HEADER_BYTES) continue;
            if (best == null || isBetterCandidate(t, best)) {
                best = t;
            }
        }
        return best;
    }

    private static boolean isBetterCandidate(TrackState candidate, TrackState current) {
        if (candidate.isRangeComplete() != current.isRangeComplete()) {
            return candidate.isRangeComplete();
        }
        return candidate.fileBytes > current.fileBytes;
    }

    private static TrackSummary toSummary(TrackState t) {
        return new TrackSummary(
                t.videoId,
                t.itag,
                t.container,
                t.fileBytes,
                t.lastAccessMs,
                t.serverAcked,
                t.hasMediaInitSeg || t.hasRangeZero,
                t.segmentCount,
                t.isRangeComplete()
        );
    }

    private static boolean isDuplicateMediaSegment(TrackState track, long seq, long startRange, long startMs) {
        if (seq >= 0) {
            return track.seenSequences.contains(seq);
        }
        if (startRange >= 0) {
            return track.seenStartRanges.contains(startRange);
        }
        if (startMs >= 0) {
            return track.seenStartMs.contains(startMs);
        }
        return false;
    }

    private static void recordSeenMediaKeys(TrackState track, long seq, long startRange, long startMs) {
        if (seq >= 0) track.seenSequences.add(seq);
        if (startRange >= 0) track.seenStartRanges.add(startRange);
        if (startMs >= 0) track.seenStartMs.add(startMs);
    }

    private static List<long[]> computeUncoveredSlices(TreeMap<Long, Long> existing, long start, long end) {
        List<long[]> uncovered = new ArrayList<>(2);
        long cursor = start;
        Map.Entry<Long, Long> entry = existing.floorEntry(start);
        if (entry != null && entry.getValue() > cursor) {
            cursor = entry.getValue();
        }
        for (Map.Entry<Long, Long> next : existing.tailMap(start, false).entrySet()) {
            if (cursor >= end) break;
            if (next.getKey() > cursor) {
                uncovered.add(new long[]{cursor, Math.min(end, next.getKey())});
            }
            if (next.getValue() > cursor) {
                cursor = next.getValue();
            }
        }
        if (cursor < end) {
            uncovered.add(new long[]{cursor, end});
        }
        return uncovered;
    }

    private static void addInterval(TreeMap<Long, Long> map, long start, long end) {
        if (end <= start) return;
        long newStart = start;
        long newEnd = end;
        Map.Entry<Long, Long> floor = map.floorEntry(start);
        if (floor != null && floor.getValue() >= start) {
            newStart = floor.getKey();
            newEnd = Math.max(newEnd, floor.getValue());
            map.remove(floor.getKey());
        }
        while (true) {
            Map.Entry<Long, Long> ceil = map.ceilingEntry(newStart);
            if (ceil == null || ceil.getKey() > newEnd) break;
            newEnd = Math.max(newEnd, ceil.getValue());
            map.remove(ceil.getKey());
        }
        map.put(newStart, newEnd);
    }

    private static void copySlice(RandomAccessFile raf, long offset, int length,
                                  OutputStream out, byte[] buf) throws IOException {
        raf.seek(offset);
        int remaining = length;
        while (remaining > 0) {
            int read = raf.read(buf, 0, Math.min(remaining, buf.length));
            if (read < 0) throw new EOFException("Unexpected EOF during audio assembly");
            out.write(buf, 0, read);
            remaining -= read;
        }
    }

    private static long effectiveMaxTrackBytes(long maxQuotaBytes) {
        if (maxQuotaBytes <= 0) return HARD_MAX_TRACK_BYTES;
        return Math.min(HARD_MAX_TRACK_BYTES, Math.max(4L * 1024 * 1024, maxQuotaBytes / 2));
    }

    private static void touch(TrackState track) {
        track.lastAccessMs = System.currentTimeMillis();
    }

    private static String trackKey(String videoId, int itag) {
        return videoId + "." + itag;
    }

    static boolean isSafeVideoId(@Nullable String videoId) {
        if (videoId == null || videoId.isEmpty() || videoId.length() > 32) return false;
        for (int i = 0; i < videoId.length(); i++) {
            char c = videoId.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static void putShort(byte[] b, int off, short v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static void putLong(byte[] b, int off, long v) {
        putInt(b, off, (int) (v >>> 32));
        putInt(b, off + 4, (int) v);
    }
}
