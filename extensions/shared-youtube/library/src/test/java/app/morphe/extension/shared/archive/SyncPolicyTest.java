package app.morphe.extension.shared.archive;

import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class SyncPolicyTest {

    @Test
    public void validatesServerUrlsAndSsidAllowlist() {
        assertTrue(SyncPolicy.isValidServerUrl("https://archive.example.com"));
        assertTrue(SyncPolicy.isValidServerUrl("http://100.64.0.10:8787"));
        assertFalse(SyncPolicy.isValidServerUrl(""));
        assertFalse(SyncPolicy.isValidServerUrl("ftp://example.com"));
        assertFalse(SyncPolicy.isValidServerUrl("http://a"));

        assertTrue(SyncPolicy.isSsidAllowed("\"HomeWiFi\"", ""));
        assertTrue(SyncPolicy.isSsidAllowed("\"HomeWiFi\"", "Office, HomeWiFi"));
        assertFalse(SyncPolicy.isSsidAllowed("\"CafeWiFi\"", "Office, HomeWiFi"));
        assertFalse(SyncPolicy.isSsidAllowed("<unknown ssid>", "HomeWiFi"));
        assertFalse(SyncPolicy.isSsidAllowed(null, "HomeWiFi"));
    }

    @Test
    public void enforcesAutoOffloadRules() {
        // Allowed when on unmetered Wi-Fi, sufficient battery, not incognito
        assertTrue(SyncPolicy.isAutoOffloadAllowed(
                true, true, false, false, false, 80, 70, true, true, true, true, false, false));

        // Blocked in incognito
        assertFalse(SyncPolicy.isAutoOffloadAllowed(
                true, true, true, false, true, 100, 70, true, true, true, true, false, true));

        // Blocked when wifiOnly=true and not on unmetered Wi-Fi
        assertFalse(SyncPolicy.isAutoOffloadAllowed(
                true, true, false, false, true, 100, 70, true, false, true, true, false, true));

        // Blocked when idleOnly=true and screen is awake
        assertFalse(SyncPolicy.isAutoOffloadAllowed(
                true, true, false, false, true, 100, 70, false, false, true, true, true, false));

        // Allowed when idleOnly=true and screen is off / idle
        assertTrue(SyncPolicy.isAutoOffloadAllowed(
                true, true, false, false, true, 100, 70, false, false, true, true, true, true));

        // Blocked when chargingOnly=true and not charging
        assertFalse(SyncPolicy.isAutoOffloadAllowed(
                true, true, false, true, false, 95, 70, false, false, true, true, false, true));
    }

    @Test
    public void serializesDashboardJsonWithAllMetrics() throws Exception {
        StorageMetrics.Snapshot snap = new StorageMetrics.Snapshot(
                4L * 1024 * 1024, 1L * 1024 * 1024, 10,
                16L * 1024 * 1024, 5, 1,
                20, 45, 3, 1,
                6L * 1024 * 1024, 14L * 1024 * 1024,
                2, 3, 15, 30,
                4096L * 1024 * 1024, 4L * 1024 * 1024 * 1024,
                1_000_000L, 0L, 1_000_000L + StorageMetrics.MS_PER_DAY * 2, List.of()
        );
        JSONObject json = StorageMetrics.toDashboardJson(snap, "JSJ Music", "me@example.com", false, "Local staging only");
        assertEquals("JSJ Music", json.getString("appName"));
        assertEquals(20L * 1024 * 1024, json.getLong("totalBytes"));
        assertEquals(4L * 1024 * 1024, json.getLong("dbFileBytes"));
        assertEquals(3L * 1024 * 1024, json.getLong("metadataDbBytes"));
        assertEquals(1L * 1024 * 1024, json.getLong("thumbnailBytes"));
        assertEquals("me@example.com", json.getString("currentAccount"));
        assertFalse(json.getBoolean("serverConfigured"));
        assertTrue(StorageDashboardHtml.HTML.contains("window.renderDashboard"));

        String id1 = SyncPolicy.formatStableDeviceId("9774d56d682e549c");
        String id2 = SyncPolicy.formatStableDeviceId("9774d56d682e549c");
        String idOther = SyncPolicy.formatStableDeviceId("deadbeef12345678");
        assertEquals(id1, id2);
        assertNotEquals(id1, idOther);
        assertTrue(id1.startsWith("and_"));
        assertEquals(20, id1.length());
    }
}
