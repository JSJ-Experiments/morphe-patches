package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class PassiveLocationTest {
    @Test public void validatesAndNormalizesBssid() {
        assertEquals("aa:bb:cc:11:22:33", PassiveLocation.cleanBssid("AA:BB:CC:11:22:33"));
        assertNull(PassiveLocation.cleanBssid("02:00:00:00:00:00"));
        assertNull(PassiveLocation.cleanBssid("00:00:00:00:00:00"));
        assertNull(PassiveLocation.cleanBssid("not-a-mac"));
        assertNull(PassiveLocation.cleanBssid(null));
    }

    @Test public void formatsFreshPassiveLocationAndRejectsStaleOrInvalid() throws Exception {
        long now = 1_800_000_000_000L;
        JSONObject ok = PassiveLocation.formatLocation(35.681236, 139.767125, 18.4f, now - 45_000L, now, "fused");
        assertNotNull(ok);
        assertEquals(35.68124, ok.getDouble("lat"), 1e-6);
        assertEquals(139.76713, ok.getDouble("lon"), 1e-6);
        assertEquals(18, ok.getInt("accuracy_m"));
        assertEquals(now - 45_000L, ok.getLong("fix_ts_ms"));
        assertEquals("fused", ok.getString("provider"));

        assertNull(PassiveLocation.formatLocation(0.0, 0.0, 10f, now - 1000L, now, "gps"));
        assertNull(PassiveLocation.formatLocation(95.0, 10.0, 10f, now - 1000L, now, "gps"));
        assertNull(PassiveLocation.formatLocation(35.68, 139.76, 10f, now - 7L * 3600 * 1000, now, "gps"));
    }

    @Test public void selectsStrongestFreshNearbyApsWithoutDummyMacs() throws Exception {
        long nowUs = 1_000_000_000L;
        var list = List.of(
                new PassiveLocation.ApSample("02:00:00:00:00:00", -40, nowUs - 1_000_000L),
                new PassiveLocation.ApSample("AA:BB:CC:00:00:01", -70, nowUs - 1_000_000L),
                new PassiveLocation.ApSample("aa:bb:cc:00:00:01", -55, nowUs - 2_000_000L),
                new PassiveLocation.ApSample("AA:BB:CC:00:00:02", -45, nowUs - 700_000_000L), // stale (>10m)
                new PassiveLocation.ApSample("AA:BB:CC:00:00:03", -60, nowUs - 5_000_000L)
        );
        JSONArray out = PassiveLocation.selectNearby(list, nowUs);
        assertEquals(2, out.length());
        assertEquals("aa:bb:cc:00:00:01", out.getJSONObject(0).getString("bssid"));
        assertEquals(-55, out.getJSONObject(0).getInt("rssi"));
        assertEquals("aa:bb:cc:00:00:03", out.getJSONObject(1).getString("bssid"));
        assertEquals(-60, out.getJSONObject(1).getInt("rssi"));
    }
}
