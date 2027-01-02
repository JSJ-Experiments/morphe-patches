package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

import java.io.File;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.shared.patches.MediaHttpRequest;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * Passive, read-only audio stream tap for both SABR/UMP (via {@code mediaRequestPatch}) and
 * plain HTTP range streams (via {@code SpoofVideoStreamsPatch}).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Never alters requests, headers, buffers, or playback behavior.</li>
 *   <li>Lock-free reads on Cronet/streaming threads with zero-copy video skipping.</li>
 *   <li>All disk I/O runs on a single low-priority background thread behind a strictly bounded,
 *       drop-on-full queue so playback threads can never stall or OOM.</li>
 * </ul>
 */
@SuppressWarnings("unused")
public final class StreamAudioCapture {
    private static final String PATH_VIDEOPLAYBACK = "/videoplayback";
    private static final String PATH_INITPLAYBACK = "/initplayback";
    private static final String HOST_GOOGLEVIDEO = ".googlevideo.com";

    private static final int MAX_SINGLE_SEGMENT_BYTES = 4 * 1024 * 1024;
    private static final int QUEUE_CAPACITY = 64;
    private static final long MAX_QUEUED_BYTES = 16L * 1024 * 1024;
    private static final int PLAIN_CHUNK_FLUSH_BYTES = 64 * 1024;
    private static final int MAX_TRACKED_DURATIONS = 256;
    private static final int MAX_STREAM_URL_IDS = 128;

    private static final ThreadPoolExecutor audioIo = new ThreadPoolExecutor(
            0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(QUEUE_CAPACITY),
            new LowPriorityThreadFactory());

    private static final AtomicLong queuedBytes = new AtomicLong();
    private static final AtomicLong clearEpoch = new AtomicLong();
    private static final AtomicBoolean pendingClear = new AtomicBoolean();
    private static final Set<String> pendingDeletes = ConcurrentHashMap.newKeySet();

    // Lock-free weak-identity map for active SABR/UMP taps, drained via ReferenceQueue.
    private static final ReferenceQueue<Object> tapRefQueue = new ReferenceQueue<>();
    private static final ConcurrentHashMap<Object, UmpAudioTap> sabrTaps = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Object, UmpAudioTap> onesieTaps = new ConcurrentHashMap<>();
    private static final ThreadLocal<LookupKey> lookupKeyOnThread = ThreadLocal.withInitial(LookupKey::new);

    // Plain HTTP stream tap per CronetDataSource thread (a plain request is opened and read on one thread).
    private static final ThreadLocal<PlainStreamTap> plainTapOnThread = new ThreadLocal<>();

    // Lock-free concurrent caches (no exclusive lock on Cronet hot-path reads).
    private static final ConcurrentHashMap<String, Long> knownDurationsMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> streamUrlIdToVideoId = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> completeRanks = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> tagKeys = new ConcurrentHashMap<>();
    private static final Set<String> durationRejectedVideoIds = ConcurrentHashMap.newKeySet();

    @Nullable
    private static volatile AudioSegmentStore store;

    /**
     * Weak identity key for {@link #sabrTaps}.
     */
    private static final class WeakIdentityKey extends WeakReference<Object> {
        final int hash;

        WeakIdentityKey(Object referent, ReferenceQueue<Object> queue) {
            super(referent, queue);
            this.hash = System.identityHashCode(referent);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            Object mine = get();
            if (mine == null) return false;
            if (obj instanceof WeakIdentityKey other) {
                return mine == other.get();
            }
            if (obj instanceof LookupKey lookup) {
                return mine == lookup.target;
            }
            return false;
        }
    }

    /**
     * Zero-allocation per-thread lookup probe matching {@link WeakIdentityKey}.
     */
    private static final class LookupKey {
        @Nullable
        Object target;
        int hash;

        LookupKey set(Object target) {
            this.target = target;
            this.hash = System.identityHashCode(target);
            return this;
        }

        void clear() {
            this.target = null;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (obj instanceof WeakIdentityKey weak) {
                return target != null && target == weak.get();
            }
            return false;
        }
    }

    private interface AccountedTask extends Runnable {
        long accountedBytes();
    }

    private static final class LowPriorityThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "morphe-archive-audio");
            t.setDaemon(true);
            t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
            return t;
        }
    }

    private static final class PlainStreamTap {
        @Nullable
        UmpAudioTap umpTap;
        StreamMetrics pendingMetrics;
        UmpAudioTap.Sink pendingSink;
        boolean reportedFormat;
        @Nullable
        final String videoId;
        final int itag;
        final long contentLength;
        String tags;
        StreamTelemetry telemetry;
        long nextRangeOffset;
        @Nullable
        byte[] staging;
        int stagingLen;
        long stagingStartOffset;
        int readStartPosition;

        PlainStreamTap(StreamMetrics metrics, UmpAudioTap.Sink sink, String hint) {
            pendingMetrics = metrics;
            pendingSink = sink;
            this.videoId = hint;
            this.itag = -1;
            this.contentLength = -1;
        }

        PlainStreamTap(String videoId, int itag, long startOffset, long contentLength, boolean capture) {
            this.umpTap = null;
            this.videoId = videoId;
            this.itag = itag;
            this.nextRangeOffset = startOffset;
            this.stagingStartOffset = startOffset;
            this.contentLength = contentLength;
            if (capture) this.staging = new byte[PLAIN_CHUNK_FLUSH_BYTES];
        }
    }

    private StreamAudioCapture() {
    }

    public static boolean isEnabled() {
        return ListeningArchive.enabled() && SharedYouTubeSettings.ARCHIVE_AUDIO.get();
    }

    static long getMaxDurationMs() {
        int minutes = SharedYouTubeSettings.ARCHIVE_MAX_MINUTES.get();
        if (minutes <= 0) return 0L; // 0 = unlimited
        return Math.min(minutes, 1440) * 60_000L;
    }

    static long getMaxQuotaBytes() {
        int mb = Math.max(16, Math.min(4096, SharedYouTubeSettings.ARCHIVE_AUDIO_MAX_MB.get()));
        return mb * 1024L * 1024L;
    }

    @Nullable
    public static AudioSegmentStore getStore() {
        AudioSegmentStore current = store;
        if (current != null) return current;
        synchronized (StreamAudioCapture.class) {
            if (store == null) {
                File dir = new File(Utils.getContext().getNoBackupFilesDir(), "archive-audio");
                store = new AudioSegmentStore(dir);
            }
            return store;
        }
    }

    static void refreshServerSnapshot() {
        completeRanks.clear();
    }

    static void markServerKnown(String videoId, String variant, int itag) {
        if (!AudioSegmentStore.isSafeVideoId(videoId) || !AudioItags.isAudioItag(itag)) return;
        if (completeRanks.size() >= 4096) completeRanks.clear();
        completeRanks.merge(variant.isEmpty() ? videoId : videoId + "." + variant, AudioItags.rank(itag), Math::max);
    }

    // Unknown descriptors are fingerprinted on the audio worker, never on Cronet.
    private static String keyForTags(String tags) {
        if (tags == null || tags.isEmpty()) return "";
        if (tagKeys.size() >= 256) tagKeys.clear();
        return tagKeys.computeIfAbsent(tags, AudioItags::trackKey);
    }

    static boolean covered(String videoId, String tags, int itag) {
        if (completeRanks.isEmpty()) return false;
        String variant = tags == null || tags.isEmpty() ? "" : tagKeys.get(tags);
        return variant != null && completeRanks.getOrDefault(variant.isEmpty() ? videoId : videoId + "." + variant, -1) >= AudioItags.rank(itag);
    }

    /**
     * Records a video's duration (in ms) from playback ticks; if it exceeds the configured duration cap,
     * immediately rejects further capture and purges any partial staging for that track.
     */
    public static void updateKnownDuration(String videoId, long durationMs) {
        if (!AudioSegmentStore.isSafeVideoId(videoId) || durationMs <= 0) return;
        if (knownDurationsMs.size() >= MAX_TRACKED_DURATIONS) {
            knownDurationsMs.clear();
        }
        knownDurationsMs.put(videoId, durationMs);
        long maxMs = getMaxDurationMs();
        if (maxMs > 0 && durationMs > maxMs) {
            rejectForDuration(videoId);
        } else {
            durationRejectedVideoIds.remove(videoId);
            long epoch = clearEpoch.get();
            submitControl(() -> {
                AudioSegmentStore current = store;
                if (current != null && clearEpoch.get() == epoch) current.noteDuration(videoId, durationMs);
            });
        }
    }

    private static void rejectForDuration(String videoId) {
        if (durationRejectedVideoIds.size() >= MAX_TRACKED_DURATIONS) {
            durationRejectedVideoIds.clear();
        }
        if (durationRejectedVideoIds.add(videoId)) {
            pendingDeletes.add(videoId);
            submitControl(StreamAudioCapture::drainPendingMaintenance);
        }
    }

    /**
     * Passively associates a plain googlevideo stream URL's {@code id} parameter with its 11-char {@code videoId}.
     */
    public static void registerStreamUrl(@Nullable String url, @Nullable String videoId) {
        if (url == null || !BaseVideoInformation.isVideoId(videoId)) return;
        String streamId = extractQueryParam(url, "id");
        if (streamId != null && !streamId.isEmpty()) {
            if (streamUrlIdToVideoId.size() >= MAX_STREAM_URL_IDS) {
                streamUrlIdToVideoId.clear();
            }
            streamUrlIdToVideoId.put(streamId, videoId);
        }
    }

    public static void clear() {
        clearEpoch.incrementAndGet();
        sabrTaps.clear();
        onesieTaps.clear();
        drainStaleTaps();
        durationRejectedVideoIds.clear();
        completeRanks.clear();
        tagKeys.clear();
        pendingDeletes.clear();

        // Drain queued write tasks and release their accounted bytes so clear() can never be dropped.
        List<Runnable> dropped = new ArrayList<>();
        audioIo.getQueue().drainTo(dropped);
        for (Runnable r : dropped) {
            if (r instanceof AccountedTask task) {
                queuedBytes.addAndGet(-task.accountedBytes());
            }
        }
        pendingClear.set(true);
        submitControl(StreamAudioCapture::drainPendingMaintenance);
    }

    // region NetFetch SABR / UMP / Onesie injection points (strictly read-only)

    /**
     * Injection point ({@code MediaRequestPatch.hookMediaRequest}, {@code replacesRequest = false}).
     */
    public static void onMediaRequest(@Nullable MediaHttpRequest request, @Nullable Object callbacks) {
        ListeningArchive.activate();
        if (request == null || callbacks == null || !isEnabled()) {
            return;
        }
        try {
            String url = request.patch_getUrl();
            if (!isUmpMediaUrl(url) || isOnesie(url)) {
                return;
            }
            drainStaleTaps();
            String authoritativeHint = resolveAuthoritativeVideoId(url);
            UmpAudioTap tap = new UmpAudioTap(
                    StreamAudioCapture::acceptAudioSegment,
                    umpSink(url),
                    MAX_SINGLE_SEGMENT_BYTES,
                    authoritativeHint, StreamTelemetry.open(url, umpTransport(url), authoritativeHint)
            );
            sabrTaps.put(new WeakIdentityKey(callbacks, tapRefQueue), tap);
        } catch (Exception ex) {
            Logger.printDebug(() -> "Archive onMediaRequest skipped: " + ex.getClass().getSimpleName());
        }
    }

    /**
     * Injection point ({@code MediaRequestPatch.hookMediaResponseChunk}).
     */
    public static void onMediaResponseChunk(@Nullable Object callbacks, @Nullable ByteBuffer chunk) {
        if (callbacks == null || chunk == null || sabrTaps.isEmpty()) {
            return;
        }
        if (!isEnabled()) {
            removeTap(callbacks);
            return;
        }
        UmpAudioTap tap = getTap(callbacks);
        if (tap == null) {
            return;
        }
        try {
            tap.feed(chunk);
        } catch (Exception ex) {
            removeTap(callbacks);
            Logger.printDebug(() -> "Archive UMP tap detached: " + ex.getClass().getSimpleName());
        }
    }

    @Nullable
    private static UmpAudioTap getTap(Object callbacks) {
        LookupKey probe = lookupKeyOnThread.get().set(callbacks);
        try {
            return sabrTaps.get(probe);
        } finally {
            probe.clear();
        }
    }

    private static void removeTap(Object callbacks) {
        LookupKey probe = lookupKeyOnThread.get().set(callbacks);
        try {
            sabrTaps.remove(probe);
        } finally {
            probe.clear();
        }
    }

    private static void drainStaleTaps() {
        Reference<?> ref;
        while ((ref = tapRefQueue.poll()) != null) {
            sabrTaps.remove(ref);
            onesieTaps.remove(ref);
        }
    }

    private static boolean isOnesie(String url) {
        if (url == null || !url.contains(PATH_INITPLAYBACK)) return false;
        int end = findGoogleVideoHostEnd(url);
        return end >= 0 && matchesPath(url, end, PATH_INITPLAYBACK);
    }

    /** One observer per request, including reads after the initial player response. */
    public static void onCronetStart(Object request, String url) {
        try {
            if (!isOnesie(url) || !isEnabled()) return;
            drainStaleTaps();
            if (onesieTaps.size() >= 8) return;
            String hint = resolveAuthoritativeVideoId(url);
            var guard = ListeningArchive.guard();
            if (!guard.valid()) return;
            onesieTaps.put(new WeakIdentityKey(request, tapRefQueue), new UmpAudioTap(
                    StreamAudioCapture::acceptAudioSegment,
                    part -> { if (guard.valid()) enqueueCapturedSegment(part); },
                    MAX_SINGLE_SEGMENT_BYTES, hint, StreamTelemetry.open(url, "onesie", hint)));
        } catch (RuntimeException | LinkageError ignored) {}
    }

    static boolean validRead(ByteBuffer data, int count, int start, int limit) {
        return data != null && count > 0 && data.position() == start && data.limit() == limit
                && count <= limit - start;
    }

    public static void onCronetRead(Object request, ByteBuffer data, int count, int start, int limit) {
        if (onesieTaps.isEmpty()) return;
        LookupKey key = lookupKeyOnThread.get().set(request);
        try {
            UmpAudioTap tap = onesieTaps.get(key);
            if (tap == null) return;
            if (!isEnabled() || !validRead(data, count, start, limit)) {
                onesieTaps.remove(key);
                return;
            }
            tap.feed(data, start, start + count);
        } catch (RuntimeException | LinkageError ignored) {
            onesieTaps.remove(key);
        } finally { key.clear(); }
    }

    public static void onCronetEnd(Object request) {
        if (onesieTaps.isEmpty()) return;
        LookupKey key = lookupKeyOnThread.get().set(request);
        try {
            UmpAudioTap tap = onesieTaps.remove(key);
            if (tap != null) tap.reset();
        } catch (RuntimeException | LinkageError ignored) {
        } finally { key.clear(); }
    }

    // endregion

    // region Plain HTTP range stream passive callbacks (called from SpoofVideoStreamsPatch)

    /**
     * Called passively when ExoPlayer opens a CronetDataSource request on the current thread.
     *
     * @param url               The stream URL.
     * @param isOfflineDownload True if opened via PriorityDataSource (in-app/Smart Downloads); skipped to avoid duplication.
     */
    public static void onPlainStreamOpen(@Nullable String url, boolean isOfflineDownload) {
        flushAndClearPlainTap();
        if (isOfflineDownload || url == null || !isEnabled()) {
            return;
        }
        try {
            if (isOnesie(url)) return; // Observed once at the request boundary.
            if (isUmpMediaUrl(url)) {
                String hint = resolveAuthoritativeVideoId(url);
                // A request builder is not evidence of a CronetDataSource read.
                // Retain only allowlisted fields, never the source URL.
                plainTapOnThread.set(new PlainStreamTap(new StreamMetrics(url, umpTransport(url), hint,
                        android.os.SystemClock.elapsedRealtime()), umpSink(url), hint));
                return;
            }

            if (!isGoogleVideoPlaybackUrl(url)) return;
            // Raw HTTP byte-range stream: immediately ignore non-audio itags (zero cost on reads).
            int itag = parseIntOrDefault(extractQueryParam(url, "itag"), -1);
            if (!AudioItags.isAudioItag(itag)) {
                return;
            }
            // Require authoritative videoId (never guess currentVideoId to prevent cross-video/ad corruption).
            String videoId = resolveAuthoritativeVideoId(url);
            if (!AudioSegmentStore.isSafeVideoId(videoId)) {
                return;
            }
            // Require explicit ?range= so HTTP Range:-header mid-stream requests never overwrite offset 0.
            long rangeStart = parseRangeStart(extractQueryParam(url, "range"));
            if (rangeStart < 0) {
                return;
            }
            String tags = extractQueryParam(url, "xtags");
            if (tags != null) tags = android.net.Uri.decode(tags);
            boolean rejected = durationRejectedVideoIds.contains(videoId);
            long durationMs = parseDurationParamMs(extractQueryParam(url, "dur"));
            long maxMs = getMaxDurationMs();
            if (!rejected && durationMs > 0) {
                if (knownDurationsMs.size() >= MAX_TRACKED_DURATIONS) knownDurationsMs.clear();
                knownDurationsMs.put(videoId, durationMs);
                if (maxMs > 0 && durationMs > maxMs) {
                    rejectForDuration(videoId);
                    rejected = true;
                }
            } else if (!rejected && maxMs > 0) {
                Long known = knownDurationsMs.get(videoId);
                rejected = known != null && known > maxMs;
            }

            long contentLength = parseLongOrDefault(extractQueryParam(url, "clen"), -1L);
            boolean capture = !rejected && !covered(videoId, tags, itag);
            PlainStreamTap plain = new PlainStreamTap(videoId, itag, rangeStart, contentLength, capture);
            plain.telemetry = StreamTelemetry.open(url, "range", videoId);
            if (!capture && plain.telemetry == null) return;
            plain.tags = tags;
            plainTapOnThread.set(plain);
        } catch (Exception ex) {
            Logger.printDebug(() -> "Archive plain stream open skipped: " + ex.getClass().getSimpleName());
        }
    }

    public static void onPlainStreamReadStart(ByteBuffer buffer) {
        PlainStreamTap tap = plainTapOnThread.get();
        if (tap != null) {
            tap.readStartPosition = buffer.position();
        }
    }

    public static void onPlainStreamRead(ByteBuffer buffer) {
        PlainStreamTap tap = plainTapOnThread.get();
        if (tap == null) return;
        if (!isEnabled()) {
            plainTapOnThread.remove();
            return;
        }
        int endPos = buffer.position();
        int startPos = tap.readStartPosition;
        int count = endPos - startPos;
        if (count <= 0) return;

        try {
            if (tap.pendingMetrics != null) {
                tap.umpTap = new UmpAudioTap(StreamAudioCapture::acceptAudioSegment, tap.pendingSink,
                        MAX_SINGLE_SEGMENT_BYTES, tap.videoId, StreamTelemetry.open(tap.pendingMetrics));
                tap.pendingMetrics = null;
                tap.pendingSink = null;
            }
            if (tap.umpTap != null) {
                tap.umpTap.feed(buffer, startPos, endPos);
            } else {
                if (tap.telemetry != null) {
                    StreamMetrics sample = tap.telemetry.begin(count);
                    if (sample != null) {
                        try {
                            if (!tap.reportedFormat) {
                                sample.audioFormat(tap.videoId, tap.itag, tap.tags);
                                tap.reportedFormat = true;
                            }
                            sample.media();
                        } finally {
                            tap.telemetry.finishChunk();
                        }
                    }
                }
                appendPlainBytes(tap, buffer, startPos, count);
            }
        } catch (Exception ex) {
            plainTapOnThread.remove();
            Logger.printDebug(() -> "Archive plain stream read detached: " + ex.getClass().getSimpleName());
        }
    }

    public static void onPlainStreamEnd() {
        flushAndClearPlainTap();
    }

    // endregion

    private static void appendPlainBytes(PlainStreamTap tap, ByteBuffer buffer, int srcPos, int count) {
        byte[] buf = tap.staging;
        if (buf == null) return;
        int savedPos = buffer.position();
        try {
            while (count > 0) {
                int space = buf.length - tap.stagingLen;
                int copy = Math.min(space, count);
                if (buffer.hasArray()) {
                    System.arraycopy(buffer.array(), buffer.arrayOffset() + srcPos, buf, tap.stagingLen, copy);
                } else {
                    buffer.position(srcPos);
                    buffer.get(buf, tap.stagingLen, copy);
                }
                srcPos += copy;
                tap.stagingLen += copy;
                tap.nextRangeOffset += copy;
                count -= copy;
                if (tap.stagingLen >= buf.length) {
                    flushPlainStaging(tap, true);
                    buf = tap.staging;
                    if (buf == null) return;
                }
            }
        } finally {
            if (buffer.position() != savedPos) {
                buffer.position(savedPos);
            }
        }
    }

    private static void flushAndClearPlainTap() {
        PlainStreamTap tap = plainTapOnThread.get();
        if (tap == null) return;
        plainTapOnThread.remove();
        if (tap.umpTap != null) {
            tap.umpTap.reset();
        } else {
            if (tap.telemetry != null) tap.telemetry.end();
            flushPlainStaging(tap, false);
        }
    }

    private static void flushPlainStaging(PlainStreamTap tap, boolean reallocate) {
        if (tap.staging == null || tap.stagingLen <= 0 || tap.videoId == null) return;
        byte[] data = tap.staging;
        int len = tap.stagingLen;
        long startOffset = tap.stagingStartOffset;
        tap.stagingLen = 0;
        tap.stagingStartOffset = tap.nextRangeOffset;
        tap.staging = reallocate ? new byte[PLAIN_CHUNK_FLUSH_BYTES] : null;
        // Trim small tail buffers so they don't retain a full 64 KB backing array in the queue.
        if (!reallocate && len < data.length / 2) {
            data = Arrays.copyOf(data, len);
        }
        enqueuePlainRange(tap.videoId, tap.itag, startOffset, tap.contentLength, data, len, tap.tags);
    }

    static boolean acceptAudioSegment(String videoId, int itag, boolean isInitSeg,
                                      long startMs, long durationMs, long contentLength, String tags) {
        if (!AudioSegmentStore.isSafeVideoId(videoId)) return false;
        if (covered(videoId, tags, itag) || durationRejectedVideoIds.contains(videoId)) return false;
        long maxMs = getMaxDurationMs();
        if (maxMs > 0) {
            Long known = knownDurationsMs.get(videoId);
            if (known != null && known > maxMs) {
                rejectForDuration(videoId);
                return false;
            }
            if (!isInitSeg && startMs >= 0 && startMs + Math.max(0, durationMs) > maxMs) {
                rejectForDuration(videoId);
                return false;
            }
        }
        return true;
    }

    // A compressed init is small. Inflate only on the staging worker and always
    // pass the decoded bytes through the normal container and DRM checks.
    static UmpAudioTap.CapturedSegment decodeInit(UmpAudioTap.CapturedSegment segment) throws IOException {
        if (!segment.isInitSeg()) return segment;
        byte[] data = segment.data();
        int len = segment.length();
        if (len >= 2 && data[0] == 31 && data[1] == (byte) 139) {
            try (var gzip = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data, 0, len));
                 var out = new java.io.ByteArrayOutputStream()) {
                byte[] chunk = new byte[4096];
                for (int n; (n = gzip.read(chunk)) != -1;) {
                    if (out.size() + n > 256 * 1024) return null;
                    out.write(chunk, 0, n);
                }
                data = out.toByteArray();
                len = data.length;
            }
        }
        if (len < 12) return null;
        if (AudioItags.CONTAINER_WEBM.equals(segment.container())) {
            if (data[0] != 26 || data[1] != 69 || data[2] != (byte) 223 || data[3] != (byte) 163) return null;
            boolean tracks = false;
            for (int i = 4; i + 4 < len; i++) {
                if (data[i] == 22 && data[i+1] == 84 && data[i+2] == (byte) 174 && data[i+3] == 107) {
                    int width = Integer.numberOfLeadingZeros(data[i+4] & 255) - 23;
                    if (width > 8 || i + 4 + width > len) continue;
                    long size = data[i+4] & (255 >>> width);
                    for (int j = 1; j < width; j++) size = size * 256 + (data[i+4+j] & 255);
                    if (size > 0 && size <= len-i-4-width) { tracks = true; break; }
                }
            }
            if (!tracks) return null;
        } else {
            boolean moov = false;
            ByteBuffer boxes = ByteBuffer.wrap(data, 0, len);
            for (int i = 0; i + 8 <= len;) {
                int size = boxes.getInt(i);
                if (size < 8 || size > len-i) return null;
                if (boxes.getInt(i+4) == 0x6d6f6f76) { moov = true; break; }
                i += size;
            }
            if (!moov) return null;
        }
        if (data == segment.data()) return segment;
        return new UmpAudioTap.CapturedSegment(segment.videoId(), segment.itag(), segment.container(),
                segment.xtags(), true, segment.sequenceNumber(), segment.startRange(), segment.startMs(),
                segment.durationMs(), data, len);
    }

    private static UmpAudioTap.Sink umpSink(String url) {
        long first = parseRangeStart(extractQueryParam(url, "range"));
        int itag = parseIntOrDefault(extractQueryParam(url, "itag"), -1);
        if (first < 0 || !AudioItags.isAudioItag(itag) || !"ump".equals(umpTransport(url)))
            return StreamAudioCapture::enqueueCapturedSegment;
        long total = parseLongOrDefault(extractQueryParam(url, "clen"), -1L);
        return new UmpAudioTap.Sink() {
            boolean firstPart = true;

            public void onAudioSegment(UmpAudioTap.CapturedSegment part) {
                boolean initial = firstPart;
                firstPart = false;
                if (part.isInitSeg() || part.sequenceNumber() >= 0 || part.itag() != itag) {
                    enqueueCapturedSegment(part);
                    return;
                }
                long start = part.startRange() >= 0 ? part.startRange() : initial && first == 0 ? 0 : -1;
                if (start < first || (total > 0 && start > total - part.length())) return;
                enqueuePlainRange(part.videoId(), itag, start, total, part.data(), part.length(), part.xtags());
            }
        };
    }

    private static void enqueueCapturedSegment(UmpAudioTap.CapturedSegment segment) {
        long backingBytes = segment.data().length;
        if (!tryReserveQueueBytes(backingBytes)) {
            return; // Drop-on-full backpressure: never stall or OOM.
        }
        long quota = getMaxQuotaBytes();
        long epoch = clearEpoch.get();
        long gen = ListeningArchive.currentGeneration();
        AccountedTask task = new AccountedTask() {
            @Override
            public long accountedBytes() {
                return backingBytes;
            }

            @Override
            public void run() {
                try {
                    drainPendingMaintenance();
                    if (epoch != clearEpoch.get() || durationRejectedVideoIds.contains(segment.videoId())) {
                        return;
                    }
                    AudioSegmentStore s = getStore();
                    if (s == null) return;
                    String variant = keyForTags(segment.xtags());
                    if (covered(segment.videoId(), segment.xtags(), segment.itag())) return;
                    UmpAudioTap.CapturedSegment decoded = decodeInit(segment);
                    if (decoded == null) return;
                    AudioSegmentStore.WriteOutcome outcome = s.writeSegment(decoded, quota, variant,
                            knownDurationsMs.getOrDefault(segment.videoId(), 0L));
                    if (outcome == AudioSegmentStore.WriteOutcome.WRITTEN && epoch == clearEpoch.get()) {
                        ListeningArchive.onAudioStaged(gen, segment.videoId(), segment.itag(), segment.container(), variant);
                    }
                } catch (IOException | RuntimeException ex) {
                    Logger.printDebug(() -> "Audio segment stage failed: " + ex.getClass().getSimpleName());
                } finally {
                    queuedBytes.addAndGet(-backingBytes);
                }
            }
        };
        try {
            audioIo.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            queuedBytes.addAndGet(-backingBytes);
        }
    }

    private static void enqueuePlainRange(String videoId, int itag, long startOffset,
                                          long contentLength, byte[] data, int length, String tags) {
        long backingBytes = data.length;
        if (!tryReserveQueueBytes(backingBytes)) {
            return;
        }
        long quota = getMaxQuotaBytes();
        long epoch = clearEpoch.get();
        long gen = ListeningArchive.currentGeneration();
        String container = AudioItags.containerForItag(itag);
        AccountedTask task = new AccountedTask() {
            @Override
            public long accountedBytes() {
                return backingBytes;
            }

            @Override
            public void run() {
                try {
                    drainPendingMaintenance();
                    if (epoch != clearEpoch.get() || durationRejectedVideoIds.contains(videoId)) {
                        return;
                    }
                    AudioSegmentStore s = getStore();
                    if (s == null) return;
                    String variant = keyForTags(tags);
                    if (covered(videoId, tags, itag)) return;
                    AudioSegmentStore.WriteOutcome outcome = s.writeByteRange(
                            videoId, itag, startOffset, contentLength, data, 0, length, quota, variant);
                    if (outcome == AudioSegmentStore.WriteOutcome.WRITTEN && container != null
                            && epoch == clearEpoch.get()) {
                        ListeningArchive.onAudioStaged(gen, videoId, itag, container, variant);
                    }
                } catch (IOException | RuntimeException ex) {
                    Logger.printDebug(() -> "Audio range stage failed: " + ex.getClass().getSimpleName());
                } finally {
                    queuedBytes.addAndGet(-backingBytes);
                }
            }
        };
        try {
            audioIo.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            queuedBytes.addAndGet(-backingBytes);
        }
    }

    private static void drainPendingMaintenance() {
        if (pendingClear.getAndSet(false)) {
            AudioSegmentStore s = getStore();
            if (s != null) s.clear();
        }
        if (!pendingDeletes.isEmpty()) {
            AudioSegmentStore s = store;
            for (String videoId : pendingDeletes) {
                if (pendingDeletes.remove(videoId) && s != null) {
                    s.deleteVideo(videoId);
                }
            }
        }
    }

    private static void submitControl(Runnable task) {
        try {
            audioIo.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Pending clear/delete flags remain set and will run on the next audioIo task.
        }
    }

    static boolean tryReserveQueueBytes(long bytes) {
        if (bytes <= 0) return false;
        while (true) {
            long current = queuedBytes.get();
            if (current + bytes > MAX_QUEUED_BYTES) {
                return false;
            }
            if (queuedBytes.compareAndSet(current, current + bytes)) {
                return true;
            }
        }
    }

    // region Pure-Java URL parsing helpers (fast on Android & testable on JVM)

    private static String umpTransport(String url) {
        if (matchesPath(url, findGoogleVideoHostEnd(url), PATH_INITPLAYBACK)) return "onesie";
        return extractQueryParam(url, "sabr") != null ? "sabr" : "ump";
    }

    static boolean isUmpMediaUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        int hostEnd = findGoogleVideoHostEnd(url);
        if (hostEnd < 0) return false;
        if (matchesPath(url, hostEnd, PATH_INITPLAYBACK)) {
            return true;
        }
        if (matchesPath(url, hostEnd, PATH_VIDEOPLAYBACK)) {
            return extractQueryParam(url, "sabr") != null
                    || "1".equals(extractQueryParam(url, "ump"));
        }
        return false;
    }

    static boolean isGoogleVideoPlaybackUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        int hostEnd = findGoogleVideoHostEnd(url);
        return hostEnd >= 0 && matchesPath(url, hostEnd, PATH_VIDEOPLAYBACK);
    }

    private static boolean matchesPath(String url, int pathStart, String expectedPath) {
        int end = pathStart + expectedPath.length();
        if (!url.startsWith(expectedPath, pathStart)) return false;
        return end == url.length() || url.charAt(end) == '?';
    }

    private static int findGoogleVideoHostEnd(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return -1;
        int hostStart = scheme + 3;
        int slash = url.indexOf('/', hostStart);
        if (slash < 0) return -1;
        int hostEnd = slash;
        int colon = url.indexOf(':', hostStart);
        if (colon > hostStart && colon < hostEnd) {
            hostEnd = colon;
        }
        int suffixLen = HOST_GOOGLEVIDEO.length();
        if (hostEnd - hostStart < suffixLen) return -1;
        if (!url.regionMatches(true, hostEnd - suffixLen, HOST_GOOGLEVIDEO, 0, suffixLen)) {
            return -1;
        }
        return slash;
    }

    @Nullable
    static String extractQueryParam(@Nullable String url, String name) {
        if (url == null) return null;
        int q = url.indexOf('?');
        if (q < 0) return null;
        int nameLen = name.length();
        int len = url.length();
        int pos = q + 1;
        while (pos < len) {
            int amp = url.indexOf('&', pos);
            int end = amp < 0 ? len : amp;
            int eq = url.indexOf('=', pos);
            if (eq > pos && eq < end && (eq - pos) == nameLen && url.regionMatches(pos, name, 0, nameLen)) {
                return url.substring(eq + 1, end);
            }
            if (amp < 0) break;
            pos = amp + 1;
        }
        return null;
    }

    /**
     * Resolves an authoritative 11-char videoId strictly from the URL or verified format mapping.
     * Never guesses from current UI playback state so prebuffers and ads cannot corrupt other tracks.
     */
    @Nullable
    static String resolveAuthoritativeVideoId(@Nullable String url) {
        if (url == null) return null;
        String docid = extractQueryParam(url, "docid");
        if (BaseVideoInformation.isVideoId(docid)) return docid;
        String v = extractQueryParam(url, "v");
        if (BaseVideoInformation.isVideoId(v)) return v;
        String streamId = extractQueryParam(url, "id");
        if (streamId != null) {
            String mapped = streamUrlIdToVideoId.get(streamId);
            if (BaseVideoInformation.isVideoId(mapped)) return mapped;
        }
        return null;
    }

    /**
     * Parses the start offset of an explicit {@code range=start-end} query parameter.
     * Returns {@code -1} when absent or invalid so HTTP {@code Range:} header requests do not
     * silently overwrite byte offset 0.
     */
    static long parseRangeStart(@Nullable String range) {
        if (range == null || range.isEmpty()) return -1L;
        int dash = range.indexOf('-');
        String startStr = dash >= 0 ? range.substring(0, dash) : range;
        try {
            long val = Long.parseLong(startStr);
            return val >= 0 ? val : -1L;
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    static long parseDurationParamMs(@Nullable String dur) {
        if (dur == null || dur.isEmpty()) return 0L;
        try {
            double sec = Double.parseDouble(dur);
            return sec > 0 ? (long) (sec * 1000.0) : 0L;
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    private static int parseIntOrDefault(@Nullable String s, int def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static long parseLongOrDefault(@Nullable String s, long def) {
        if (s == null || s.isEmpty()) return def;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    // endregion
}
