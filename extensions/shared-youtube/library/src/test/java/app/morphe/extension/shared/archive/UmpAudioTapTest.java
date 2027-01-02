package app.morphe.extension.shared.archive;

import com.google.protobuf.CodedOutputStream;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class UmpAudioTapTest {
    @Test public void splitOpeningClusterNeverOccupiesTheCompleteSequence() throws Exception {
        var captured=new ArrayList<UmpAudioTap.CapturedSegment>();
        var tap=new UmpAudioTap((a,b,c,d,e,f,g)->true,captured::add,65536,null);
        byte[] full=Arrays.copyOf(new byte[]{31,67,-74,117,(byte)0x9b},32);
        for (int mode=0;mode<4;mode++) {
            var out=new ByteArrayOutputStream();
            byte[] data=mode==0?Arrays.copyOf(full,14):mode==3?full:Arrays.copyOfRange(full,14,32);
            writePart(out,20,buildMediaHeader(1,"abcdefghijk",251,null,false,1,300,-1,0,32,0,0));
            writePart(out,21,buildMediaPayload(1,data));
            if (mode==2) writePart(out,22,buildMediaEnd(1));
            tap.feed(ByteBuffer.wrap(out.toByteArray()));
            tap.reset();
        }
        assertEquals(3,captured.size()); // No MEDIA_END on the middle slice.
        assertEquals(32,captured.get(0).clusterBytes());
        assertFalse(captured.get(0).suffix());
        assertTrue(captured.get(1).suffix());
        assertEquals(0,captured.get(2).clusterBytes());
        assertFalse(UmpAudioTap.clusterPrefix(full,14,31));
        var dir=java.nio.file.Files.createTempDirectory("split-cluster").toFile();
        var store=new AudioSegmentStore(dir);
        for (int i=0;i<2;i++)
            assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,store.writeSegment(captured.get(i),1000000));
        var cold=new AudioSegmentStore(dir);
        var track=cold.listTracks(true).get(0);
        assertFalse(track.complete());
        assertEquals(0,track.segmentCount());
        assertTrue(cold.exportParts(track,(parts,duration,file)->{
            assertEquals(2,parts.size());
            assertEquals(4,parts.get(0).type());
            assertEquals(5,parts.get(1).type());
            assertEquals(32,parts.get(1).duration());
            return true;
        }));
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,cold.writeSegment(captured.get(1),1000000));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,cold.writeSegment(captured.get(2),1000000));
        assertFalse(cold.acknowledge(track,true));
        assertEquals(1,cold.listTracks(true).get(0).segmentCount());
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,cold.writeSegment(captured.get(0),1000000));
        cold.clear();
        var tail=captured.get(1);
        var legacy=new UmpAudioTap.CapturedSegment(tail.videoId(),251,tail.container(),null,
                false,1,300,-1,0,tail.data(),tail.length());
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,cold.writeSegment(legacy,1000000));
        for (int i=0;i<2;i++)
            assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,cold.writeSegment(captured.get(i),1000000));
        cold.clear();
        dir.delete();
    }
    @Test public void cronetCallbackUsesOriginalPositionAndActualByteCount() throws Exception {
        var captured = new ArrayList<UmpAudioTap.CapturedSegment>();
        var tap = new UmpAudioTap((a,b,c,d,e,f,g) -> true, captured::add, 65536, null);
        var stream = new ByteArrayOutputStream();
        writePart(stream,20,buildMediaHeader(3,"abcdefghijk",249,null,false,1,1809,0,0,61471,0,0));
        writePart(stream,21,buildMediaPayload(3,new byte[13520]));
        int boundary = stream.size();
        writePart(stream,21,buildMediaPayload(3,new byte[47951]));
        byte[] raw = stream.toByteArray();
        ByteBuffer buffer = ByteBuffer.allocateDirect(raw.length + 16);
        for (int start : new int[]{0, boundary}) {
            int n = start == 0 ? boundary : raw.length - boundary;
            buffer.position(7);
            buffer.put(raw,start,n);
            buffer.position(7);
            assertTrue(StreamAudioCapture.validRead(buffer,n,7,buffer.limit()));
            assertFalse(StreamAudioCapture.validRead(buffer,Integer.MAX_VALUE,7,buffer.limit()));
            assertFalse(StreamAudioCapture.validRead(buffer,n,0,buffer.limit()));
            assertFalse(StreamAudioCapture.validRead(buffer,n,7,buffer.limit()-1));
            tap.feed(buffer,7,7+n);
            assertEquals(7,buffer.position());
            assertEquals(raw.length+16,buffer.limit());
            if (start==0) assertTrue(captured.isEmpty());
        }
        tap.reset();
        assertEquals(1,captured.size());
        assertEquals(61471,captured.get(0).length());
    }

    private static void writeUmpVarint(ByteArrayOutputStream out, long value) {
        if (value < 0x80) {
            out.write((int) value);
        } else if (value < 0x4000) {
            out.write((int) (0x80 | (value & 0x3F)));
            out.write((int) (value >>> 6));
        } else if (value < 0x200000) {
            out.write((int) (0xC0 | (value & 0x1F)));
            out.write((int) ((value >>> 5) & 0xFF));
            out.write((int) ((value >>> 13) & 0xFF));
        } else if (value < 0x10000000) {
            out.write((int) (0xE0 | (value & 0x0F)));
            out.write((int) ((value >>> 4) & 0xFF));
            out.write((int) ((value >>> 12) & 0xFF));
            out.write((int) ((value >>> 20) & 0xFF));
        } else {
            out.write(0xF0);
            out.write((int) (value & 0xFF));
            out.write((int) ((value >>> 8) & 0xFF));
            out.write((int) ((value >>> 16) & 0xFF));
            out.write((int) ((value >>> 24) & 0xFF));
        }
    }

    private static void writePart(ByteArrayOutputStream out, int partType, byte[] payload) throws IOException {
        writeUmpVarint(out, partType);
        writeUmpVarint(out, payload.length);
        out.write(payload);
    }

    private static byte[] buildMediaHeader(int headerId, String videoId, int itag, String xtags,
                                           boolean isInit, long seq, long startRange, long startMs, long durMs,
                                           long contentLength, int compression, int formatIdItag) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        CodedOutputStream cos = CodedOutputStream.newInstance(bos);
        // Simulate proto3 omitting header_id when 0.
        if (headerId > 0) cos.writeInt32(1, headerId);
        if (videoId != null) cos.writeString(2, videoId);
        if (itag > 0) cos.writeInt32(3, itag);
        if (xtags != null && !xtags.isEmpty()) cos.writeString(5, xtags);
        if (startRange >= 0) cos.writeInt64(6, startRange);
        if (compression > 0) cos.writeInt32(7, compression);
        if (isInit) cos.writeBool(8, true);
        if (seq >= 0) cos.writeInt64(9, seq);
        if (startMs >= 0) cos.writeInt64(11, startMs);
        if (durMs > 0) cos.writeInt64(12, durMs);
        if (formatIdItag > 0) {
            ByteArrayOutputStream fmt = new ByteArrayOutputStream();
            CodedOutputStream fcos = CodedOutputStream.newInstance(fmt);
            fcos.writeInt32(1, formatIdItag);
            fcos.flush();
            cos.writeByteArray(13, fmt.toByteArray());
        }
        if (contentLength >= 0) cos.writeInt64(14, contentLength);
        cos.flush();
        return bos.toByteArray();
    }

    private static byte[] buildMediaPayload(int headerId, byte[] mediaBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeUmpVarint(bos, headerId);
        bos.write(mediaBytes);
        return bos.toByteArray();
    }

    private static byte[] buildMediaEnd(int headerId) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        writeUmpVarint(bos, headerId);
        return bos.toByteArray();
    }

    @Test
    public void capturesAudioAndSkipsVideoAcrossOneByteDirectChunks() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        // Onesie control parts (should be skipped cleanly)
        writePart(stream, 10, new byte[]{1, 2, 3, 4});
        writePart(stream, 11, new byte[200]);

        // Video segment (itag 248) -> must be completely ignored
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(1, "dQw4w9WgXcQ", 248, null, false, 1, 0, 0, 5000, 4096, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(1, new byte[4096]));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(1));

        // Audio init segment with proto3-omitted header_id = 0 and xtags!
        byte[] initBytes = "WEBM_INIT_HDR".getBytes(StandardCharsets.US_ASCII);
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(0, "dQw4w9WgXcQ", 251, "drc=1", true, -1, 0, -1, 0, initBytes.length, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(0, initBytes));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(0));

        // Audio media segment split across TWO PART_MEDIA frames
        byte[] partA = "AUDIO_FRAME_A_".getBytes(StandardCharsets.US_ASCII);
        byte[] partB = "AUDIO_FRAME_B".getBytes(StandardCharsets.US_ASCII);
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(3, "dQw4w9WgXcQ", 251, "drc=1", false, 1, 100, 0, 5000, partA.length + partB.length, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(3, partA));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(3, partB));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(3));

        byte[] raw = stream.toByteArray();
        List<UmpAudioTap.CapturedSegment> captured = new ArrayList<>();
        UmpAudioTap tap = new UmpAudioTap(
                (vid, itag, init, startMs, durMs, clen, tags) -> true,
                captured::add,
                1024 * 1024,
                null
        );

        // Feed 1 byte at a time via a DIRECT ByteBuffer and verify position/limit are never mutated.
        ByteBuffer single = ByteBuffer.allocateDirect(1);
        for (byte b : raw) {
            single.clear();
            single.put(b);
            single.flip();
            int posBefore = single.position();
            int limBefore = single.limit();
            tap.feed(single);
            assertEquals(posBefore, single.position());
            assertEquals(limBefore, single.limit());
        }

        assertEquals(2, captured.size());
        UmpAudioTap.CapturedSegment initSeg = captured.get(0);
        assertEquals("dQw4w9WgXcQ", initSeg.videoId());
        assertEquals(251, initSeg.itag());
        assertEquals("drc=1", initSeg.xtags());
        assertEquals(AudioItags.CONTAINER_WEBM, initSeg.container());
        assertTrue(initSeg.isInitSeg());
        assertArrayEquals(initBytes, Arrays.copyOf(initSeg.data(), initSeg.length()));

        UmpAudioTap.CapturedSegment mediaSeg = captured.get(1);
        assertFalse(mediaSeg.isInitSeg());
        assertEquals(1L, mediaSeg.sequenceNumber());
        assertEquals(5000L, mediaSeg.durationMs());
        assertArrayEquals("AUDIO_FRAME_A_AUDIO_FRAME_B".getBytes(StandardCharsets.US_ASCII),
                Arrays.copyOf(mediaSeg.data(), mediaSeg.length()));
    }

    @Test
    public void flushesCompletedSegmentBeforeHeaderReuseOrReset() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        byte[] s1 = "SEG_ONE_EXACT".getBytes(StandardCharsets.US_ASCII);
        byte[] s2 = "SEG_TWO_EXACT".getBytes(StandardCharsets.US_ASCII);

        // Segment 1 receives exact contentLength bytes, then header_id 2 is reused WITHOUT PART_MEDIA_END.
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(2, "dQw4w9WgXcQ", 251, null, false, 1, 0, 0, 5000, s1.length, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(2, s1));

        // Segment 2 reuses header_id 2, receives exact contentLength bytes, then stream ends (reset()).
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(2, "dQw4w9WgXcQ", 251, null, false, 2, 100, 5000, 5000, s2.length, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(2, s2));

        List<UmpAudioTap.CapturedSegment> captured = new ArrayList<>();
        UmpAudioTap tap = new UmpAudioTap(
                (vid, itag, init, startMs, durMs, clen, tags) -> true,
                captured::add,
                1024 * 1024,
                null
        );
        tap.feed(ByteBuffer.wrap(stream.toByteArray()));
        assertEquals(2, captured.size());
        assertEquals(1L, captured.get(0).sequenceNumber());

        tap.reset();
        assertEquals(2, captured.size());
        assertEquals(2L, captured.get(1).sequenceNumber());
        assertArrayEquals(s2, Arrays.copyOf(captured.get(1).data(), captured.get(1).length()));
    }

    @Test
    public void usesFormatIdFallbackAndSkipsGzipAndOversize() throws IOException {
        ByteArrayOutputStream stream = new ByteArrayOutputStream();

        // FormatId fallback (itag=0 at top level, format_id.itag=140)
        byte[] aacBytes = "AAC_SEGMENT".getBytes(StandardCharsets.US_ASCII);
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(5, null, 0, null, false, 7, 500, 10000, 5000, aacBytes.length, 0, 140));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(5, aacBytes));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(5));

        // GZIP compressed segment -> skipped
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(6, "dQw4w9WgXcQ", 140, null, false, 8, 600, 15000, 5000, 16, 2, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(6, new byte[16]));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(6));

        // Oversize segment (> 64KB cap) -> aborted cleanly
        writePart(stream, UmpAudioTap.PART_MEDIA_HEADER,
                buildMediaHeader(7, "dQw4w9WgXcQ", 140, null, false, 9, 700, 20000, 5000, -1, 0, 0));
        writePart(stream, UmpAudioTap.PART_MEDIA, buildMediaPayload(7, new byte[70 * 1024]));
        writePart(stream, UmpAudioTap.PART_MEDIA_END, buildMediaEnd(7));

        List<UmpAudioTap.CapturedSegment> captured = new ArrayList<>();
        UmpAudioTap tap = new UmpAudioTap(
                (vid, itag, init, startMs, durMs, clen, tags) -> true,
                captured::add,
                64 * 1024,
                "fallback123"
        );

        ByteBuffer buf = ByteBuffer.wrap(stream.toByteArray());
        tap.feed(buf);
        assertEquals(0, buf.position());
        assertEquals(1, captured.size());
        assertEquals("fallback123", captured.get(0).videoId());
        assertEquals(140, captured.get(0).itag());
        assertEquals(AudioItags.CONTAINER_M4A, captured.get(0).container());
        assertArrayEquals(aacBytes, Arrays.copyOf(captured.get(0).data(), captured.get(0).length()));
    }

    @Test public void fragmentedTelemetryDoesNotRetainSecretsOrChangeVideoSkipping() throws Exception {
        var metrics = new StreamMetrics("https://rr3---sn-test.googlevideo.com/videoplayback?c=ANDROID&secret=NEVER",
                "sabr", null, 100);
        var tap = new UmpAudioTap((id, itag, init, start, duration, bytes, tags) -> true,
                segment -> {}, 65536, null);
        var parts = new ByteArrayOutputStream();
        writePart(parts, 58, new byte[]{8, 2, 18, 2, 1, 2});
        writePart(parts, 58, new byte[]{8, 3});
        writePart(parts, 58, new byte[]{8, 1});
        writePart(parts, 35, new byte[]{8, 100, 16, 77, 32, 55});
        writePart(parts, 44, "NEVER".getBytes(StandardCharsets.UTF_8));
        writePart(parts, 20, buildMediaHeader(2, "abcdefghijk", 248, null, false, 0, 0, 0, 5000, 10, 0, 0));
        writePart(parts, 21, buildMediaPayload(2, new byte[10]));
        for (int itag : new int[]{249, 251}) {
            writePart(parts, 20, buildMediaHeader(1, "abcdefghijk", itag, "lang=NEVER&drc=1",
                    false, 1, 0, 0, 5000, 5, 0, 0));
            writePart(parts, 21, buildMediaPayload(1, new byte[5]));
            writePart(parts, 22, buildMediaEnd(1));
        }
        byte[] raw = parts.toByteArray();
        ByteBuffer buf = ByteBuffer.allocateDirect(raw.length);
        buf.put(raw).flip();
        for (int i = 0; i < raw.length; i++) {
            metrics.chunk(1, 123 + i);
            tap.parse(buf, i, i+1, metrics);
        }
        assertEquals(0, buf.position());
        var result = metrics.payload();
        assertEquals("abcdefghijk", metrics.videoId());
        assertEquals("rr3---sn-test.googlevideo.com", result.getString("edge"));
        assertEquals("ANDROID", result.getString("client"));
        assertFalse(result.toString().contains("NEVER"));
        assertEquals(23, result.getInt("ttfb_ms"));
        assertTrue(result.getLong("first_media_ms") > 23);
        assertEquals(raw.length, result.getInt("bytes"));
        assertEquals(10000.0 / (raw.length + 22), result.getDouble("audio_seconds_per_s"), 0.001);
        assertEquals(1, result.getInt("audio_changes"));
        assertEquals(251, result.getInt("audio_itag"));
        assertEquals(248, result.getInt("video_itag"));
        assertTrue(result.getBoolean("drc"));
        assertEquals(100, result.getInt("audio_readahead_ms"));
        assertEquals(77, result.getInt("video_readahead_ms"));
        assertEquals(55, result.getInt("backoff_ms"));
        assertEquals(1, result.getInt("sabr_errors"));
        assertEquals("ATTESTATION_REQUIRED", result.getString("protection"));
    }

    @Test public void observedAudioDoesNotDependOnStorageOrEndAfterExactLength() throws Exception {
        for (boolean capture : new boolean[]{false, true}) {
            var sample = new StreamMetrics("", "sabr", null, 0);
            var tap = new UmpAudioTap((id, itag, init, start, duration, bytes, tags) -> capture,
                    segment -> assertTrue(capture), 65536, null);
            var out = new ByteArrayOutputStream();
            writePart(out, 20, buildMediaHeader(300, "abcdefghijk", 251, null, false, 1, 0, 0, 2000, 4, 0, 0));
            writePart(out, 21, buildMediaPayload(300, new byte[2]));
            writePart(out, 20, buildMediaHeader(1, "abcdefghijk", 251, null, false, 2, 0, 0, 3000, -1, 0, 0));
            writePart(out, 21, buildMediaPayload(1, new byte[3]));
            writePart(out, 21, buildMediaPayload(300, new byte[2]));
            writePart(out, 22, buildMediaEnd(1));
            writePart(out, 22, buildMediaEnd(1));
            writePart(out, 20, buildMediaHeader(300, "abcdefghijk", 251, null, false, 3, 0, 0, 4000, 1, 0, 0));
            writePart(out, 21, buildMediaPayload(300, new byte[1]));
            ByteBuffer buf = ByteBuffer.wrap(out.toByteArray());
            sample.chunk(buf.limit(), 1000);
            for (int i = 0; i < buf.limit(); i++) tap.parse(buf, i, i + 1, sample);
            tap.reset();
            assertEquals(9.0, sample.payload().getDouble("audio_seconds_per_s"), 0);
        }
    }

    @Test public void incompleteEmptyAndInitMediaDoNotCount() throws Exception {
        var sample = new StreamMetrics("", "sabr", null, 0);
        var tap = new UmpAudioTap((id, itag, init, start, duration, bytes, tags) -> false,
                segment -> fail(), 65536, null);
        var out = new ByteArrayOutputStream();
        for (int length : new int[]{-1, 0, 2, 4}) {
            writePart(out, 20, buildMediaHeader(0, "abcdefghijk", 251, null, length == 2,
                    1, 0, 0, 1000, length, 0, 0));
            writePart(out, 21, buildMediaPayload(0, new byte[length > 0 ? 2 : 0]));
            writePart(out, 22, buildMediaEnd(0));
        }
        sample.chunk(out.size(), 1000);
        tap.parse(ByteBuffer.wrap(out.toByteArray()), 0, out.size(), sample);
        assertFalse(sample.payload().has("audio_seconds_per_s"));
    }

    @Test public void malformedControlsAndUnknownClientAreNotSerialized() throws Exception {
        var sample = new StreamMetrics("https://user@rr3---sn-test.googlevideo.com/path?c=NEVER", "ump", null, 0);
        var tap = new UmpAudioTap((a,b,c,d,e,f,g) -> false, segment -> fail(), 65536, null);
        var parts = new ByteArrayOutputStream();
        writePart(parts, 35, new byte[]{8, 42, 18, 127});
        writePart(parts, 58, new byte[513]);
        writePart(parts, 44, new byte[0]);
        byte[] raw = parts.toByteArray();
        sample.chunk(raw.length, 0);
        tap.parse(ByteBuffer.wrap(raw), 0, raw.length, sample);
        var result = sample.payload();
        assertFalse(result.has("edge"));
        assertFalse(result.has("client"));
        assertFalse(result.has("audio_readahead_ms"));
        assertFalse(result.has("protection"));
        assertFalse(result.has("kb_per_s"));
        assertFalse(result.has("first_media_ms"));
        assertEquals(1, result.getInt("sabr_errors"));
    }

    @Test public void prematureMediaEndCannotPoisonAnInitOrMediaSlot() throws Exception {
        var sample = new StreamMetrics("", "onesie", null, 0);
        var captured = new ArrayList<UmpAudioTap.CapturedSegment>();
        var tap = new UmpAudioTap((id, itag, init, start, duration, bytes, tags) -> true,
                captured::add, 65536, null);
        var out = new ByteArrayOutputStream();
        for (boolean init : new boolean[]{true, false}) {
            for (int bytes : new int[]{3, 5}) {
                writePart(out, 20, buildMediaHeader(1, "abcdefghijk", 251, null, init, 1, 0, 0, 0, 5, 0, 0));
                writePart(out, 21, buildMediaPayload(1, new byte[bytes]));
                writePart(out, 22, buildMediaEnd(1));
            }
        }
        tap.parse(ByteBuffer.wrap(out.toByteArray()), 0, out.size(), sample);
        assertEquals(2, captured.size());
        assertEquals(5, captured.get(0).length());
        assertEquals(2, sample.payload().getInt("truncated_audio_parts"));
        assertEquals(3, sample.payload().getInt("init_received"));
        assertEquals(3, sample.payload().getInt("segment_received"));
        assertEquals(5, sample.payload().getInt("segment_expected"));
        assertEquals(4, sample.payload().getInt("ump_media_parts"));
        assertEquals(2, sample.payload().getInt("audio_init_headers"));
        assertEquals(1, sample.payload().getInt("first_audio_sequence"));
    }

    @Test public void compressedInitSurvivesAbandonedMediaSlots() throws Exception {
        var captured = new ArrayList<UmpAudioTap.CapturedSegment>();
        var tap = new UmpAudioTap((a,b,c,d,e,f,g) -> true, captured::add, 65536, null);
        var out = new ByteArrayOutputStream();
        for (int i = 1; i <= 6; i++)
            writePart(out, 20, buildMediaHeader(i, "abcdefghijk", 251, null, false, i, 100, 0, 100, 7, 0, 0));
        byte[] init = {26,69,-33,-93,24,83,-128,103,22,84,-82,107,-127,1};
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new java.util.zip.GZIPOutputStream(compressed)) { gzip.write(init); }
        writePart(out, 20, buildMediaHeader(0, "abcdefghijk", 251, null, true, -1, 0, -1, 0, compressed.size(), 2, 0));
        writePart(out, 21, buildMediaPayload(0, compressed.toByteArray()));
        var sample = new StreamMetrics("", "sabr", null, 0);
        tap.parse(ByteBuffer.wrap(out.toByteArray()), 0, out.size(), sample);
        tap.reset();
        assertEquals(6, sample.payload().getInt("truncated_audio_parts"));
        assertEquals(1, captured.size());
        assertArrayEquals(init, StreamAudioCapture.decodeInit(captured.get(0)).data());
    }

    @Test public void gzipDeclaredInflatedSizeMustVerifyBeforeWrite() throws Exception {
        var captured = new ArrayList<UmpAudioTap.CapturedSegment>();
        var tap = new UmpAudioTap((a,b,c,d,e,f,g) -> true,captured::add,65536,null);
        byte[] init=java.util.Arrays.copyOf(new byte[]{26,69,-33,-93,24,83,-128,103,22,84,-82,107,-127,1},700);
        var compressed=new ByteArrayOutputStream();
        try (var gzip=new java.util.zip.GZIPOutputStream(compressed)) { gzip.write(init); }
        var out=new ByteArrayOutputStream();
        for (int expected:new int[]{699,700}) {
            writePart(out,20,buildMediaHeader(2,"abcdefghijk",249,null,true,-1,0,-1,0,expected,2,0));
            writePart(out,21,buildMediaPayload(2,compressed.toByteArray()));
            writePart(out,22,buildMediaEnd(2));
        }
        tap.feed(ByteBuffer.wrap(out.toByteArray()));
        assertEquals(1,captured.size());
        assertArrayEquals(init,StreamAudioCapture.decodeInit(captured.get(0)).data());
        captured.get(0).data()[compressed.size()-8]^=1;
        assertThrows(IOException.class,()->StreamAudioCapture.decodeInit(captured.get(0)));
    }
}
