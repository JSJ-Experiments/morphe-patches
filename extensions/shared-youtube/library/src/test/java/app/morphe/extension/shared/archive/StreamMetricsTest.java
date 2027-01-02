package app.morphe.extension.shared.archive;

import org.junit.Test;

import static org.junit.Assert.*;

public class StreamMetricsTest {
    @Test public void rangeReportsObservedRateNotPlaybackOrEstimatedBandwidth() throws Exception {
        var sample = new StreamMetrics("https://rr2---sn-test.googlevideo.com/videoplayback?c=ANDROID_MUSIC&drc=1",
                "range", "abcdefghijk", 1000);
        sample.chunk(10000, 1125);
        sample.media();
        sample.audioFormat("abcdefghijk", 140, null);
        sample.chunk(40000, 1500);
        sample.media();
        var json = sample.payload();
        assertEquals(125, json.getLong("ttfb_ms"));
        assertEquals(125, json.getLong("first_media_ms"));
        assertEquals(100, json.getDouble("kb_per_s"), 0);
        assertEquals("aac", json.getString("audio_codec"));
        assertTrue(json.getBoolean("drc"));
        assertFalse(json.has("audio_seconds_per_s"));
        assertEquals("abcdefghijk", sample.videoId());
    }

    @Test public void mixedItemsHaveNoSingleVideoAttribution() throws Exception {
        var sample = new StreamMetrics("https://rr1---sn-x.googlevideo.com/", "sabr", null, 0);
        sample.videoFormat(248);
        sample.videoFormat(99999);
        sample.videoFormat(399);
        sample.audioFormat("abcdefghijk", 251, "lang=en");
        sample.audioFormat("other", 251, "lang=ja");
        var json = sample.payload();
        assertEquals("av1", json.getString("video_codec"));
        assertEquals("opus", json.getString("audio_codec"));
        assertEquals(1, json.getInt("video_changes"));
        assertTrue(json.getBoolean("mixed_items"));
        assertTrue(json.getBoolean("multiple_tracks"));
        assertEquals("", sample.videoId());
        assertFalse(json.toString().contains("lang="));
    }

    @Test public void deadlinesBoundSilentIdleAndBusyStreams() {
        assertEquals(9000, StreamTelemetry.deadline(1000, -1));
        assertEquals(3200, StreamTelemetry.deadline(1000, 1200));
        assertEquals(31000, StreamTelemetry.deadline(1000, 30500));
    }

    @Test public void drcSurvivesTrackChangesAndRequiresExactAttribute() throws Exception {
        for (String client : new String[]{"VISIONOS", "TVHTML5_SIMPLY"}) {
            var sample = new StreamMetrics("https://example.com/?c=" + client, "sabr", null, 0);
            sample.audioFormat("abcdefghijk", 251, "notdrc=1&drc=10");
            assertFalse(sample.payload().has("drc"));
            sample.audioFormat("abcdefghijk", 251, "a=b;drc=1,c=d");
            sample.audioFormat("abcdefghijk", 251, "");
            assertTrue(sample.payload().getBoolean("drc"));
            assertEquals(client, sample.client);
        }
    }

    @Test public void networkOutputIsAllowlisted() throws Exception {
        var wifi = new StreamNetwork.Snapshot("wifi", true, false, 50000, 20000, -64, 7, new Object(), null, null, null, 72).json();
        assertTrue(wifi.getBoolean("vpn"));
        assertFalse(wifi.getBoolean("metered"));
        assertEquals(-64, wifi.getInt("wifi_rssi_dbm"));
        assertEquals(50000, wifi.getInt("estimated_down_kbps"));
        assertFalse(wifi.has("changes"));
        var cell = new StreamNetwork.Snapshot("cellular", false, true, 0, 0, -95, 9, new Object(), "lte", null, null, 0).json();
        assertEquals(72000, wifi.getInt("wifi_link_kbps"));
        assertEquals("lte", cell.getString("cellular"));
        assertFalse(cell.has("wifi_rssi_dbm"));
        assertFalse(cell.has("estimated_down_kbps"));
    }
}
