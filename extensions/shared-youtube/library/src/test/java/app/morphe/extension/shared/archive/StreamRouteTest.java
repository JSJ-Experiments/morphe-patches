package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public class StreamRouteTest {
    @Test public void onlyLiteralLoopbackControllerIsAllowed() {
        assertEquals("http://127.0.0.1:9090", StreamRoute.endpoint("http://127.0.0.1:9090/"));
        for (String url : new String[]{"", "http://localhost:9090", "http://127.0.0.1:9090@remote",
                "http://127.0.0.1:9090/path", "http://127.0.0.1:65536", "http://192.168.1.1:9090"}) {
            assertNull(StreamRoute.endpoint(url));
        }
    }

    @Test public void onlyUniqueMatchingEdgeAndAllowlistedFieldsLeaveController() throws Exception {
        String host = "rr1---sn-test.googlevideo.com";
        JSONObject row = new JSONObject().put("metadata", new JSONObject().put("host", host)
                .put("sourceIP", "private").put("destinationIP", "2001:db8::1").put("network", "udp"))
                .put("chains", new JSONArray().put("node")).put("rule", "DomainSuffix").put("rulePayload", "private");
        JSONArray rows = new JSONArray().put(row);
        JSONObject response = new JSONObject().put("connections", rows);
        assertNull(StreamRoute.match(response, "other"));
        JSONObject route = StreamRoute.match(response, host);
        StreamRoute.addDelay(route, new JSONObject().put("proxies", new JSONObject().put("node",
                new JSONObject().put("history", new JSONArray().put(new JSONObject().put("delay", 42))))));
        assertEquals(42, route.getInt("cached_delay_ms"));
        assertEquals("udp", route.getString("network"));
        assertEquals("2001:db8::1", route.getString("destination_ip"));
        assertFalse(route.toString().contains("private"));
        rows.put(row);
        assertNull(StreamRoute.match(response, host));
    }
}
