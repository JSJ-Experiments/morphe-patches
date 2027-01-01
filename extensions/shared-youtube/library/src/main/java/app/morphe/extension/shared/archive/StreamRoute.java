package app.morphe.extension.shared.archive;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;
import app.morphe.extension.shared.utils.StreamUtils;

/** Opt-in controller observation. Never send a media URL, query a remote host or trigger a ping. */
final class StreamRoute {
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static volatile long next;

    static String endpoint(String value) {
        if (!value.matches("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}/?")) return null;
        String base = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        return Integer.parseInt(base.substring(base.lastIndexOf(':') + 1)) <= 65535 ? base : null;
    }

    // Called by the sampler worker. No queue of controller requests, even under stalled I/O.
    static void sample(String edge, BooleanSupplier valid, Consumer<JSONObject> publish) {
        if (edge == null || SystemClock.elapsedRealtime() < next) return;
        String base = endpoint(SharedYouTubeSettings.ARCHIVE_PROXY_URL.get().trim());
        if (base == null || !busy.compareAndSet(false, true)) return;
        try {
            Utils.runOnBackgroundThread(() -> {
                try {
                    if (!valid.getAsBoolean()) return;
                    String secret = SharedYouTubeSettings.ARCHIVE_PROXY_SECRET.get();
                    long deadline = SystemClock.elapsedRealtime() + 250;
                    JSONObject route = match(get(base, "/connections", secret, deadline), edge);
                    if (route == null) return;
                    try {
                        if (!valid.getAsBoolean()) return;
                        String mode = get(base, "/configs", secret, deadline).optString("mode");
                        if ("direct".equals(mode) || "global".equals(mode) || "rule".equals(mode)) route.put("mode", mode);
                        if (!valid.getAsBoolean()) return;
                        addDelay(route, get(base, "/proxies", secret, deadline));
                    } catch (Exception ignored) { } // Partial controller data is still useful.
                    if (valid.getAsBoolean() && base.equals(endpoint(SharedYouTubeSettings.ARCHIVE_PROXY_URL.get().trim()))) {
                        publish.accept(route);
                    }
                } catch (Exception ignored) {
                    next = SystemClock.elapsedRealtime() + 30_000;
                } finally {
                    next = Math.max(next, SystemClock.elapsedRealtime() + 5000);
                    busy.set(false);
                }
            });
        } catch (RuntimeException ignored) {
            busy.set(false);
        }
    }

    private static JSONObject get(String base, String path, String secret, long deadline) throws Exception {
        int remaining = (int) (deadline - SystemClock.elapsedRealtime());
        if (remaining <= 0) throw new java.net.SocketTimeoutException();
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection(Proxy.NO_PROXY);
        try {
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setConnectTimeout(remaining);
            c.setReadTimeout(remaining);
            if (!secret.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + secret);
            if (c.getResponseCode() != 200) throw new java.io.IOException();
            try (var in = c.getInputStream()) {
                String body = StreamUtils.readText(in, 256 * 1024);
                if (SystemClock.elapsedRealtime() > deadline) throw new java.net.SocketTimeoutException();
                return new JSONObject(body);
            }
        } finally {
            c.disconnect();
        }
    }

    static JSONObject match(JSONObject response, String edge) throws JSONException {
        JSONArray rows = response.getJSONArray("connections");
        JSONObject result = null;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            JSONObject m = row == null ? null : row.optJSONObject("metadata");
            if (m == null || !edge.equalsIgnoreCase(m.optString("host"))) continue;
            if (result != null) return null; // Cannot disambiguate simultaneous sockets.
            result = new JSONObject();
            String network = m.optString("network");
            if ("tcp".equals(network) || "udp".equals(network)) result.put("network", network);
            String ip = m.optString("destinationIP");
            if (ip.matches("[0-9a-fA-F:.]{2,45}")) result.put("destination_ip", ip);
            String rule = row.optString("rule");
            if (rule.matches("[A-Za-z0-9_-]{1,48}")) result.put("rule", rule);
            JSONArray chains = row.optJSONArray("chains");
            if (chains != null && chains.length() <= 8) {
                JSONArray names = new JSONArray();
                for (int j = 0; j < chains.length(); j++) {
                    String name = chains.getString(j);
                    if (name.length() > 64 || name.contains("://")) return null;
                    names.put(name);
                }
                result.put("chain", names);
            }
        }
        return result;
    }

    static void addDelay(JSONObject route, JSONObject response) throws JSONException {
        String node = route.getJSONArray("chain").getString(0);
        JSONArray history = response.getJSONObject("proxies").getJSONObject(node).getJSONArray("history");
        if (history.length() == 0) return;
        int delay = history.getJSONObject(history.length() - 1).optInt("delay", 0);
        if (delay > 0) route.put("cached_delay_ms", delay);
    }
}
