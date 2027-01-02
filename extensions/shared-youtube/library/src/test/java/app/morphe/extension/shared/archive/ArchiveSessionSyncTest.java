package app.morphe.extension.shared.archive;

import static org.junit.Assert.*;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class ArchiveSessionSyncTest {
    @Test
    public void accountHashIsStableSha256Hex() {
        String h1 = ArchiveSessionSync.accountHash("acct-1");
        String h2 = ArchiveSessionSync.accountHash("acct-1");
        String h3 = ArchiveSessionSync.accountHash("acct-2");
        assertEquals(64, h1.length());
        assertEquals(h1, h2);
        assertNotEquals(h1, h3);
        assertTrue(h1.matches("[0-9a-f]{64}"));
        assertEquals("", ArchiveSessionSync.accountHash(""));
    }

    @Test
    public void parseRemoteValidatesQueueAndDismiss() throws Exception {
        JSONObject q = new JSONObject()
                .put("videos", new JSONArray().put("dQw4w9WgXcQ").put("kJQP7kiw5Fk"))
                .put("selected", 0)
                .put("repeat", 1)
                .put("playlistIndex", 0);
        JSONObject raw = new JSONObject()
                .put("device_id", "and_1111222233334444")
                .put("device_name", "23127PN0CG")
                .put("video_id", "dQw4w9WgXcQ")
                .put("position_ms", 54321L)
                .put("kind", "VIDEO")
                .put("playlist_id", "RDdQw4w9WgXcQ")
                .put("queue", q)
                .put("captions", true)
                .put("dismissed", false)
                .put("updated_ms", 1798863000000L);

        var parsed = ArchiveSessionSync.parseRemote(raw);
        assertNotNull(parsed);
        assertEquals("23127PN0CG", parsed.deviceName());
        assertEquals("dQw4w9WgXcQ", parsed.videoId());
        assertEquals(54321L, parsed.positionMs());
        assertEquals("RDdQw4w9WgXcQ", parsed.playlistId());
        assertNotNull(parsed.queue());
        assertEquals(2, parsed.queue().videoIds().size());
        assertEquals(Integer.valueOf(1), parsed.queue().repeatMode());
        assertEquals(Boolean.TRUE, parsed.captionsEnabled());
        assertFalse(parsed.dismissed());

        // Dismissed payload without video_id is still valid so other devices clear their miniplayer
        JSONObject dismissed = new JSONObject()
                .put("device_id", "and_9999")
                .put("device_name", "24018RPACC")
                .put("dismissed", true)
                .put("updated_ms", 1798863005000L);
        var parsedDismiss = ArchiveSessionSync.parseRemote(dismissed);
        assertNotNull(parsedDismiss);
        assertTrue(parsedDismiss.dismissed());
    }
}
