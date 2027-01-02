package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Lightweight passive inventory of Cronet endpoints not handled by existing archive extractors.
 * Records only normalized host/path, HTTP status, content-type, byte sizes, and top-level
 * JSON keys or protobuf field numbers — never query strings, headers, cookies, or raw bodies.
 */
public final class UnhandledEndpoints {
    static final int MAX_SAMPLE_BYTES = 16 * 1024;
    private static final int MAX_TRACKED_ENDPOINTS = 128;
    private static final int MAX_CONCURRENT_SAMPLERS = 2;
    private static final int MAX_SCHEMA_FIELDS = 24;
    private static final int MAX_FLUSH_ENTRIES = 40;
    private static final long FLUSH_INTERVAL_MS = 10 * 60_000L;
    private static final long BACKGROUND_FLUSH_MIN_MS = 60_000L;
    private static final long RESAMPLE_INTERVAL_MS = 30 * 60_000L;

    private static final ConcurrentHashMap<String, EndpointStat> stats = new ConcurrentHashMap<>();
    private static final AtomicInteger activeSamplers = new AtomicInteger();
    private static final AtomicLong lastFlushMs = new AtomicLong();
    private static final AtomicLong totalDeltaHits = new AtomicLong();

    static final class EndpointStat {
        final String host;
        final String path;
        final AtomicLong hits = new AtomicLong();
        final AtomicLong unsentHits = new AtomicLong();
        volatile int lastStatus;
        volatile String contentType = "";
        volatile long minBytes = Long.MAX_VALUE;
        volatile long maxBytes;
        volatile long totalBytes;
        volatile long byteSamples;
        volatile long lastSampledMs;
        volatile long lastSeenMs;
        volatile List<String> sampleKeys = List.of();
        volatile List<Integer> sampleProtoFields = List.of();

        EndpointStat(String host, String path) {
            this.host = host;
            this.path = path;
        }
    }

    private UnhandledEndpoints() {}

    @Nullable
    static String[] normalizeTarget(@Nullable String url) {
        if (url == null || url.isEmpty() || url.length() > 16384) return null;
        try {
            URI uri = URI.create(url);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || uri.getPort() != -1) {
                return null;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) return null;
            host = host.toLowerCase(Locale.ROOT);
            // Stream media/Onesie already tracked by StreamTelemetry/StreamAudioCapture.
            if (host.endsWith(".googlevideo.com") || host.equals("googlevideo.com")) return null;
            String rawPath = uri.getRawPath();
            if (rawPath == null || rawPath.isEmpty()) rawPath = "/";
            // Collapse static image CDNs so random asset hashes don't crowd out API endpoints.
            if (host.endsWith(".ggpht.com") || host.endsWith(".googleusercontent.com")) {
                return new String[]{host, "/*"};
            }
            if (host.equals("i.ytimg.com") || host.equals("i9.ytimg.com") || host.equals("img.youtube.com")) {
                if (rawPath.startsWith("/vi/") || rawPath.startsWith("/vi_webp/")) return null;
                if (rawPath.startsWith("/sb/")) return new String[]{host, "/sb/*"};
                return new String[]{host, "/*"};
            }
            String normPath = normalizePath(rawPath);
            return new String[]{host, normPath};
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static String normalizePath(String rawPath) {
        String[] parts = rawPath.split("/", -1);
        StringBuilder sb = new StringBuilder(Math.min(rawPath.length(), 96));
        for (int i = 0; i < parts.length; i++) {
            String seg = parts[i];
            if (i > 0) sb.append('/');
            if (seg.isEmpty()) continue;
            // Replace long opaque IDs/hashes while preserving readable endpoint names.
            if (seg.length() >= 20 || (seg.length() == 11 && seg.matches("[A-Za-z0-9_-]{11}") && i >= 2
                    && !rawPath.startsWith("/youtubei/"))) {
                sb.append("{id}");
            } else {
                sb.append(seg);
            }
            if (sb.length() >= 96) break;
        }
        String out = sb.length() == 0 ? "/" : sb.toString();
        return out.length() > 96 ? out.substring(0, 96) : out;
    }

    @Nullable
    static EndpointStat recordHitAndAcquireSampler(String url) {
        try {
            if (!ListeningArchive.enabled() || ListeningArchive.profileEpoch() == null) return null;
            String[] norm = normalizeTarget(url);
            if (norm == null) return null;
            String host = norm[0], path = norm[1];
            String key = host + path;
            EndpointStat stat = stats.get(key);
            if (stat == null) {
                if (stats.size() >= MAX_TRACKED_ENDPOINTS) return null;
                EndpointStat created = new EndpointStat(host, path);
                EndpointStat prev = stats.putIfAbsent(key, created);
                stat = prev != null ? prev : created;
            }
            long now = System.currentTimeMillis();
            stat.hits.incrementAndGet();
            stat.unsentHits.incrementAndGet();
            stat.lastSeenMs = now;
            totalDeltaHits.incrementAndGet();

            if (now - lastFlushMs.get() >= FLUSH_INTERVAL_MS) {
                flushIfDue(false);
            }

            boolean wantSample = !"/*".equals(path) && !"/sb/*".equals(path)
                    && (stat.lastSampledMs == 0L || now - stat.lastSampledMs >= RESAMPLE_INTERVAL_MS);
            if (wantSample && activeSamplers.incrementAndGet() <= MAX_CONCURRENT_SAMPLERS) {
                stat.lastSampledMs = now;
                return stat;
            }
            if (wantSample) activeSamplers.decrementAndGet();
            return null;
        } catch (RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    static void releaseSampler() {
        activeSamplers.decrementAndGet();
    }

    static void finishSample(EndpointStat stat, long totalBytes, byte[] raw) {
        if (totalBytes > 0) {
            stat.totalBytes += totalBytes;
            stat.byteSamples++;
            if (totalBytes < stat.minBytes) stat.minBytes = totalBytes;
            if (totalBytes > stat.maxBytes) stat.maxBytes = totalBytes;
        }
        if (raw != null && raw.length >= 2) {
            int firstIdx = 0;
            while (firstIdx < raw.length && (raw[firstIdx] == ' ' || raw[firstIdx] == '\n'
                    || raw[firstIdx] == '\r' || raw[firstIdx] == '\t')) firstIdx++;
            byte first = firstIdx < raw.length ? raw[firstIdx] : raw[0];
            if (first == '{' || first == '[') {
                stat.contentType = "json";
                List<String> keys = extractJsonKeys(raw);
                if (!keys.isEmpty()) stat.sampleKeys = keys;
            } else if (first == '<') {
                stat.contentType = "xml/html";
            } else {
                List<Integer> fields = extractProtoFields(raw);
                if (!fields.isEmpty()) {
                    stat.contentType = "protobuf";
                    stat.sampleProtoFields = fields;
                } else if (stat.contentType.isEmpty()) {
                    stat.contentType = "binary";
                }
            }
        }
    }

    public static void flushIfDue(boolean background) {
        try {
            if (totalDeltaHits.get() <= 0 || !ListeningArchive.enabled()) return;
            long now = System.currentTimeMillis();
            long prev = lastFlushMs.get();
            long minGap = background ? BACKGROUND_FLUSH_MIN_MS : FLUSH_INTERVAL_MS;
            if (prev > 0 && now - prev < minGap) return;
            if (!lastFlushMs.compareAndSet(prev, now)) return;
            var guard = ListeningArchive.guard();
            if (!guard.valid()) return;
            JSONObject payload = buildFlushPayload();
            if (payload == null) return;
            ListeningArchive.recordEvent(guard, "unhandled_endpoints", "", payload.toString());
        } catch (Throwable ignored) {}
    }

    @Nullable
    static JSONObject buildFlushPayload() {
        List<EndpointStat> changed = new ArrayList<>();
        for (EndpointStat s : stats.values()) {
            if (s.unsentHits.get() > 0) changed.add(s);
        }
        if (changed.isEmpty()) return null;
        changed.sort(Comparator.comparingLong((EndpointStat s) -> s.unsentHits.get()).reversed());
        JSONArray arr = new JSONArray();
        int limit = Math.min(changed.size(), MAX_FLUSH_ENTRIES);
        long drained = 0;
        for (int i = 0; i < limit; i++) {
            EndpointStat s = changed.get(i);
            long delta = s.unsentHits.getAndSet(0);
            if (delta <= 0) continue;
            drained += delta;
            try {
                JSONObject item = new JSONObject()
                        .put("host", s.host)
                        .put("path", s.path)
                        .put("hits", delta)
                        .put("total_hits", s.hits.get());
                if (s.lastStatus > 0) item.put("status", s.lastStatus);
                if (!s.contentType.isEmpty()) item.put("content_type", s.contentType);
                if (s.byteSamples > 0) {
                    item.put("avg_bytes", s.totalBytes / s.byteSamples);
                    item.put("max_bytes", s.maxBytes);
                }
                List<String> keys = s.sampleKeys;
                if (!keys.isEmpty()) item.put("keys", new JSONArray(keys));
                List<Integer> fields = s.sampleProtoFields;
                if (!fields.isEmpty()) item.put("proto_fields", new JSONArray(fields));
                arr.put(item);
            } catch (Exception ignored) {}
        }
        if (drained > 0) {
            totalDeltaHits.addAndGet(-Math.min(drained, totalDeltaHits.get()));
        }
        if (arr.length() == 0) return null;
        try {
            return new JSONObject().put("endpoints", arr);
        } catch (Exception ignored) {
            return null;
        }
    }

    static List<String> extractJsonKeys(byte[] data) {
        if (data == null || data.length < 2) return List.of();
        int i = 0;
        while (i < data.length && (data[i] == ' ' || data[i] == '\n' || data[i] == '\r' || data[i] == '\t')) i++;
        if (i >= data.length || data[i] != '{') return List.of();
        return scanTopLevelJsonKeys(new String(data, i, data.length - i, StandardCharsets.UTF_8));
    }

    private static List<String> scanTopLevelJsonKeys(String text) {
        Set<String> out = new LinkedHashSet<>();
        int depth = 0;
        boolean inStr = false, esc = false;
        int strStart = -1;
        for (int i = 0; i < text.length() && out.size() < MAX_SCHEMA_FIELDS; i++) {
            char c = text.charAt(i);
            if (inStr) {
                if (esc) { esc = false; continue; }
                if (c == '\\') { esc = true; continue; }
                if (c == '"') {
                    inStr = false;
                    if (depth == 1 && strStart >= 0) {
                        int j = i + 1;
                        while (j < text.length() && (text.charAt(j) == ' ' || text.charAt(j) == '\t'
                                || text.charAt(j) == '\r' || text.charAt(j) == '\n')) j++;
                        if (j < text.length() && text.charAt(j) == ':') {
                            String key = text.substring(strStart, i);
                            if (!key.isEmpty() && key.length() <= 64) out.add(key);
                        }
                    }
                    strStart = -1;
                }
                continue;
            }
            if (c == '"') {
                inStr = true;
                strStart = i + 1;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
                if (depth <= 0) break;
            }
        }
        return new ArrayList<>(out);
    }

    static List<Integer> extractProtoFields(byte[] data) {
        if (data == null || data.length < 2) return List.of();
        Set<Integer> out = new LinkedHashSet<>();
        int pos = 0, len = data.length;
        while (pos < len && out.size() < MAX_SCHEMA_FIELDS) {
            long tag = readVarint(data, pos, len);
            if (tag <= 0) break;
            pos = nextVarintPos(data, pos, len);
            if (pos < 0) break;
            int wire = (int) (tag & 7L);
            int fieldNum = (int) (tag >>> 3);
            if (fieldNum <= 0 || fieldNum > 536_870_911) break;
            switch (wire) {
                case 0 -> {
                    pos = nextVarintPos(data, pos, len);
                    if (pos < 0) return new ArrayList<>(out);
                    out.add(fieldNum);
                }
                case 1 -> {
                    if (pos + 8 > len) return new ArrayList<>(out);
                    pos += 8;
                    out.add(fieldNum);
                }
                case 2 -> {
                    long size = readVarint(data, pos, len);
                    pos = nextVarintPos(data, pos, len);
                    if (pos < 0 || size < 0) return new ArrayList<>(out);
                    out.add(fieldNum);
                    if (size > len - pos) return new ArrayList<>(out);
                    pos += (int) size;
                }
                case 5 -> {
                    if (pos + 4 > len) return new ArrayList<>(out);
                    pos += 4;
                    out.add(fieldNum);
                }
                default -> {
                    return new ArrayList<>(out);
                }
            }
        }
        return new ArrayList<>(out);
    }

    private static long readVarint(byte[] data, int pos, int len) {
        long value = 0;
        int shift = 0;
        while (pos < len && shift < 64) {
            int b = data[pos++] & 0xFF;
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
            shift += 7;
        }
        return -1;
    }

    private static int nextVarintPos(byte[] data, int pos, int len) {
        int shift = 0;
        while (pos < len && shift < 64) {
            int b = data[pos++] & 0xFF;
            if ((b & 0x80) == 0) return pos;
            shift += 7;
        }
        return -1;
    }
}
