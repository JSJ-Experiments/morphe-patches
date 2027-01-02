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
        // Single-proxy endpoint payload (/proxies/<node>) also supplies delay
        JSONObject singleRoute = StreamRoute.match(response, host);
        StreamRoute.addDelay(singleRoute, new JSONObject().put("history",
                new JSONArray().put(new JSONObject().put("delay", 19))));
        assertEquals(19, singleRoute.getInt("cached_delay_ms"));
        // Parallel sockets sharing the same proxy chain retain the route (dropping differing network)
        JSONObject tcpRow = new JSONObject().put("metadata", new JSONObject().put("host", host)
                .put("destinationIP", "2001:db8::1").put("network", "tcp"))
                .put("chains", new JSONArray().put("node")).put("rule", "DomainSuffix");
        rows.put(tcpRow);
        JSONObject merged = StreamRoute.match(response, host);
        assertNotNull(merged);
        assertTrue(merged.getBoolean("multiple_sockets"));
        assertEquals("node", merged.getJSONArray("chain").getString(0));
        assertFalse(merged.has("network"));
        // Conflicting proxy chains on the same edge remain ambiguous and return null
        JSONObject otherProxy = new JSONObject().put("metadata", new JSONObject().put("host", host)
                .put("destinationIP", "2001:db8::2").put("network", "tcp"))
                .put("chains", new JSONArray().put("other-node")).put("rule", "DomainSuffix");
        rows.put(otherProxy);
        assertNull(StreamRoute.match(response, host));
        // Fake-IP falls back to remoteDestination and retains allowlisted inbound_type
        JSONObject redir = new JSONObject().put("metadata", new JSONObject().put("host", host)
                .put("type", "Redir").put("destinationIP", "198.18.0.5").put("remoteDestination", "203.0.113.9")
                .put("network", "tcp"))
                .put("chains", new JSONArray().put("cf-node")).put("rule", "RuleSet");
        JSONObject fakeIpRoute = StreamRoute.match(new JSONObject().put("connections", new JSONArray().put(redir)), host);
        assertNotNull(fakeIpRoute);
        assertEquals("203.0.113.9", fakeIpRoute.getString("destination_ip"));
        assertEquals("Redir", fakeIpRoute.getString("inbound_type"));
    }
}
