package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * Lightweight cross-device Continue Watching session sync via the self-hosted archive server.
 * Runs strictly on a single background daemon thread with short timeouts so playback and launch never stall.
 */
public final class ArchiveSessionSync {
    private static final long LIVE_PUSH_MIN_INTERVAL_MS = 15_000L;
    private static final int CONNECT_TIMEOUT_MS = 2_500;
    private static final int READ_TIMEOUT_MS = 3_000;

    private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Archive-session");
        t.setDaemon(true);
        return t;
    });

    private static volatile long lastPushElapsedMs;
    private static volatile String lastPushedSignature = "";

    public record RemoteQueue(List<String> videoIds, int selectedIndex,
                              @Nullable Integer repeatMode, @Nullable Integer playlistIndex) {}

    public record RemoteSession(String deviceId, String deviceName, String videoId, long positionMs,
                                String kind, String playlistId, @Nullable RemoteQueue queue,
                                @Nullable Boolean captionsEnabled, boolean dismissed, long updatedMs) {}

    private ArchiveSessionSync() {}

    public static boolean isConfigured() {
        try {
            if (!SharedYouTubeSettings.ARCHIVE_OFFLOAD_ENABLED.get()) return false;
            if (AuthUtils.isIncognito()) return false;
            if (Utils.getContext() == null) return false;
            String url = SyncPolicy.getServerUrl();
            String token = SyncPolicy.getServerToken();
            return SyncPolicy.isValidServerUrl(url) && !token.isEmpty();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    public static String localDeviceId() {
        try {
            return SyncPolicy.getStableDeviceId();
        } catch (RuntimeException | LinkageError ignored) {
            return "";
        }
    }

    public static String accountHash(String account) {
        if (account == null || account.isEmpty()) return "";
        try {
            return SettingsSync.sha256Hex("morphe-session-v1:" + account);
        } catch (Exception ignored) {
            return "";
        }
    }

    public static void pushAsync(String appId, String account, String videoId, long positionMs,
                                 String kind, String playlistId, @Nullable JSONObject queueJson,
                                 @Nullable Boolean captionsEnabled, boolean dismissed,
                                 long updatedMs, boolean liveTick, boolean allowLiveTicks) {
        try {
            if (liveTick && !allowLiveTicks) return;
            if (!isConfigured()) return;
            String hash = accountHash(account);
            if (hash.isEmpty()) return;
            long nowElapsed = android.os.SystemClock.elapsedRealtime();
            String sig = hash + "|" + videoId + "|" + (positionMs / 1000L) + "|" + playlistId + "|" + dismissed;
            if (liveTick && (nowElapsed - lastPushElapsedMs < LIVE_PUSH_MIN_INTERVAL_MS || sig.equals(lastPushedSignature))) {
                return;
            }
            if (!liveTick && sig.equals(lastPushedSignature) && nowElapsed - lastPushElapsedMs < 2_000L) {
                return;
            }
            lastPushElapsedMs = nowElapsed;
            lastPushedSignature = sig;
            String baseUrl = SyncPolicy.getServerUrl();
            String token = SyncPolicy.getServerToken();
            String deviceName = SyncPolicy.getDeviceName();
            executor.execute(() -> {
                try {
                    if (AuthUtils.isIncognito()) return;
                    JSONObject body = new JSONObject()
                            .put("account_hash", hash)
                            .put("video_id", videoId == null ? "" : videoId)
                            .put("position_ms", Math.max(0L, positionMs))
                            .put("kind", kind == null ? "VIDEO" : kind)
                            .put("playlist_id", playlistId == null ? "" : playlistId)
                            .put("dismissed", dismissed)
                            .put("updated_ms", updatedMs)
                            .put("device_name", deviceName);
                    if (captionsEnabled != null) body.put("captions", captionsEnabled);
                    if (queueJson != null && !dismissed) body.put("queue", queueJson);
                    byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                    HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/v1/session/" + appId).openConnection();
                    try {
                        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                        conn.setReadTimeout(READ_TIMEOUT_MS);
                        conn.setRequestMethod("PUT");
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Authorization", "Bearer " + token);
                        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                        conn.setFixedLengthStreamingMode(payload.length);
                        try (OutputStream out = conn.getOutputStream()) {
                            out.write(payload);
                        }
                        int code = conn.getResponseCode();
                        Logger.printDebug(() -> "Continue watching session push HTTP " + code);
                    } finally {
                        conn.disconnect();
                    }
                } catch (Exception ex) {
                    Logger.printDebug(() -> "Continue watching session push skipped: " + ex.getMessage());
                }
            });
        } catch (RuntimeException | LinkageError ignored) {}
    }

    public static void pullAsync(String appId, String account, Consumer<RemoteSession> callback) {
        try {
            if (!isConfigured()) {
                Utils.runOnMainThread(() -> callback.accept(null));
                return;
            }
            String hash = accountHash(account);
            if (hash.isEmpty()) {
                Utils.runOnMainThread(() -> callback.accept(null));
                return;
            }
            String baseUrl = SyncPolicy.getServerUrl();
            String token = SyncPolicy.getServerToken();
            executor.execute(() -> {
                RemoteSession result = null;
                try {
                    if (!AuthUtils.isIncognito()) {
                        String urlStr = baseUrl + "/v1/session/" + appId + "?account_hash="
                                + URLEncoder.encode(hash, "UTF-8");
                        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
                        try {
                            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                            conn.setReadTimeout(READ_TIMEOUT_MS);
                            conn.setRequestMethod("GET");
                            conn.setRequestProperty("Authorization", "Bearer " + token);
                            int code = conn.getResponseCode();
                            if (code == 200) {
                                try (InputStream in = conn.getInputStream()) {
                                    byte[] raw = readBounded(in, 256 * 1024);
                                    JSONObject root = new JSONObject(new String(raw, StandardCharsets.UTF_8));
                                    JSONObject s = root.optJSONObject("session");
                                    if (s != null) {
                                        result = parseRemote(s);
                                    }
                                }
                            }
                        } finally {
                            conn.disconnect();
                        }
                    }
                } catch (Exception ex) {
                    Logger.printDebug(() -> "Continue watching session pull skipped: " + ex.getMessage());
                }
                final RemoteSession finalResult = result;
                Utils.runOnMainThread(() -> callback.accept(finalResult));
            });
        } catch (RuntimeException | LinkageError ignored) {
            Utils.runOnMainThread(() -> callback.accept(null));
        }
    }

    @Nullable
    static RemoteSession parseRemote(JSONObject s) {
        try {
            boolean dismissed = s.optBoolean("dismissed", false);
            String videoId = s.optString("video_id", "");
            if (!dismissed && !AudioSegmentStore.isSafeVideoId(videoId)) return null;
            long updatedMs = s.optLong("updated_ms", 0L);
            if (updatedMs <= 0L) return null;
            RemoteQueue queue = null;
            JSONObject q = s.optJSONObject("queue");
            if (q != null && !dismissed) {
                JSONArray vids = q.optJSONArray("videos");
                if (vids != null && vids.length() > 0 && vids.length() <= 500) {
                    List<String> list = new ArrayList<>(vids.length());
                    boolean ok = true;
                    for (int i = 0; i < vids.length(); i++) {
                        String id = vids.optString(i, "");
                        if (!AudioSegmentStore.isSafeVideoId(id)) {
                            ok = false;
                            break;
                        }
                        list.add(id);
                    }
                    int sel = q.optInt("selected", -1);
                    if (ok && sel >= 0 && sel < list.size() && videoId.equals(list.get(sel))) {
                        Integer rep = q.has("repeat") && !q.isNull("repeat") ? q.optInt("repeat") : null;
                        Integer pi = q.has("playlistIndex") && !q.isNull("playlistIndex") ? q.optInt("playlistIndex") : null;
                        queue = new RemoteQueue(list, sel, rep, pi);
                    }
                }
            }
            Boolean captions = s.has("captions") && !s.isNull("captions") ? s.optBoolean("captions") : null;
            return new RemoteSession(
                    s.optString("device_id", ""),
                    s.optString("device_name", ""),
                    videoId,
                    Math.max(0L, s.optLong("position_ms", 0L)),
                    s.optString("kind", "VIDEO"),
                    s.optString("playlist_id", ""),
                    queue,
                    captions,
                    dismissed,
                    updatedMs
            );
        } catch (Exception ignored) {
            return null;
        }
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            total += n;
            if (total > maxBytes) throw new IllegalArgumentException("Session response too large");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
