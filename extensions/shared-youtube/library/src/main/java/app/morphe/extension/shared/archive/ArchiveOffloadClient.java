package app.morphe.extension.shared.archive;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.AppCheckPatch;
import app.morphe.extension.shared.patches.OfflineVideoExporter;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * Offloads staged local audio, history spans, events, and thumbnails to the self-hosted archive
 * server under configurable device rules, deduplicating across devices and reclaiming offloaded
 * local audio cache after server ACK.
 */
final class ArchiveOffloadClient {
    private static final long AUTO_THROTTLE_MS = 5 * 60_000L;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 60_000;
    private static final int MAX_BLOBS_PER_CYCLE = 20;

    private static final AtomicBoolean running = new AtomicBoolean();
    private static final AtomicBoolean bootstrapped = new AtomicBoolean();
    private static volatile long lastAutoAttemptElapsedMs;

    private static final class UnauthorizedException extends IOException {
        UnauthorizedException(String message) {
            super(message);
        }
    }

    interface Callback {
        void onComplete(boolean success, String message);
    }

    private ArchiveOffloadClient() {
    }

    static boolean isRunning() {
        return running.get();
    }

    static void scheduleAutoOffload() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastAutoAttemptElapsedMs < AUTO_THROTTLE_MS) {
            return;
        }
        if (!SyncPolicy.canOffloadNow(false)) {
            return;
        }
        lastAutoAttemptElapsedMs = now;
        runAsync(false, null);
    }

    static void triggerManualOffload(@Nullable Callback callback) {
        if (!SyncPolicy.isServerConfigured()) {
            if (callback != null) {
                callback.onComplete(false, "Configure Server URL and Device token first");
            }
            return;
        }
        runAsync(true, callback);
    }

    private static void runAsync(boolean manual, @Nullable Callback callback) {
        if (!running.compareAndSet(false, true)) {
            if (callback != null) {
                callback.onComplete(false, "Offload already in progress");
            }
            return;
        }
        Utils.runOnBackgroundThread(() -> {
            try {
                if (!SyncPolicy.canOffloadNow(manual)) {
                    finish(callback, false, "Offload deferred by device rules");
                    return;
                }
                String summary = executeOffloadCycle();
                finish(callback, true, summary);
            } catch (Exception ex) {
                Logger.printDebug(() -> "Archive offload failed: " + ex.getMessage());
                String err = "Offload failed: " + (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                ListeningArchive.execute(false, db -> db.recordSyncStatus(0L, err));
                finish(callback, false, err);
            } finally {
                running.set(false);
            }
        });
    }

    private static void finish(@Nullable Callback callback, boolean success, String message) {
        if (callback != null) {
            callback.onComplete(success, message);
        }
    }

    /**
     * Runs once per app launch: auto-enrolls with the preconfigured server (preserving the exact
     * same stable device_id across app data clears) and auto-restores synced Morphe settings on
     * fresh install / cleared data.
     */
    static void bootstrapOnLaunch() {
        if (!SyncPolicy.isServerConfigured() || !bootstrapped.compareAndSet(false, true)) {
            return;
        }
        Utils.runOnBackgroundThread(() -> {
            if (!SyncPolicy.canOffloadNow(true)) {
                bootstrapped.set(false); // Retry once network is available.
                return;
            }
            if (!running.compareAndSet(false, true)) {
                return;
            }
            try {
                String baseUrl = SyncPolicy.getServerUrl();
                String deviceName = SyncPolicy.getDeviceName();
                String appId = AppCheckPatch.IS_YOUTUBE_MUSIC ? "youtube_music" : "youtube";
                String appVersion = Utils.getAppVersionName();

                String token = ensureEnrolled(baseUrl, appId, deviceName, appVersion);
                if (token.isEmpty()) return;

                if (SharedYouTubeSettings.ARCHIVE_SYNC_SETTINGS.get()) {
                    String note = ListeningArchive.queryBlocking(
                            db -> SettingsSync.syncNow(db, baseUrl, token, appId, deviceName, appVersion));
                    ListeningArchive.queryBlocking(db -> {
                        db.recordSyncStatus(0L, "Auto-connected (" + SyncPolicy.getStableDeviceId() + ") · " + note);
                        return Boolean.TRUE;
                    });
                }
            } catch (Exception ex) {
                Logger.printDebug(() -> "Archive bootstrap skipped: " + ex.getMessage());
            } finally {
                running.set(false);
            }
        });
    }

    private static String ensureEnrolled(String baseUrl, String appId, String deviceName, String appVersion)
            throws Exception {
        String existing = SyncPolicy.getServerToken();
        if (!existing.isEmpty()) {
            return existing;
        }
        String enrollSecret = SyncPolicy.getEnrollSecret();
        if (enrollSecret.isEmpty()) {
            return "";
        }
        String stableId = SyncPolicy.getStableDeviceId();
        JSONObject req = new JSONObject()
                .put("device_id", stableId)
                .put("device_name", deviceName)
                .put("app_id", appId)
                .put("app_version", appVersion);

        byte[] bytes = req.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + "/v1/devices/enroll").openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("X-Archive-Enroll-Key", enrollSecret);
            conn.setRequestProperty("X-App-Id", appId);
            conn.setRequestProperty("X-Device-Name", deviceName);
            conn.setRequestProperty("X-App-Version", appVersion);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respText = stream == null ? "{}" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            if (code != 200) {
                throw new IOException("Auto-enroll failed: HTTP " + code);
            }
            JSONObject resp = new JSONObject(respText);
            String token = resp.optString("token", "");
            if (token.isEmpty()) {
                throw new IOException("Auto-enroll returned empty token");
            }
            SharedYouTubeSettings.ARCHIVE_SERVER_TOKEN.save(token);
            ListeningArchive.queryBlocking(db -> {
                db.writeMeta("enrolled_device_id", stableId);
                return Boolean.TRUE;
            });
            return token;
        } finally {
            conn.disconnect();
        }
    }

    private static String executeOffloadCycle() throws Exception {
        try {
            return executeOffloadCycleOnce();
        } catch (UnauthorizedException ex) {
            // If token was rotated/revoked while auto-enroll secret is present, re-enroll once transparently.
            if (SyncPolicy.hasEnrollSecret()) {
                SharedYouTubeSettings.ARCHIVE_SERVER_TOKEN.save("");
                return executeOffloadCycleOnce();
            }
            throw ex;
        }
    }

    private static String executeOffloadCycleOnce() throws Exception {
        String baseUrl = SyncPolicy.getServerUrl();
        String deviceName = SyncPolicy.getDeviceName();
        String appId = AppCheckPatch.IS_YOUTUBE_MUSIC ? "youtube_music" : "youtube";
        String appVersion = Utils.getAppVersionName();
        String token = ensureEnrolled(baseUrl, appId, deviceName, appVersion);
        if (token.isEmpty()) {
            throw new IOException("Device token not configured");
        }

        // Step 1: Read pending batch from SQLite on archive IO thread.
        ArchiveStore.PendingBatch batch = ListeningArchive.queryBlocking(db -> db.readPendingBatch(200));
        int pushedSpans = 0;
        int pushedEvents = 0;

        if (!batch.spans().isEmpty() || !batch.events().isEmpty() || !batch.media().isEmpty()) {
            JSONObject body = new JSONObject()
                    .put("app_id", appId)
                    .put("schema_version", 2)
                    .put("installation_id", batch.installationId())
                    .put("media", batch.mediaJson())
                    .put("spans", batch.spansJson())
                    .put("events", batch.eventsJson());
            JSONObject resp = postJson(baseUrl + "/v1/events/batch", token, appId, deviceName, appVersion, body);
            if (!resp.optBoolean("ok", false)) {
                throw new IOException("Batch ingest rejected");
            }
            pushedSpans = batch.spans().size();
            pushedEvents = batch.events().size();
            ListeningArchive.queryBlocking(db -> {
                db.markBatchSynced(batch);
                return Boolean.TRUE;
            });
        }

        // Step 2: Cross-device blob dedupe (/v1/blobs/missing).
        AudioSegmentStore audioStore = StreamAudioCapture.getStore();
        List<AudioSegmentStore.TrackSummary> stagedTracks = audioStore == null
                ? List.of() : audioStore.listBestTracksFast();
        List<ArchiveStore.PendingBlob> offlineRefs = ListeningArchive.queryBlocking(
                db -> db.readUnsyncedOfflineAudioRefs(50));
        List<ArchiveStore.PendingThumbnail> pendingThumbs = ListeningArchive.queryBlocking(
                db -> db.readUnsyncedThumbnails(50));

        JSONArray checkItems = new JSONArray();
        Set<String> stagedVideoIds = new HashSet<>();
        for (AudioSegmentStore.TrackSummary t : stagedTracks) {
            stagedVideoIds.add(t.videoId());
            checkItems.put(new JSONObject().put("kind", "audio").put("video_id", t.videoId()));
        }
        for (ArchiveStore.PendingBlob ref : offlineRefs) {
            if (!stagedVideoIds.contains(ref.videoId())) {
                checkItems.put(new JSONObject().put("kind", "audio").put("video_id", ref.videoId()));
            }
        }
        for (ArchiveStore.PendingThumbnail thumb : pendingThumbs) {
            checkItems.put(new JSONObject().put("kind", "thumbnail").put("video_id", thumb.videoId()));
        }

        JSONObject missingResp = postJson(baseUrl + "/v1/blobs/missing", token, appId, deviceName, appVersion,
                new JSONObject().put("items", checkItems));

        Set<String> missingAudio = new HashSet<>();
        Set<String> missingThumbs = new HashSet<>();
        JSONArray missingArr = missingResp.optJSONArray("missing");
        if (missingArr != null) {
            for (int i = 0; i < missingArr.length(); i++) {
                JSONObject item = missingArr.optJSONObject(i);
                if (item == null) continue;
                String kind = item.optString("kind");
                String vid = item.optString("video_id");
                if ("audio".equals(kind)) missingAudio.add(vid);
                else if ("thumbnail".equals(kind)) missingThumbs.add(vid);
            }
        }
        JSONArray knownAudio = missingResp.optJSONArray("known_audio_ids");
        if (knownAudio != null) {
            for (int i = 0; i < knownAudio.length(); i++) {
                String vid = knownAudio.optString(i);
                if (!vid.isEmpty()) StreamAudioCapture.markServerKnown(vid);
            }
        }

        boolean reclaimOffloaded = SharedYouTubeSettings.ARCHIVE_RECLAIM_OFFLOADED.get();
        int offloadedAudio = 0;
        int reclaimedAudio = 0;
        int offloadedThumbs = 0;

        // Step 3: Offload missing staged audio; mark/reclaim already-known audio.
        if (audioStore != null) {
            for (AudioSegmentStore.TrackSummary track : stagedTracks) {
                String vid = track.videoId();
                if (!missingAudio.contains(vid)) {
                    // Already archived from another device!
                    StreamAudioCapture.markServerKnown(vid);
                    if (reclaimOffloaded) {
                        audioStore.deleteVideo(vid);
                        reclaimedAudio++;
                    }
                    ListeningArchive.queryBlocking(db -> {
                        db.markAudioSynced(vid);
                        return Boolean.TRUE;
                    });
                    continue;
                }
                if (offloadedAudio >= MAX_BLOBS_PER_CYCLE) continue;
                boolean uploaded = uploadStagedAudio(audioStore, track, baseUrl, token, appId, deviceName, appVersion);
                if (uploaded) {
                    offloadedAudio++;
                    StreamAudioCapture.markServerKnown(vid);
                    if (reclaimOffloaded) {
                        audioStore.deleteVideo(vid);
                        reclaimedAudio++;
                    }
                    ListeningArchive.queryBlocking(db -> {
                        db.markAudioSynced(vid);
                        return Boolean.TRUE;
                    });
                }
            }
        }

        // Step 3b: Offload missing Smart Downloads offline audio references (read-only).
        for (ArchiveStore.PendingBlob ref : offlineRefs) {
            String vid = ref.videoId();
            if (stagedVideoIds.contains(vid)) continue;
            if (!missingAudio.contains(vid)) {
                ListeningArchive.queryBlocking(db -> {
                    db.markAudioSynced(vid);
                    return Boolean.TRUE;
                });
                continue;
            }
            if (offloadedAudio >= MAX_BLOBS_PER_CYCLE) break;
            if (uploadOfflineAudio(ref, baseUrl, token, appId, deviceName, appVersion)) {
                offloadedAudio++;
                StreamAudioCapture.markServerKnown(vid);
                ListeningArchive.queryBlocking(db -> {
                    db.markAudioSynced(vid);
                    return Boolean.TRUE;
                });
            }
        }

        // Step 4: Offload missing thumbnails.
        for (ArchiveStore.PendingThumbnail thumb : pendingThumbs) {
            if (!missingThumbs.contains(thumb.videoId())) {
                ListeningArchive.queryBlocking(db -> {
                    db.markThumbnailSynced(thumb.videoId());
                    return Boolean.TRUE;
                });
                continue;
            }
            if (offloadedThumbs >= MAX_BLOBS_PER_CYCLE) break;
            if (uploadBytes(baseUrl + "/v1/blobs/thumbnail/" + thumb.videoId(), token, appId, deviceName,
                    appVersion, "jpg", 0, "thumbnail", "", thumb.jpeg())) {
                offloadedThumbs++;
                ListeningArchive.queryBlocking(db -> {
                    db.markThumbnailSynced(thumb.videoId());
                    return Boolean.TRUE;
                });
            }
        }

        // Step 5: Sync Morphe settings JSON if enabled.
        String settingsNote = "";
        if (SharedYouTubeSettings.ARCHIVE_SYNC_SETTINGS.get()) {
            settingsNote = ListeningArchive.queryBlocking(
                    db -> SettingsSync.syncNow(db, baseUrl, token, appId, deviceName, appVersion));
        }

        StringBuilder summary = new StringBuilder();
        summary.append("Offloaded ").append(offloadedAudio).append(" audio");
        if (reclaimedAudio > 0) summary.append(" (").append(reclaimedAudio).append(" reclaimed)");
        summary.append(", ").append(pushedSpans).append(" spans, ").append(offloadedThumbs).append(" covers");
        if (!settingsNote.isEmpty()) summary.append(" · ").append(settingsNote);

        String finalSummary = summary.toString();
        long syncedAt = System.currentTimeMillis();
        ListeningArchive.queryBlocking(db -> {
            db.recordSyncStatus(syncedAt, finalSummary);
            return Boolean.TRUE;
        });
        return finalSummary;
    }

    private static boolean uploadStagedAudio(
            AudioSegmentStore store, AudioSegmentStore.TrackSummary track,
            String baseUrl, String token, String appId, String deviceName, String appVersion
    ) throws IOException {
        boolean[] ok = new boolean[1];
        String accountId = ListeningArchive.currentAccountId();
        store.exportTrack(track.videoId(), track.itag(), (container, writer) -> {
            HttpURLConnection conn = openBlobPut(
                    baseUrl + "/v1/blobs/audio/" + track.videoId(),
                    token, appId, deviceName, appVersion, container, track.itag(), "stream", accountId);
            try {
                conn.setChunkedStreamingMode(65536);
                try (OutputStream out = conn.getOutputStream()) {
                    writer.writeTo(out);
                }
                ok[0] = conn.getResponseCode() == 200;
            } finally {
                conn.disconnect();
            }
        });
        return ok[0];
    }

    private static boolean uploadOfflineAudio(
            ArchiveStore.PendingBlob ref,
            String baseUrl, String token, String appId, String deviceName, String appVersion
    ) throws IOException {
        boolean[] ok = new boolean[1];
        OfflineVideoExporter.exportOfflineAudio(ref.videoId(), ref.itag(), (container, writer) -> {
            HttpURLConnection conn = openBlobPut(
                    baseUrl + "/v1/blobs/audio/" + ref.videoId(),
                    token, appId, deviceName, appVersion, container, ref.itag(),
                    ArchiveStore.SOURCE_OFFLINE_CACHE, ref.accountId());
            try {
                conn.setChunkedStreamingMode(65536);
                try (OutputStream out = conn.getOutputStream()) {
                    writer.writeTo(out);
                }
                ok[0] = conn.getResponseCode() == 200;
            } finally {
                conn.disconnect();
            }
        });
        return ok[0];
    }

    private static boolean uploadBytes(
            String urlStr, String token, String appId, String deviceName, String appVersion,
            String container, int itag, String source, String accountId, byte[] data
    ) throws IOException {
        HttpURLConnection conn = openBlobPut(urlStr, token, appId, deviceName, appVersion,
                container, itag, source, accountId);
        try {
            conn.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(data);
            }
            return conn.getResponseCode() == 200;
        } finally {
            conn.disconnect();
        }
    }

    private static HttpURLConnection openBlobPut(
            String urlStr, String token, String appId, String deviceName, String appVersion,
            String container, int itag, String source, String accountId
    ) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("PUT");
        conn.setDoOutput(true);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Authorization", "Bearer " + token);
        conn.setRequestProperty("X-App-Id", appId);
        conn.setRequestProperty("X-Device-Name", deviceName);
        conn.setRequestProperty("X-App-Version", appVersion);
        conn.setRequestProperty("X-Archive-Container", container);
        conn.setRequestProperty("X-Archive-Itag", Integer.toString(itag));
        conn.setRequestProperty("X-Archive-Source", source);
        if (accountId != null && !accountId.isEmpty()) {
            conn.setRequestProperty("X-Archive-Account", accountId);
        }
        return conn;
    }

    private static JSONObject postJson(
            String urlStr, String token, String appId, String deviceName, String appVersion, JSONObject body
    ) throws Exception {
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("X-App-Id", appId);
            conn.setRequestProperty("X-Device-Name", deviceName);
            conn.setRequestProperty("X-App-Version", appVersion);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream out = conn.getOutputStream()) {
                out.write(bytes);
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String respText = stream == null ? "{}" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            if (code == 401) {
                throw new UnauthorizedException("HTTP 401: " + respText);
            }
            if (code != 200) {
                throw new IOException("HTTP " + code + ": " + respText);
            }
            return new JSONObject(respText);
        } finally {
            conn.disconnect();
        }
    }
}
