package app.morphe.extension.shared.archive;

import android.app.Activity;

import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.Setting;
import app.morphe.extension.shared.settings.preference.AbstractPreferenceFragment;

/**
 * Multi-device & post-clear-data Morphe settings sync backed by the self-hosted archive server.
 *
 * <p>Uses {@link Setting#exportToJson} / {@link Setting#importFromJSON}, which automatically exclude
 * secrets ({@code ARCHIVE_SERVER_URL}, {@code ARCHIVE_SERVER_TOKEN}, {@code ARCHIVE_DEVICE_NAME})
 * marked with {@code ImportExport.EXCLUDE}.
 */
final class SettingsSync {
    private static final String META_SETTINGS_REV = "settings_sync_rev";
    private static final String META_SETTINGS_SHA = "settings_sync_sha";
    private static final int TIMEOUT_MS = 10_000;

    private SettingsSync() {
    }

    private record Checkpoint(long revision, String sha) {}

    private static void saveCheckpoint(long revision, String sha) throws Exception {
        ListeningArchive.queryBlocking(db -> {
            db.writeMeta(META_SETTINGS_REV, Long.toString(revision));
            db.writeMeta(META_SETTINGS_SHA, sha);
            return Boolean.TRUE;
        });
    }

    static String syncNow(String baseUrl, String token, String appId,
                          String deviceName, String appVersion) throws Exception {
        String localJson = exportSettingsOnMainThread();
        if (localJson == null || localJson.isEmpty()) {
            return "settings skipped";
        }
        String localSha = sha256Hex(localJson);
        Checkpoint saved = ListeningArchive.queryBlocking(db ->
                new Checkpoint(db.readMetaLong(META_SETTINGS_REV), db.readMetaString(META_SETTINGS_SHA)));
        long localRev = saved.revision();
        String lastSyncedSha = saved.sha();

        // 1. Fetch current server profile for this app.
        HttpResult remote = requestJson("GET", baseUrl + "/v1/settings/" + appId,
                token, appId, deviceName, appVersion, null);

        if (remote.code == 200 && remote.json != null) {
            long remoteRev = remote.json.optLong("revision", 0L);
            String remoteSha = remote.json.optString("sha256", "");
            String remoteSettings = remote.json.optString("settings", "");

            // Fresh install / cleared data (localRev == 0) OR remote advanced while local unchanged -> pull!
            if (remoteRev > 0 && !remoteSettings.isEmpty()
                    && (localRev == 0 || (remoteRev > localRev && localSha.equals(lastSyncedSha)))) {
                if (!remoteSha.equals(localSha)) {
                    importSettingsOnMainThread(remoteSettings);
                }
                saveCheckpoint(remoteRev, remoteSha);
                return "settings restored (rev " + remoteRev + ")";
            }

            if (remoteSha.equals(localSha)) {
                saveCheckpoint(remoteRev, remoteSha);
                return "settings up to date (rev " + remoteRev + ")";
            }
        } else if (remote.code != 404) {
            throw new IOException("Settings GET failed: HTTP " + remote.code);
        }

        // 2. Push local settings to server.
        JSONObject putBody = new JSONObject()
                .put("base_revision", localRev)
                .put("settings", localJson);
        HttpResult push = requestJson("PUT", baseUrl + "/v1/settings/" + appId,
                token, appId, deviceName, appVersion, putBody.toString());

        if (push.code == 200 && push.json != null) {
            long newRev = push.json.optLong("revision", localRev + 1);
            String newSha = push.json.optString("sha256", localSha);
            saveCheckpoint(newRev, newSha);
            return "settings backed up (rev " + newRev + ")";
        }

        if (push.code == 409 && push.json != null) {
            // Conflict: another device pushed a newer revision; pull server snapshot safely.
            long serverRev = push.json.optLong("revision", localRev);
            String serverSha = push.json.optString("sha256", "");
            String serverSettings = push.json.optString("settings", "");
            if (!serverSettings.isEmpty()) {
                importSettingsOnMainThread(serverSettings);
                saveCheckpoint(serverRev, serverSha);
                return "settings synced from newer device (rev " + serverRev + ")";
            }
        }

        throw new IOException("Settings PUT failed: HTTP " + push.code);
    }

    private static String exportSettingsOnMainThread() {
        AtomicReference<String> ref = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Utils.runOnMainThreadNowOrLater(() -> {
            try {
                ref.set(Setting.exportToJson(null));
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "Settings export failed: " + ex.getMessage());
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return ref.get();
    }

    private static void importSettingsOnMainThread(String json) throws IOException, InterruptedException {
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        Utils.runOnMainThreadNowOrLater(() -> {
            try {
                AbstractPreferenceFragment fragment = AbstractPreferenceFragment.instance.get();
                Activity activity = fragment != null ? fragment.getActivity() : ListeningArchive.getLastActivity();
                if (Setting.importFromJSON(activity, json)) {
                    AbstractPreferenceFragment.setRestartNeeded();
                }
            } catch (RuntimeException ex) {
                failure.set(ex);
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(5, TimeUnit.SECONDS)) throw new IOException("Settings import timed out");
        if (failure.get() != null) throw new IOException("Settings import failed", failure.get());
    }

    private record HttpResult(int code, JSONObject json) {}

    private static HttpResult requestJson(String method, String urlStr, String token, String appId,
                                          String deviceName, String appVersion, String body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(TIMEOUT_MS);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("X-App-Id", appId);
            conn.setRequestProperty("X-Device-Name", deviceName);
            conn.setRequestProperty("X-App-Version", appVersion);
            if (body != null) {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            JSONObject parsed = null;
            if (stream != null) {
                try (InputStream in = stream) {
                    String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    if (!text.isEmpty() && text.trim().startsWith("{")) {
                        parsed = new JSONObject(text);
                    }
                }
            }
            return new HttpResult(code, parsed);
        } finally {
            conn.disconnect();
        }
    }

    static String sha256Hex(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
