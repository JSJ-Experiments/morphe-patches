package app.morphe.extension.shared.archive;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;

public class AudioSegmentStoreTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static UmpAudioTap.CapturedSegment seg(String videoId, int itag, String container,
                                                   boolean init, long seq, byte[] payload) {
        return segWithXtags(videoId, itag, container, "", init, seq, payload);
    }

    private static UmpAudioTap.CapturedSegment segWithXtags(String videoId, int itag, String container, String xtags,
                                                            boolean init, long seq, byte[] payload) {
        return new UmpAudioTap.CapturedSegment(
                videoId, itag, container, xtags, init, seq, -1, seq >= 0 ? seq * 5000L : -1, 5000L,
                payload, payload.length);
    }

    private static byte[] box(String type, byte[] body) {
        ByteBuffer buf = ByteBuffer.allocate(8 + body.length);
        buf.putInt(8 + body.length);
        buf.put(type.getBytes(StandardCharsets.US_ASCII));
        buf.put(body);
        return buf.array();
    }

    private static byte[] concat(byte[]... parts) {
        int len = 0;
        for (byte[] p : parts) len += p.length;
        byte[] out = new byte[len];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, out, off, p.length);
            off += p.length;
        }
        return out;
    }

    @Test
    public void deduplicatesSortsAndReassemblesAcrossReloadAndIsolatesXtags() throws IOException {
        File dir = temp.newFolder("audio-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        byte[] init = "INIT_WEBM_HDR".getBytes(StandardCharsets.US_ASCII);
        byte[] s1 = "SEG_1_DATA".getBytes(StandardCharsets.US_ASCII);
        byte[] s2 = "SEG_2_DATA".getBytes(StandardCharsets.US_ASCII);
        byte[] s3 = "SEG_3_DATA".getBytes(StandardCharsets.US_ASCII);

        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", true, -1, init), quota));
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", true, -1, init), quota));
        // Different dubbed/DRC xtags for same (videoId, itag) must NOT interleave!
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=es", false, 1, s1), quota));

        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", false, 3, s3), quota));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", false, 1, s1), quota));
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,
                store.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", false, 1, s1), quota));

        // Partial listen reassembly (init + seg 1 + seg 3)
        ByteArrayOutputStream partial = new ByteArrayOutputStream();
        assertTrue(store.exportTrack(store.listBestTracksFast().get(0), (c, w) -> w.writeTo(partial)));
        assertArrayEquals(concat(init, s1, s3), partial.toByteArray());

        // Reload store from disk, verify duplicate detection survives restart, then add seg 2.
        AudioSegmentStore reloaded = new AudioSegmentStore(dir);
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,
                reloaded.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", false, 1, s1), quota));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                reloaded.writeSegment(segWithXtags("vidAAAAAAAA", 251, AudioItags.CONTAINER_WEBM, "lang=en", false, 2, s2), quota));

        ByteArrayOutputStream full = new ByteArrayOutputStream();
        assertEquals(AudioItags.CONTAINER_WEBM, reloaded.assembleBest("vidAAAAAAAA", full));
        assertArrayEquals(concat(init, s1, s2, s3), full.toByteArray());
    }

    @Test
    public void handlesMixedSequenceAndUnsequencedSegmentsWithoutTimSortError() throws IOException {
        File dir = temp.newFolder("sort-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        store.writeSegment(seg("vidSORT0001", 251, AudioItags.CONTAINER_WEBM, true, -1, new byte[]{1, 2}), quota);
        for (int i = 0; i < 40; i++) {
            long seq = (i % 3 == 0) ? -1 : (40 - i);
            long range = (seq < 0) ? (i * 100L) : -1;
            store.writeSegment(new UmpAudioTap.CapturedSegment(
                    "vidSORT0001", 251, AudioItags.CONTAINER_WEBM, "", false, seq, range, i * 1000L, 1000L,
                    new byte[]{(byte) i}, 1), quota);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(store.assemble("vidSORT0001", 251, out));
        assertEquals(2 + 40, out.size());
    }

    @Test
    public void deduplicatesOverlappingPlainByteRangesAndHandlesGaps() throws IOException {
        File dir = temp.newFolder("range-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        byte[] fullTrack = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".getBytes(StandardCharsets.US_ASCII);
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeByteRange("vidBBBBBBBB", 140, 0, fullTrack.length, fullTrack, 0, 10, quota));
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE,
                store.writeByteRange("vidBBBBBBBB", 140, 2, fullTrack.length, fullTrack, 2, 6, quota));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeByteRange("vidBBBBBBBB", 140, 5, fullTrack.length, fullTrack, 5, 15, quota));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeByteRange("vidBBBBBBBB", 140, 25, fullTrack.length, fullTrack, 25, 11, quota));

        ByteArrayOutputStream prefixOut = new ByteArrayOutputStream();
        assertTrue(store.assemble("vidBBBBBBBB", 140, prefixOut));
        assertEquals("0123456789ABCDEFGHIJ", prefixOut.toString(StandardCharsets.US_ASCII));
        assertFalse(store.getBestTrackSummary("vidBBBBBBBB").complete());

        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                store.writeByteRange("vidBBBBBBBB", 140, 18, fullTrack.length, fullTrack, 18, 9, quota));
        assertTrue(store.getBestTrackSummary("vidBBBBBBBB").complete());

        ByteArrayOutputStream fullOut = new ByteArrayOutputStream();
        assertTrue(store.assemble("vidBBBBBBBB", 140, fullOut));
        assertArrayEquals(fullTrack, fullOut.toByteArray());
    }

    @Test
    public void rejectsDrmAndAllowsBenignWebmCompressionAndHandlesChunkedMoov() throws IOException {
        File dir = temp.newFolder("drm-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        // Clear MP4 init segment (ftyp + moov/trak/mdia/minf/stbl/stsd/mp4a)
        byte[] mp4aEntry = box("mp4a", new byte[32]);
        byte[] stsdClear = box("stsd", concat(new byte[8], mp4aEntry));
        byte[] clearMp4 = concat(box("ftyp", new byte[12]),
                box("moov", box("trak", box("mdia", box("minf", box("stbl", stsdClear))))));
        assertFalse(DrmDetector.isEncryptedInitSegment(clearMp4, 0, clearMp4.length, AudioItags.CONTAINER_M4A));

        // Truncated/chunked MP4 moov (declared size 50000, buffer only has first 64 bytes including pssh)
        byte[] psshBox = box("pssh", new byte[16]);
        ByteBuffer truncMoov = ByteBuffer.allocate(8 + psshBox.length);
        truncMoov.putInt(50000);
        truncMoov.put("moov".getBytes(StandardCharsets.US_ASCII));
        truncMoov.put(psshBox);
        assertTrue(DrmDetector.isEncryptedInitSegment(
                truncMoov.array(), 0, truncMoov.array().length, AudioItags.CONTAINER_M4A));

        // DRM MP4 init segment with enca sample entry
        byte[] encaEntry = box("enca", new byte[32]);
        byte[] stsdDrm = box("stsd", concat(new byte[8], encaEntry));
        byte[] drmMp4Enca = box("moov", box("trak", box("mdia", box("minf", box("stbl", stsdDrm)))));
        assertEquals(AudioSegmentStore.WriteOutcome.DRM_REJECTED,
                store.writeSegment(seg("vidDRMM4AAA", 140, AudioItags.CONTAINER_M4A, true, -1, drmMp4Enca), quota));
        assertEquals(AudioSegmentStore.WriteOutcome.DRM_REJECTED,
                store.writeSegment(seg("vidDRMM4AAA", 140, AudioItags.CONTAINER_M4A, false, 1, new byte[64]), quota));
        assertFalse(store.hasTrack("vidDRMM4AAA"));

        // Benign WebM ContentCompression (0x5034 inside ContentEncodings 0x6D80 -> ContentEncoding 0x6240) must NOT trigger DRM
        byte[] benignCompressedWebm = new byte[]{
                0x18, 0x53, (byte) 0x80, 0x67, (byte) 0xFF,
                0x16, 0x54, (byte) 0xAE, 0x6B, (byte) 0x8E,
                (byte) 0xAE, (byte) 0x8C,
                0x6D, (byte) 0x80, (byte) 0x89,
                0x62, 0x40, (byte) 0x86,
                0x50, 0x34, (byte) 0x83, 0x01, 0x02, 0x03
        };
        assertFalse(DrmDetector.isEncryptedInitSegment(
                benignCompressedWebm, 0, benignCompressedWebm.length, AudioItags.CONTAINER_WEBM));

        // DRM WebM ContentEncryption (0x5035 inside ContentEncodings 0x6D80 -> ContentEncoding 0x6240) MUST trigger DRM
        byte[] drmWebm = new byte[]{
                0x18, 0x53, (byte) 0x80, 0x67, (byte) 0xFF,
                0x16, 0x54, (byte) 0xAE, 0x6B, (byte) 0x8E,
                (byte) 0xAE, (byte) 0x8C,
                0x6D, (byte) 0x80, (byte) 0x89,
                0x62, 0x40, (byte) 0x86,
                0x50, 0x35, (byte) 0x83, 0x01, 0x02, 0x03
        };
        assertEquals(AudioSegmentStore.WriteOutcome.DRM_REJECTED,
                store.writeSegment(seg("vidDRMWEBMM", 251, AudioItags.CONTAINER_WEBM, true, -1, drmWebm), quota));
        assertFalse(store.hasTrack("vidDRMWEBMM"));
    }

    @Test
    public void truncatesCrashCorruptedTailSoFutureAppendsSucceed() throws IOException {
        File dir = temp.newFolder("crash-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        byte[] init = "GOOD_INIT".getBytes(StandardCharsets.US_ASCII);
        byte[] seg1 = "GOOD_SEG1".getBytes(StandardCharsets.US_ASCII);
        byte[] seg2 = "GOOD_SEG2_AFTER_CRASH".getBytes(StandardCharsets.US_ASCII);
        store.writeSegment(seg("vidCRASH001", 251, AudioItags.CONTAINER_WEBM, true, -1, init), quota);
        store.writeSegment(seg("vidCRASH001", 251, AudioItags.CONTAINER_WEBM, false, 1, seg1), quota);

        // Append truncated garbage bytes to simulate power loss mid-write
        File aseg = new File(dir, "vidCRASH001.251.aseg");
        try (FileOutputStream fos = new FileOutputStream(aseg, true)) {
            fos.write(new byte[]{2, 0, 0, 0, 99, 12, 34, 56});
        }

        // Reload and append seg2: corrupt tail MUST be truncated so seg2 is readable!
        AudioSegmentStore reloaded = new AudioSegmentStore(dir);
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN,
                reloaded.writeSegment(seg("vidCRASH001", 251, AudioItags.CONTAINER_WEBM, false, 2, seg2), quota));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(reloaded.assemble("vidCRASH001", 251, out));
        assertArrayEquals(concat(init, seg1, seg2), out.toByteArray());
    }

    @Test
    public void exportTrackValidatesBeforeInvokingConsumer() throws IOException {
        File dir = temp.newFolder("export-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long quota = 32L * 1024 * 1024;

        // Track with media segment only (missing init segment) must NOT invoke consumer
        store.writeSegment(seg("vidNOINIT01", 251, AudioItags.CONTAINER_WEBM, false, 1, new byte[]{1, 2, 3}), quota);
        AtomicBoolean called = new AtomicBoolean();
        assertFalse(store.exportTrack("vidNOINIT01", 251, (c, w) -> called.set(true)));
        assertFalse(called.get());
    }

    @Test
    public void quotaLruEvictsServerAckedTracksFirst() throws Exception {
        File dir = temp.newFolder("quota-store");
        AudioSegmentStore store = new AudioSegmentStore(dir);
        long bigQuota = 32L * 1024 * 1024;
        byte[] chunk = new byte[4096];

        store.writeSegment(seg("vidTrackAAA", 251, AudioItags.CONTAINER_WEBM, true, -1, chunk), bigQuota);
        Thread.sleep(15);
        store.writeSegment(seg("vidTrackBBB", 251, AudioItags.CONTAINER_WEBM, true, -1, chunk), bigQuota);
        store.acknowledge(store.getBestTrackSummary("vidTrackBBB"), false);
        Thread.sleep(15);
        long twoTrackQuota = 9000L;
        store.writeSegment(seg("vidTrackCCC", 251, AudioItags.CONTAINER_WEBM, true, -1, chunk), twoTrackQuota);

        assertFalse(store.hasTrack("vidTrackBBB"));
        assertTrue(store.hasTrack("vidTrackAAA"));
        assertTrue(store.hasTrack("vidTrackCCC"));
    }

    @Test public void ranksAndAcknowledgesEachLanguageIndependently() throws IOException {
        File dir = temp.newFolder("lanes");
        var store = new AudioSegmentStore(dir);
        long quota = 32L << 20;
        byte[] data = {1, 2, 3, 4};
        String en = AudioItags.trackKey("lang=en"), ja = AudioItags.trackKey("lang=ja");
        assertNotEquals(en, ja);
        assertNotEquals(en, AudioItags.trackKey("lang=en&acont=descriptive"));
        int[] order = {774, 251, 140, 250, 249, 600};
        for (int i = 1; i < order.length; i++) assertTrue(AudioItags.rank(order[i-1]) > AudioItags.rank(order[i]));
        store.writeByteRange("video", 249, 0, 4, data, 0, 4, quota, en);
        store.writeByteRange("video", 251, 0, 8, data, 0, 4, quota, en);
        store.writeByteRange("video", 251, 0, 4, data, 0, 4, quota, ja);
        var initial = store.listBestTracksFast();
        assertEquals(2, initial.size());
        assertTrue(initial.stream().anyMatch(t -> t.trackKey().equals(en) && t.itag() == 249));
        store.writeByteRange("video", 251, 4, 8, data, 0, 4, quota, en);
        var loaded = new AudioSegmentStore(dir);
        var best = loaded.listBestTracksFast();
        assertEquals(2, best.size());
        assertTrue(best.stream().allMatch(t -> t.complete() && t.itag() == 251));
        var sent = best.stream().filter(t -> t.trackKey().equals(en)).findFirst().orElseThrow();
        assertTrue(loaded.exportTrack(sent, (container, writer) -> {
            assertFalse(Thread.holdsLock(loaded));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            writer.writeTo(out);
            assertArrayEquals(concat(data, data), out.toByteArray());
        }));
        assertTrue(loaded.acknowledge(sent, true));
        assertTrue(loaded.listBestTracksFast().stream().anyMatch(t -> t.trackKey().equals(ja)));
        assertFalse(loaded.acknowledge(sent, true));
    }

    @Test public void onlyContiguousMediaIsCompleteAndStaleAckCannotReclaimGrowth() throws IOException {
        File dir = temp.newFolder("progress");
        var store = new AudioSegmentStore(dir);
        byte[] bytes = {1, 2, 3};
        for (int seq : new int[]{-1, 0, 2}) {
            store.writeSegment(segWithXtags("abc", 251, "webm", "", seq < 0, seq, bytes), 1L << 20, "", 15000);
        }
        var sent = store.listBestTracksFast().get(0);
        assertFalse(sent.complete());
        store.writeSegment(segWithXtags("abc", 251, "webm", "", false, 1, bytes), 1L << 20, "", 15000);
        assertFalse(store.acknowledge(sent, true));
        assertTrue(new AudioSegmentStore(dir).listBestTracksFast().get(0).complete());
    }

    @Test public void prebufferDurationBackfillInvalidatesPartialAckAndSurvivesReload() throws IOException {
        var dir = temp.newFolder("prebuffer");
        var store = new AudioSegmentStore(dir);
        for (int i : new int[]{-1, 0, 1}) {
            store.writeSegment(segWithXtags("early", 251, "webm", "", i < 0, i, new byte[]{1,2}), 1L << 20);
        }
        var partial = store.listBestTracksFast().get(0);
        assertFalse(partial.complete());
        store.noteDuration("early", 10001);
        assertFalse(store.acknowledge(partial, true));
        assertTrue(new AudioSegmentStore(dir).listBestTracksFast().get(0).complete());
    }

    @Test public void partSnapshotIncludesDisjointTailAndRejectsStaleAck() throws Exception {
        var dir = temp.newFolder();
        var store = new AudioSegmentStore(dir);
        byte[] data = "abcdefghij".getBytes(StandardCharsets.UTF_8);
        store.writeByteRange("vidBBBBBBBB", 140, 0, 10, data, 0, 2, 1000000);
        store.writeByteRange("vidBBBBBBBB", 140, 7, 10, data, 7, 3, 1000000);
        var cold = new AudioSegmentStore(dir);
        var sent = cold.listTracks(true).get(0);
        assertTrue(cold.exportParts(sent, (parts, duration, file) -> {
            assertEquals(2, parts.size());
            assertEquals(7, parts.get(1).offset());
            assertEquals(64, parts.get(0).hash().length());
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            AudioSegmentStore.writePart(file, parts.get(1), out, new byte[8]);
            assertArrayEquals("hij".getBytes(StandardCharsets.UTF_8), out.toByteArray());
            cold.writeByteRange("vidBBBBBBBB", 140, 2, 10, data, 2, 5, 1000000);
            return true;
        }));
        assertFalse(cold.acknowledge(sent, true, false));
        assertTrue(cold.listTracks(true).get(0).complete());
    }

    @Test public void orphanPartsAreOffloadedButNotLocallyPlayable() throws Exception {
        var store = new AudioSegmentStore(temp.newFolder());
        store.writeSegment(seg("vidBBBBBBBB", 251, "webm", false, 2, new byte[]{1,2,3}), 1000000);
        assertTrue(store.listBestTracksFast().isEmpty());
        var sent = store.listTracks(true).get(0);
        assertTrue(store.exportParts(sent, (parts, duration, file) -> parts.size() == 1 && parts.get(0).seq() == 2));
        assertTrue(store.acknowledge(sent, true, false));
        assertTrue(store.listTracks(true).isEmpty());
    }

    @Test public void verifiedWebmClusterRepairsAResumedSuffixAcrossRestart() throws Exception {
        File root = temp.newFolder();
        String video = "abcdefghijk";
        var store = new AudioSegmentStore(root);
        byte[] init = {1, 2};
        store.writeSegment(seg(video, 251, "webm", true, -1, init), 1000000);
        byte[] shortData = {11, 12, 13};
        byte[] full = {31, 67, -74, 117, -123, 9, 10, 11, 12, 13};
        java.util.function.Function<byte[], UmpAudioTap.CapturedSegment> part = data ->
                new UmpAudioTap.CapturedSegment(video, 251, "webm", "", false, 1, 2, -1, 0, data, data.length);
        store.writeSegment(part.apply(shortData), 1000000);
        var before = store.listTracks(true).get(0);
        byte[] mismatch = full.clone();
        mismatch[9]++;
        assertEquals(AudioSegmentStore.WriteOutcome.DUPLICATE, store.writeSegment(part.apply(mismatch), 1000000));
        assertEquals(AudioSegmentStore.WriteOutcome.WRITTEN, store.writeSegment(part.apply(full), 1000000));
        assertFalse(store.acknowledge(before, true, false));
        var cold = new AudioSegmentStore(root);
        var after = cold.listTracks(true).get(0);
        assertEquals(1, after.segmentCount());
        assertEquals(12, after.captureBytes());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(cold.assemble(video, 251, out));
        assertArrayEquals(concat(init, full), out.toByteArray());
        try (var file = new java.io.RandomAccessFile(root.listFiles()[0], "rw")) {
            file.setLength(file.length() - 1);
        }
        var recovered = new AudioSegmentStore(root);
        out.reset();
        assertTrue(recovered.assemble(video, 251, out));
        assertArrayEquals(concat(init, shortData), out.toByteArray());
    }
}
