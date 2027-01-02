package app.morphe.extension.shared.archive;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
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
    private static final long CACHE_TTL_MS = 15_000L;

    private record Cached(String json, long expiresAt, Object netReg, int netChanges) {}
    private static final Map<String, Cached> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > 16;
        }
    };

    static String endpoint(String value) {
        if (!value.matches("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}/?")) return null;
        String base = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        return Integer.parseInt(base.substring(base.lastIndexOf(':') + 1)) <= 65535 ? base : null;
    }

    // Called by the sampler worker. No queue of controller requests, even under stalled I/O.
    static void sample(String edge, BooleanSupplier valid, Consumer<JSONObject> publish) {
        if (edge == null) return;
        String base = endpoint(SharedYouTubeSettings.ARCHIVE_PROXY_URL.get().trim());
        if (base == null) return;
        long now = SystemClock.elapsedRealtime();
        StreamNetwork.Snapshot snap = StreamNetwork.snapshot();
        Object netReg = snap == null ? null : snap.registration();
        int netChanges = snap == null ? 0 : snap.changes();
        synchronized (cache) {
            Cached hit = cache.get(edge);
            if (hit != null && now < hit.expiresAt && hit.netReg == netReg && hit.netChanges == netChanges) {
                try {
                    if (valid.getAsBoolean()) publish.accept(new JSONObject(hit.json).put("cached_route", true));
                } catch (JSONException ignored) {}
                return;
            }
        }
        if (now < next || !busy.compareAndSet(false, true)) return;
        try {
            Utils.runOnBackgroundThread(() -> {
                try {
                    if (!valid.getAsBoolean()) return;
                    String secret = SharedYouTubeSettings.ARCHIVE_PROXY_SECRET.get();
                    long deadline = SystemClock.elapsedRealtime() + 400;
                    JSONObject route = match(get(base, "/connections", secret, deadline, 512 * 1024), edge);
                    if (route == null) return;
                    try {
                        if (!valid.getAsBoolean()) return;
                        String mode = get(base, "/configs", secret, deadline, 64 * 1024).optString("mode");
                        if ("direct".equals(mode) || "global".equals(mode) || "rule".equals(mode)) route.put("mode", mode);
                        if (!valid.getAsBoolean()) return;
                        JSONArray chain = route.optJSONArray("chain");
                        if (chain != null && chain.length() > 0) {
                            String node = chain.getString(0);
                            if (!"DIRECT".equalsIgnoreCase(node) && !"REJECT".equalsIgnoreCase(node)) {
                                String encoded = URLEncoder.encode(node, StandardCharsets.UTF_8.name()).replace("+", "%20");
                                addDelay(route, get(base, "/proxies/" + encoded, secret, deadline, 64 * 1024));
                            }
                        }
                    } catch (Exception ignored) { } // Partial controller data is still useful.
                    if (valid.getAsBoolean() && base.equals(endpoint(SharedYouTubeSettings.ARCHIVE_PROXY_URL.get().trim()))) {
                        synchronized (cache) {
                            cache.put(edge, new Cached(route.toString(),
                                    SystemClock.elapsedRealtime() + CACHE_TTL_MS, netReg, netChanges));
                        }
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

    private static JSONObject get(String base, String path, String secret, long deadline, int maxBytes) throws Exception {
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
                String body = StreamUtils.readText(in, maxBytes);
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
        String firstChain = null;
        int matches = 0;
        for (int i = 0; i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            JSONObject m = row == null ? null : row.optJSONObject("metadata");
            if (m == null || !edge.equalsIgnoreCase(m.optString("host"))) continue;
            JSONArray chains = row.optJSONArray("chains");
            JSONArray names = null;
            if (chains != null && chains.length() <= 8) {
                names = new JSONArray();
                for (int j = 0; j < chains.length(); j++) {
                    String name = chains.getString(j);
                    if (name.length() > 64 || name.contains("://")) return null;
                    names.put(name);
                }
            }
            String chainKey = names == null ? "" : names.toString();
            String network = m.optString("network");
            if (!"tcp".equals(network) && !"udp".equals(network)) network = null;
            String ip = m.optString("destinationIP");
            if (!ip.matches("[0-9a-fA-F:.]{2,45}") || ip.startsWith("198.18.") || ip.startsWith("198.19.") || ip.startsWith("28.0.")) ip = null;
            if (ip == null) {
                String remote = m.optString("remoteDestination");
                if (remote.matches("[0-9a-fA-F:.]{2,45}")) ip = remote;
            }
            String inbound = m.optString("type");
            if (!("Redir".equals(inbound) || "TProxy".equals(inbound) || "TUN".equals(inbound)
                    || "Mixed".equals(inbound) || "Socks5".equals(inbound) || "HTTP".equals(inbound))) inbound = null;
            String rule = row.optString("rule");
            if (!rule.matches("[A-Za-z0-9_-]{1,48}")) rule = null;

            matches++;
            if (result == null) {
                result = new JSONObject();
                firstChain = chainKey;
                if (network != null) result.put("network", network);
                if (ip != null) result.put("destination_ip", ip);
                if (inbound != null) result.put("inbound_type", inbound);
                if (rule != null) result.put("rule", rule);
                if (names != null) result.put("chain", names);
            } else {
                // Parallel sockets to the same CDN edge (e.g. QUIC + TCP) are common;
                // keep the route when all active sockets share the same proxy chain.
                if (!chainKey.equals(firstChain)) return null;
                result.put("multiple_sockets", true);
                if (!java.util.Objects.equals(network, result.optString("network", null))) result.remove("network");
                if (!java.util.Objects.equals(ip, result.optString("destination_ip", null))) result.remove("destination_ip");
                if (!java.util.Objects.equals(inbound, result.optString("inbound_type", null))) result.remove("inbound_type");
                if (!java.util.Objects.equals(rule, result.optString("rule", null))) result.remove("rule");
            }
        }
        return matches > 0 ? result : null;
    }

    static void addDelay(JSONObject route, JSONObject response) throws JSONException {
        JSONArray history = response.optJSONArray("history");
        if (history == null) {
            JSONArray chain = route.optJSONArray("chain");
            if (chain == null || chain.length() == 0) return;
            String node = chain.getString(0);
            JSONObject proxies = response.optJSONObject("proxies");
            JSONObject proxy = proxies == null ? null : proxies.optJSONObject(node);
            history = proxy == null ? null : proxy.optJSONArray("history");
        }
        if (history == null || history.length() == 0) return;
        int delay = history.getJSONObject(history.length() - 1).optInt("delay", 0);
        if (delay > 0) route.put("cached_delay_ms", delay);
    }
}
