package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Read-only, zero-allocation-on-video streaming UMP parser that captures audio-only media
 * segments while skipping video payloads without copying bytes or allocating
 * {@link ByteBuffer} views or {@link String}s.
 *
 * <p>Preserves {@code chunk}'s position and limit across every call and handles arbitrary
 * chunk splits down to 1 byte.
 */
final class UmpAudioTap {
    static final int PART_MEDIA_HEADER = 20;
    static final int PART_MEDIA = 21;
    static final int PART_MEDIA_END = 22;
    static final int PART_POLICY = 35;
    static final int PART_ERROR = 44;
    static final int PART_PROTECTION = 58;

    // MediaHeader protobuf field numbers.
    private static final int FIELD_HEADER_ID = 1;
    private static final int FIELD_VIDEO_ID = 2;
    private static final int FIELD_ITAG = 3;
    private static final int FIELD_XTAGS = 5;
    private static final int FIELD_START_RANGE = 6;
    private static final int FIELD_COMPRESSION_ALGORITHM = 7;
    private static final int FIELD_IS_INIT_SEG = 8;
    private static final int FIELD_SEQUENCE_NUMBER = 9;
    private static final int FIELD_START_MS = 11;
    private static final int FIELD_DURATION_MS = 12;
    private static final int FIELD_FORMAT_ID = 13;
    private static final int FIELD_CONTENT_LENGTH = 14;

    // FormatId nested protobuf field numbers.
    private static final int FORMAT_ID_ITAG = 1;
    private static final int FORMAT_ID_XTAGS = 3;

    // Protobuf wire types.
    private static final int WIRE_VARINT = 0;
    private static final int WIRE_64BIT = 1;
    private static final int WIRE_LEN_DELIM = 2;
    private static final int WIRE_32BIT = 5;

    // CompressionAlgorithm values: 0 = UNKNOWN, 1 = NONE, 2 = GZIP.
    private static final int COMPRESSION_GZIP = 2;

    private static final int MAX_HEADER_BYTES = 4096;
    private static final int INITIAL_HEADER_BUF = 512;
    private static final int FAST_HEADER_SLOTS = 256;
    private static final int INITIAL_SEGMENT_CAPACITY = 16 * 1024;
    private static final int MAX_MEDIA_END_BYTES = 16;
    private static final int MAX_ACTIVE_SLOTS = 4;
    private static final int MAX_IN_FLIGHT_BYTES = 4 * 1024 * 1024;

    interface Filter {
        /**
         * Decides whether an audio segment should be buffered for archival.
         * Called on the Cronet/streaming thread; must be fast and non-blocking.
         */
        boolean acceptAudioSegment(String videoId, int itag, boolean isInitSeg,
                                   long startMs, long durationMs, long contentLength, String tags);
    }

    interface Sink {
        /**
         * Receives a completed audio segment. Ownership of {@code data} (valid range
         * {@code 0..length}) transfers to the sink. Must be non-blocking.
         */
        void onAudioSegment(CapturedSegment segment);
    }

    record CapturedSegment(
            String videoId,
            int itag,
            String container,
            String xtags,
            boolean isInitSeg,
            long sequenceNumber,
            long startRange,
            long startMs,
            long durationMs,
            byte[] data,
            int length,
            int clusterBytes,
            boolean suffix
    ) {
        CapturedSegment(String videoId, int itag, String container, String xtags, boolean isInitSeg,
                        long sequenceNumber, long startRange, long startMs, long durationMs,
                        byte[] data, int length) {
            this(videoId, itag, container, xtags, isInitSeg, sequenceNumber, startRange, startMs,
                    durationMs, data, length, 0, false);
        }
    }

    private static final class ActiveSegment {
        final String videoId;
        final int itag;
        final String container;
        final String xtags;
        final boolean isInitSeg;
        final long sequenceNumber;
        final long startRange;
        final long startMs;
        final long durationMs;
        final long expectedContentLength;
        byte[] buffer;
        int length;
        boolean aborted;
        long touched;

        ActiveSegment(String videoId, int itag, String container, String xtags, boolean isInitSeg,
                      long sequenceNumber, long startRange, long startMs, long durationMs,
                      long expectedContentLength, int initialCapacity) {
            this.videoId = videoId;
            this.itag = itag;
            this.container = container;
            this.xtags = xtags;
            this.isInitSeg = isInitSeg;
            this.sequenceNumber = sequenceNumber;
            this.startRange = startRange;
            this.startMs = startMs;
            this.durationMs = durationMs;
            this.expectedContentLength = expectedContentLength;
            this.buffer = new byte[initialCapacity];
        }

        boolean isCompleteByContentLength() {
            return !aborted && buffer != null && expectedContentLength > 0 && length == expectedContentLength;
        }
    }

    private static final int MODE_SKIP = 0;
    private static final int MODE_HEADER = 1;
    private static final int MODE_MEDIA_HEADER_ID = 2;
    private static final int MODE_MEDIA_PAYLOAD = 3;
    private static final int MODE_MEDIA_END = 4;
    private static final int MODE_CONTROL = 5;
    @Nullable private final StreamTelemetry telemetry;
    @Nullable private StreamMetrics metrics;

    // Observations are independent of staging eligibility. Allocate only for sampled audio.
    private static final class Observation {
        long id, expected, seen, duration;
    }
    private long tick;
    private int nextObservation;
    private Observation[] observations;
    private Observation currentObservation;

    private Observation observation(long id) {
        if (observations != null) {
            for (Observation o : observations) {
                if (o != null && o.duration > 0 && o.id == id) return o;
            }
        }
        return null;
    }

    private void observe(long id, long expected, long duration) {
        if (observations == null) observations = new Observation[MAX_ACTIVE_SLOTS];
        for (int i = 0; i < observations.length; i++) {
            Observation o = observations[i];
            if (o == null) observations[i] = o = new Observation();
            if (o.duration > 0) continue;
            o.id = id;
            o.expected = expected;
            o.seen = 0;
            o.duration = duration;
            return;
        }
        Observation oldest = observations[nextObservation++ & (MAX_ACTIVE_SLOTS - 1)];
        oldest.id = id;
        oldest.expected = expected;
        oldest.seen = 0;
        oldest.duration = duration;
    }

    private final Filter filter;
    private final Sink sink;
    private final int maxSegmentBytes;
    @Nullable
    private final String fallbackVideoId;

    // Reusable varint scratch buffer (zero allocations across calls).
    private final byte[] varintBuf = new byte[5];
    private int varintLen;

    // UMP frame state.
    private long partType = -1;
    private long partRemaining = -1;
    private int mode = MODE_SKIP;

    // Reusable scratch buffer for small PART_MEDIA_HEADER / PART_MEDIA_END payloads.
    private byte[] headerScratch = new byte[INITIAL_HEADER_BUF];
    private int headerScratchLen;

    // Primitive-indexed fast lookup for active audio headers (header_id 0..255).
    private final ActiveSegment[] fastSlots = new ActiveSegment[FAST_HEADER_SLOTS];
    @Nullable
    private Map<Long, ActiveSegment> overflowSlots;
    private int activeSlotCount;
    private int inFlightBytes;

    @Nullable
    private ActiveSegment currentMediaTarget;
    private long currentHeaderId;

    UmpAudioTap(Filter filter, Sink sink, int maxSegmentBytes, @Nullable String fallbackVideoId) {
        this(filter, sink, maxSegmentBytes, fallbackVideoId, null);
    }

    UmpAudioTap(Filter filter, Sink sink, int maxSegmentBytes, @Nullable String fallbackVideoId,
                @Nullable StreamTelemetry telemetry) {
        this.telemetry = telemetry;
        this.filter = filter;
        this.sink = sink;
        this.maxSegmentBytes = Math.max(64 * 1024, Math.min(MAX_IN_FLIGHT_BYTES, maxSegmentBytes));
        this.fallbackVideoId = fallbackVideoId;
    }

    /**
     * Feeds a chunk of a UMP response. Never alters {@code chunk}'s position or limit.
     */
    synchronized void feed(@Nullable ByteBuffer chunk) {
        if (chunk == null || !chunk.hasRemaining()) {
            return;
        }
        feed(chunk, chunk.position(), chunk.limit());
    }

    /**
     * Feeds the range {@code [start, end)} of {@code chunk} without allocating a duplicate view.
     * Always preserves {@code chunk}'s position and limit.
     */
    synchronized void feed(@Nullable ByteBuffer chunk, int start, int end) {
        if (chunk == null || start >= end) {
            return;
        }
        StreamMetrics sample = telemetry == null ? null : telemetry.begin(end - start);
        try {
            parse(chunk, start, end, sample);
        } finally {
            if (sample != null) telemetry.finishChunk();
        }
    }

    void parse(ByteBuffer chunk, int start, int end, @Nullable StreamMetrics sample) {
        metrics = sample;
        int pos = start;
        while (pos < end) {
            if (partType < 0) {
                long val = readUmpVarint(chunk, pos, end);
                if (val < 0) {
                    return;
                }
                pos = lastReadEndPos;
                partType = val;
            }
            if (partRemaining < 0) {
                long val = readUmpVarint(chunk, pos, end);
                if (val < 0) {
                    return;
                }
                pos = lastReadEndPos;
                partRemaining = val;
                if (metrics!=null) metrics.umpPart(partType);
                preparePart();
                if (partRemaining == 0) {
                    finishPart();
                    continue;
                }
            }

            int avail = end - pos;
            if (metrics != null && partType == PART_MEDIA && mode != MODE_MEDIA_HEADER_ID
                    && avail > 0 && partRemaining > 0) {
                metrics.media();
                if (currentObservation != null) currentObservation.seen += Math.min(avail, partRemaining);
            }
            switch (mode) {
                case MODE_SKIP -> {
                    int skip = (int) Math.min(partRemaining, avail);
                    pos += skip;
                    partRemaining -= skip;
                }
                case MODE_HEADER, MODE_MEDIA_END, MODE_CONTROL -> {
                    int count = (int) Math.min(partRemaining, avail);
                    copyFromBuffer(chunk, pos, headerScratch, headerScratchLen, count);
                    pos += count;
                    headerScratchLen += count;
                    partRemaining -= count;
                }
                case MODE_MEDIA_HEADER_ID -> {
                    int boundEnd = pos + (int) Math.min(partRemaining, avail);
                    long headerId = readUmpVarint(chunk, pos, boundEnd);
                    int consumed = lastReadEndPos - pos;
                    pos = lastReadEndPos;
                    partRemaining -= consumed;
                    if (headerId < 0) {
                        if (partRemaining == 0) {
                            varintLen = 0;
                            mode = MODE_SKIP;
                        } else {
                            return;
                        }
                    } else {
                        if (metrics != null) currentObservation = observation(headerId);
                        currentHeaderId = headerId;
                        ActiveSegment target = getSlot(headerId);
                        if (target==null && metrics!=null) metrics.unmatchedMedia();
                        if (target != null && !target.aborted) {
                            currentMediaTarget = target;
                            mode = MODE_MEDIA_PAYLOAD;
                        } else {
                            currentMediaTarget = null;
                            mode = MODE_SKIP;
                        }
                    }
                }
                case MODE_MEDIA_PAYLOAD -> {
                    int count = (int) Math.min(partRemaining, avail);
                    ActiveSegment target = currentMediaTarget;
                    if (target != null && !target.aborted) {
                        appendToTarget(target, chunk, pos, count);
                        if (target.aborted) {
                            currentMediaTarget = null;
                            mode = MODE_SKIP;
                        }
                    } else {
                        mode = MODE_SKIP;
                    }
                    pos += count;
                    partRemaining -= count;
                }
            }

            if (partRemaining == 0) {
                finishPart();
            }
        }
    }

    /**
     * Flushes any complete in-flight segments and resets all parser and buffer state.
     */
    synchronized void reset() {
        observations = null;
        currentObservation = null;
        for (int i = 0; i < FAST_HEADER_SLOTS; i++) {
            ActiveSegment seg = fastSlots[i];
            if (seg != null) {
                fastSlots[i] = null;
                releaseSlot(seg, true);
            }
        }
        if (overflowSlots != null && !overflowSlots.isEmpty()) {
            for (ActiveSegment seg : overflowSlots.values()) {
                releaseSlot(seg, true);
            }
            overflowSlots.clear();
        }
        metrics = null;
        if (telemetry != null) telemetry.end();
        activeSlotCount = 0;
        inFlightBytes = 0;
        currentMediaTarget = null;
        varintLen = 0;
        partType = -1;
        partRemaining = -1;
        mode = MODE_SKIP;
        headerScratchLen = 0;
    }

    private void appendToTarget(ActiveSegment target, ByteBuffer src, int srcPos, int count) {
        if (count <= 0) return;
        int needed = target.length + count;
        target.touched = ++tick;
        if (needed > maxSegmentBytes || (target.expectedContentLength > 0 && needed > target.expectedContentLength)) {
            abortSegment(target);
            return;
        }
        if (needed > target.buffer.length) {
            int newCap = Math.min(maxSegmentBytes, Math.max(needed, target.buffer.length * 2));
            int growth = newCap - target.buffer.length;
            if (inFlightBytes + growth > MAX_IN_FLIGHT_BYTES) {
                abortSegment(target);
                return;
            }
            target.buffer = Arrays.copyOf(target.buffer, newCap);
            inFlightBytes += growth;
        }
        copyFromBuffer(src, srcPos, target.buffer, target.length, count);
        target.length += count;
    }

    private void abortSegment(ActiveSegment target) {
        target.aborted = true;
        if (target.buffer != null) {
            inFlightBytes = Math.max(0, inFlightBytes - target.buffer.length);
            target.buffer = null;
        }
    }

    private static void copyFromBuffer(ByteBuffer src, int srcPos, byte[] dst, int dstOff, int count) {
        if (src.hasArray()) {
            System.arraycopy(src.array(), src.arrayOffset() + srcPos, dst, dstOff, count);
            return;
        }
        int savedPos = src.position();
        try {
            src.position(srcPos);
            src.get(dst, dstOff, count);
        } finally {
            src.position(savedPos);
        }
    }

    private void preparePart() {
        currentMediaTarget = null;
        headerScratchLen = 0;
        if (partType == PART_MEDIA_HEADER) {
            if (partRemaining <= MAX_HEADER_BYTES) {
                ensureHeaderScratch((int) partRemaining);
                mode = MODE_HEADER;
            } else {
                mode = MODE_SKIP;
            }
        } else if (metrics != null && (partType == PART_POLICY || partType == PART_PROTECTION)
                && partRemaining > 0 && partRemaining <= INITIAL_HEADER_BUF) {
            mode = MODE_CONTROL;
        } else if (partType == PART_MEDIA) {
            mode = partRemaining > 0 ? MODE_MEDIA_HEADER_ID : MODE_SKIP;
        } else if (partType == PART_MEDIA_END) {
            if (partRemaining > 0 && partRemaining <= MAX_MEDIA_END_BYTES) {
                mode = MODE_MEDIA_END;
            } else {
                mode = MODE_SKIP;
            }
        } else {
            mode = MODE_SKIP;
        }
    }

    private void finishPart() {
        // NetFetch can disappear without MEDIA_END, reuse or reset (e.g. an app switch).
        if (currentMediaTarget != null && currentMediaTarget.isCompleteByContentLength()) {
            removeSlot(currentHeaderId);
            releaseSlot(currentMediaTarget, true);
        }
        Observation o = currentObservation;
        currentObservation = null;
        if (metrics != null && o != null && o.expected > 0 && o.seen >= o.expected) {
            if (o.seen == o.expected) metrics.completedAudio(o.duration);
            o.duration = 0;
        }
        if (mode == MODE_HEADER) {
            handleMediaHeader(headerScratch, headerScratchLen);
        } else if (mode == MODE_CONTROL) {
            readControl();
        } else if (partType == PART_ERROR && metrics != null) {
            metrics.error(); // Never copy or log the error body.
        } else if (mode == MODE_MEDIA_END) {
            handleMediaEnd(headerScratch, headerScratchLen);
        }
        partType = -1;
        partRemaining = -1;
        mode = MODE_SKIP;
        currentMediaTarget = null;
        headerScratchLen = 0;
    }

    /** Read only status and timing integers; discard unknown fields, including opaque tokens. */
    private void readControl() {
        long one = -1, two = -1, four = -1;
        int pos = 0, len = headerScratchLen;
        while (pos < len) {
            long tag = readProtoVarint(headerScratch, pos, len);
            if (tag < 8 || tag > Integer.MAX_VALUE) return;
            pos = protoPos;
            switch ((int) tag & 7) {
                case WIRE_VARINT -> {
                    long value = readProtoVarint(headerScratch, pos, len);
                    if (protoPos < 0) return;
                    pos = protoPos;
                    if (value < 0 || value > Integer.MAX_VALUE) continue;
                    switch ((int) (tag >>> 3)) {
                        case 1 -> one = value;
                        case 2 -> two = value;
                        case 4 -> four = value;
                    }
                }
                case WIRE_LEN_DELIM -> {
                    long size = readProtoVarint(headerScratch, pos, len);
                    if (protoPos < 0 || size < 0 || size > len - protoPos) return;
                    pos = protoPos + (int) size;
                }
                case WIRE_32BIT -> pos += 4;
                case WIRE_64BIT -> pos += 8;
                default -> { return; }
            }
        }
        if (pos != len || metrics == null) return;
        if (partType == PART_PROTECTION) metrics.protection(one);
        else metrics.policy(one, two, four);
    }

    private void ensureHeaderScratch(int size) {
        if (headerScratch.length < size) {
            headerScratch = new byte[Math.min(MAX_HEADER_BYTES, Math.max(size, headerScratch.length * 2))];
        }
    }

    /**
     * Zero-allocation protobuf wire parser for {@code MediaHeader}.
     * Allocates {@link String}s only after confirming {@code itag} is an audio format.
     */
    private void handleMediaHeader(byte[] data, int len) {
        // Proto3 omits default header_id = 0, so default to 0.
        long headerId = 0L;
        int itag = -1;
        int formatIdItag = -1;
        long startRange = -1;
        int compression = 0;
        boolean isInitSeg = false;
        long sequenceNumber = -1;
        long startMs = -1;
        long durationMs = 0;
        long contentLength = -1;

        int videoIdOff = -1, videoIdLen = 0;
        int xtagsOff = -1, xtagsLen = 0;
        int formatXtagsOff = -1, formatXtagsLen = 0;

        int pos = 0;
        while (pos < len) {
            long tag = readProtoVarint(data, pos, len);
            if (tag <= 0) return;
            pos = protoPos;
            int field = (int) (tag >>> 3);
            int wire = (int) (tag & 7);

            switch (wire) {
                case WIRE_VARINT -> {
                    long val = readProtoVarint(data, pos, len);
                    if (protoPos < 0) return;
                    pos = protoPos;
                    switch (field) {
                        case FIELD_HEADER_ID -> headerId = val & 0xFFFFFFFFL;
                        case FIELD_ITAG -> itag = (int) val;
                        case FIELD_START_RANGE -> startRange = val;
                        case FIELD_COMPRESSION_ALGORITHM -> compression = (int) val;
                        case FIELD_IS_INIT_SEG -> isInitSeg = (val != 0);
                        case FIELD_SEQUENCE_NUMBER -> sequenceNumber = val;
                        case FIELD_START_MS -> startMs = val;
                        case FIELD_DURATION_MS -> durationMs = val;
                        case FIELD_CONTENT_LENGTH -> contentLength = val;
                        default -> {}
                    }
                }
                case WIRE_64BIT -> {
                    if (pos + 8 > len) return;
                    pos += 8;
                }
                case WIRE_32BIT -> {
                    if (pos + 4 > len) return;
                    pos += 4;
                }
                case WIRE_LEN_DELIM -> {
                    long subLenLong = readProtoVarint(data, pos, len);
                    if (protoPos < 0 || subLenLong < 0 || subLenLong > len - protoPos) return;
                    pos = protoPos;
                    int subLen = (int) subLenLong;
                    if (field == FIELD_VIDEO_ID) {
                        videoIdOff = pos;
                        videoIdLen = subLen;
                    } else if (field == FIELD_XTAGS) {
                        xtagsOff = pos;
                        xtagsLen = subLen;
                    } else if (field == FIELD_FORMAT_ID) {
                        int subEnd = pos + subLen;
                        int sp = pos;
                        while (sp < subEnd) {
                            long subTag = readProtoVarint(data, sp, subEnd);
                            if (subTag <= 0) break;
                            sp = protoPos;
                            int subField = (int) (subTag >>> 3);
                            int subWire = (int) (subTag & 7);
                            if (subWire == WIRE_VARINT) {
                                long sv = readProtoVarint(data, sp, subEnd);
                                if (protoPos < 0) break;
                                sp = protoPos;
                                if (subField == FORMAT_ID_ITAG) formatIdItag = (int) sv;
                            } else if (subWire == WIRE_LEN_DELIM) {
                                long sl = readProtoVarint(data, sp, subEnd);
                                if (protoPos < 0 || sl < 0 || sl > subEnd - protoPos) break;
                                sp = protoPos;
                                if (subField == FORMAT_ID_XTAGS) {
                                    formatXtagsOff = sp;
                                    formatXtagsLen = (int) sl;
                                }
                                sp += (int) sl;
                            } else if (subWire == WIRE_64BIT) {
                                sp += 8;
                            } else if (subWire == WIRE_32BIT) {
                                sp += 4;
                            } else {
                                break;
                            }
                        }
                    }
                    pos += subLen;
                }
                default -> {
                    return;
                }
            }
        }

        Observation previous = observation(headerId);
        if (previous != null) previous.duration = 0;
        if (itag <= 0) {
            itag = formatIdItag;
        }
        if (itag <= 0) {
            return;
        }

        // Fast exit for video itags: zero String allocations, clear any stale slot.
        String container = AudioItags.containerForItag(itag);
        if (container == null && metrics != null) metrics.videoFormat(itag);
        if (container == null || (compression == COMPRESSION_GZIP && !isInitSeg) || contentLength > maxSegmentBytes) {
            replaceSlot(headerId, null);
            return;
        }

        String videoId = videoIdOff >= 0 && videoIdLen > 0
                ? new String(data, videoIdOff, videoIdLen, StandardCharsets.UTF_8)
                : fallbackVideoId;
        if (metrics != null) metrics.audioHeader(isInitSeg, sequenceNumber, videoId != null && !videoId.isEmpty());
        if (videoId == null || videoId.isEmpty()) {
            replaceSlot(headerId, null);
            return;
        }

        String xtags;
        if (xtagsOff >= 0 && xtagsLen > 0) {
            xtags = new String(data, xtagsOff, xtagsLen, StandardCharsets.UTF_8);
        } else if (formatXtagsOff >= 0 && formatXtagsLen > 0) {
            xtags = new String(data, formatXtagsOff, formatXtagsLen, StandardCharsets.UTF_8);
        } else {
            xtags = "";
        }

        if (metrics != null) {
            metrics.audioFormat(videoId, itag, xtags);
            if (!isInitSeg && durationMs > 0 && contentLength != 0) observe(headerId, contentLength, durationMs);
        }
        if (!filter.acceptAudioSegment(videoId, itag, isInitSeg, startMs, durationMs, contentLength, xtags)) {
            replaceSlot(headerId, null);
            return;
        }
        int initialCap = contentLength > 0 && contentLength <= maxSegmentBytes
                ? (int) contentLength
                : INITIAL_SEGMENT_CAPACITY;

        // Clear/flush any previous occupant first so slot/memory budgets stay accurate.
        replaceSlot(headerId, null);
        while (activeSlotCount >= MAX_ACTIVE_SLOTS || inFlightBytes + initialCap > MAX_IN_FLIGHT_BYTES) {
            long oldest = Long.MAX_VALUE, victim = -1;
            for (int i = 0; i < fastSlots.length; i++) {
                ActiveSegment slot = fastSlots[i];
                if (slot != null && slot.touched < oldest && (isInitSeg || !slot.isInitSeg)) {
                    victim = i;
                    oldest = slot.touched;
                }
            }
            if (overflowSlots != null) for (var entry : overflowSlots.entrySet()) {
                ActiveSegment slot = entry.getValue();
                if (slot.touched < oldest && (isInitSeg || !slot.isInitSeg)) {
                    victim = entry.getKey();
                    oldest = slot.touched;
                }
            }
            if (victim < 0) return;
            replaceSlot(victim, null);
        }

        ActiveSegment seg = new ActiveSegment(
                videoId, itag, container, xtags, isInitSeg, sequenceNumber,
                startRange, startMs, durationMs, contentLength, initialCap);
        seg.touched = ++tick;
        putNewSlot(headerId, seg);
    }

    private void handleMediaEnd(byte[] data, int len) {
        long headerId = parseSingleUmpVarint(data, len);
        if (headerId < 0) {
            return;
        }
        Observation o = observation(headerId);
        if (o != null) {
            if (metrics != null && o.expected < 0 && o.seen > 0) metrics.completedAudio(o.duration);
            o.duration = 0;
        }
        ActiveSegment seg = removeSlot(headerId);
        if (seg != null) {
            releaseSlot(seg, false);
        }
    }

    private static boolean gzipSizeMatches(byte[] data,int size,long expected) {
        if (size<18 || expected<=0 || expected>256*1024 || data[0]!=31 || data[1]!=(byte)139) return false;
        return expected==((data[size-4]&255L) | (data[size-3]&255L)<<8
                | (data[size-2]&255L)<<16 | (data[size-1]&255L)<<24);
    }

    // A finite EBML Cluster gives an independent length for the opening fragment.
    // Do not scan arbitrary payload bytes for a marker or guess missing middle bytes.
    static boolean clusterPrefix(byte[] data, int count, long expected) {
        if (count < 5 || data[0]!=31 || data[1]!=67 || data[2]!=(byte)182 || data[3]!=117) return false;
        int width = Integer.numberOfLeadingZeros(data[4] & 255) - 23;
        if (width > 8 || count < 4+width) return false;
        long size = data[4] & (255 >>> width);
        for (int i=1; i<width; i++) size = (size<<8) | (data[4+i] & 255);
        return size != (1L << (7*width))-1 && size+4+width == expected;
    }

    private void preserveFragment(ActiveSegment seg, boolean mediaEnd) {
        if (seg.isInitSeg || seg.sequenceNumber!=1 || seg.startRange<=0 || seg.startRange>Integer.MAX_VALUE
                || seg.length<5 || seg.expectedContentLength<=seg.length
                || !AudioItags.CONTAINER_WEBM.equals(seg.container)) return;
        boolean prefix = clusterPrefix(seg.buffer, seg.length, seg.expectedContentLength);
        // A suffix is anchored only by an explicit MEDIA_END. A cancelled transfer
        // could be an arbitrary middle slice. Neither kind is a playable segment.
        if (!prefix && (!mediaEnd || (seg.buffer[0]==31 && seg.buffer[1]==67
                && seg.buffer[2]==(byte)182 && seg.buffer[3]==117))) return;
        sink.onAudioSegment(new CapturedSegment(seg.videoId,seg.itag,seg.container,seg.xtags,
                false,seg.sequenceNumber,seg.startRange,-1,0,seg.buffer,seg.length,
                (int)seg.expectedContentLength,!prefix));
        seg.buffer=null;
    }

    private void releaseSlot(ActiveSegment seg, boolean onlyIfComplete) {
        activeSlotCount = Math.max(0, activeSlotCount - 1);
        if (seg.buffer != null) {
            inFlightBytes = Math.max(0, inFlightBytes - seg.buffer.length);
        }
        if (seg.aborted || seg.buffer == null) {
            return;
        }
        // A premature MEDIA_END is not proof of a full cluster. Never let a
        // truncated init or body permanently occupy a sequence in the store.
        if ((onlyIfComplete || seg.expectedContentLength > 0) && !seg.isCompleteByContentLength()) {
            // Some producers declare the inflated init length. Only a complete gzip
            // trailer matching that length is a candidate. The worker verifies CRC,
            // bounds, container structure and encryption before writing anything.
            if (!seg.isInitSeg || !gzipSizeMatches(seg.buffer,seg.length,seg.expectedContentLength)) {
                if (metrics != null && seg.expectedContentLength > 0)
                    metrics.truncatedMedia(seg.isInitSeg,seg.expectedContentLength,seg.length,seg.startRange,seg.buffer);
                preserveFragment(seg,!onlyIfComplete);
                return;
            }
        }
        if (seg.length <= 0) return;
        byte[] data = seg.buffer;
        seg.buffer = null;
        sink.onAudioSegment(new CapturedSegment(
                seg.videoId,
                seg.itag,
                seg.container,
                seg.xtags,
                seg.isInitSeg,
                seg.sequenceNumber,
                seg.startRange,
                seg.startMs,
                seg.durationMs,
                data,
                seg.length
        ));
    }

    @Nullable
    private ActiveSegment getSlot(long headerId) {
        if (headerId >= 0 && headerId < FAST_HEADER_SLOTS) {
            return fastSlots[(int) headerId];
        }
        return overflowSlots != null ? overflowSlots.get(headerId) : null;
    }

    private void replaceSlot(long headerId, @Nullable ActiveSegment replacement) {
        ActiveSegment prev = removeSlot(headerId);
        if (prev != null) {
            releaseSlot(prev, true);
        }
        if (replacement != null) {
            putNewSlot(headerId, replacement);
        }
    }

    private void putNewSlot(long headerId, ActiveSegment seg) {
        if (headerId >= 0 && headerId < FAST_HEADER_SLOTS) {
            fastSlots[(int) headerId] = seg;
        } else {
            if (overflowSlots == null) overflowSlots = new HashMap<>(4);
            overflowSlots.put(headerId, seg);
        }
        activeSlotCount++;
        inFlightBytes += seg.buffer.length;
    }

    @Nullable
    private ActiveSegment removeSlot(long headerId) {
        if (headerId >= 0 && headerId < FAST_HEADER_SLOTS) {
            ActiveSegment prev = fastSlots[(int) headerId];
            fastSlots[(int) headerId] = null;
            return prev;
        }
        return overflowSlots != null ? overflowSlots.remove(headerId) : null;
    }

    private int protoPos;

    private long readProtoVarint(byte[] data, int pos, int end) {
        long result = 0;
        int shift = 0;
        while (pos < end && shift < 64) {
            byte b = data[pos++];
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                protoPos = pos;
                return result;
            }
            shift += 7;
        }
        protoPos = -1;
        return -1;
    }

    private int lastReadEndPos;

    /**
     * Reads a UMP varint from {@code buffer[pos..end)} without mutating {@code buffer.position()}.
     */
    private long readUmpVarint(ByteBuffer buffer, int pos, int end) {
        if (varintLen == 0) {
            if (pos >= end) {
                lastReadEndPos = pos;
                return -1;
            }
            varintBuf[varintLen++] = buffer.get(pos++);
        }
        int first = varintBuf[0] & 0xFF;
        int size = umpVarintSize(first);
        while (varintLen < size && pos < end) {
            varintBuf[varintLen++] = buffer.get(pos++);
        }
        lastReadEndPos = pos;
        if (varintLen < size) {
            return -1;
        }
        varintLen = 0;
        return decodeUmpVarint(varintBuf, size);
    }

    static long parseSingleUmpVarint(byte[] data, int len) {
        if (len <= 0) return -1;
        int size = umpVarintSize(data[0] & 0xFF);
        if (len < size) return -1;
        return decodeUmpVarint(data, size);
    }

    private static int umpVarintSize(int first) {
        return first < 0x80 ? 1 : first < 0xC0 ? 2 : first < 0xE0 ? 3 : first < 0xF0 ? 4 : 5;
    }

    private static long decodeUmpVarint(byte[] b, int size) {
        if (size == 5) {
            return (b[1] & 0xFFL) | ((b[2] & 0xFFL) << 8)
                    | ((b[3] & 0xFFL) << 16) | ((b[4] & 0xFFL) << 24);
        }
        int first = b[0] & 0xFF;
        long value = first & (0xFF >> size);
        for (int i = 1; i < size; i++) {
            value |= (b[i] & 0xFFL) << (8 - size + 8 * (i - 1));
        }
        return value;
    }
}
