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

    private static final AtomicBoolean deferred = new AtomicBoolean();

    // Coalesce background/stop callbacks and trailing telemetry. No polling when idle.
    static void scheduleAutoOffload() {
        if (!SharedYouTubeSettings.ARCHIVE_OFFLOAD_ENABLED.get() || !ListeningArchive.enabled()) return;
        if (!deferred.compareAndSet(false, true)) return;
        long wait = lastAutoAttemptElapsedMs == 0 ? 0 :
                lastAutoAttemptElapsedMs + AUTO_THROTTLE_MS - SystemClock.elapsedRealtime();
        long version = ListeningArchive.currentGeneration();
        Utils.runOnMainThreadDelayed(() -> {
            deferred.set(false);
            if (version != ListeningArchive.currentGeneration() || !ListeningArchive.enabled()) return;
            lastAutoAttemptElapsedMs = SystemClock.elapsedRealtime();
            if (running.get()) scheduleAutoOffload();
            else runAsync(false, null);
        }, Math.max(3500, wait));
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
                String summary = executeOffloadCycle(manual);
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
        if (bootstrapped.get() || !SyncPolicy.isServerConfigured() || !bootstrapped.compareAndSet(false, true)) {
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
                    String note = SettingsSync.syncNow(baseUrl, token, appId, deviceName, appVersion);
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

    private static String executeOffloadCycle(boolean manual) throws Exception {
        try {
            return executeOffloadCycleOnce(manual);
        } catch (UnauthorizedException ex) {
            // If token was rotated/revoked while auto-enroll secret is present, re-enroll once transparently.
            if (SyncPolicy.hasEnrollSecret()) {
                SharedYouTubeSettings.ARCHIVE_SERVER_TOKEN.save("");
                return executeOffloadCycleOnce(manual);
            }
            throw ex;
        }
    }

    private static String executeOffloadCycleOnce(boolean manual) throws Exception {
        String baseUrl = SyncPolicy.getServerUrl();
        String deviceName = SyncPolicy.getDeviceName();
        String appId = AppCheckPatch.IS_YOUTUBE_MUSIC ? "youtube_music" : "youtube";
        String appVersion = Utils.getAppVersionName();
        String token = ensureEnrolled(baseUrl, appId, deviceName, appVersion);
        if (token.isEmpty()) {
            throw new IOException("Device token not configured");
        }

        // Step 1: Cross-device blob dedupe (/v1/blobs/missing).
        AudioSegmentStore audioStore = StreamAudioCapture.getStore();
        List<AudioSegmentStore.TrackSummary> stagedTracks = audioStore == null
                ? List.of() : audioStore.listBestTracksFast();
        List<ArchiveStore.PendingBlob> offlineRefs = ListeningArchive.queryBlocking(
                db -> db.readUnsyncedOfflineAudioRefs(50));
        List<ArchiveStore.PendingThumbnail> pendingThumbs = ListeningArchive.queryBlocking(
                db -> db.readUnsyncedThumbnails(50));

        JSONArray checkItems = new JSONArray();
        var offline = new java.util.HashMap<String, ArchiveStore.PendingBlob>();
        for (var ref : offlineRefs) {
            var info = OfflineVideoExporter.getOfflineAudioInfo(ref.videoId());
            if (info == null || info.itag() != ref.itag() || info.length() <= 0) continue;
            var existing = offline.get(ref.videoId());
            if (existing == null || AudioItags.rank(ref.itag()) > AudioItags.rank(existing.itag())) {
                offline.put(ref.videoId(), new ArchiveStore.PendingBlob(ref.videoId(), info.itag(), info.container(),
                        ref.accountId(), info.length()));
            }
        }
        for (var track : stagedTracks) {
            var ref = offline.get(track.videoId());
            if (track.trackKey().isEmpty() && ref != null) {
                if (!track.complete() || AudioItags.rank(ref.itag()) > AudioItags.rank(track.itag())) continue;
                offline.remove(track.videoId());
            }
            checkItems.put(audioDescriptor(track.videoId(), track.trackKey(), track.itag(), track.complete(), track.captureBytes()));
        }
        for (var ref : offline.values()) {
            checkItems.put(audioDescriptor(ref.videoId(), "", ref.itag(), true, ref.length()));
        }
        for (ArchiveStore.PendingThumbnail thumb : pendingThumbs) {
            checkItems.put(new JSONObject().put("kind", "thumbnail").put("video_id", thumb.videoId()));
        }

        JSONObject missingResp = postJson(baseUrl + "/v1/blobs/missing", token, appId, deviceName, appVersion,
                new JSONObject().put("items", checkItems));

        if (!missingResp.optBoolean("ok") || missingResp.optInt("audio_protocol") != 2) {
            throw new IOException("Track-aware archive server required; staged audio retained");
        }
        // Step 2: Read pending batch from SQLite on archive IO thread.
        long generation=ListeningArchive.currentGeneration();
        ArchiveStore.PendingBatch first = ListeningArchive.queryBlocking(db -> {
            db.applyForgotten(missingResp.optJSONArray("forgotten"));
            TextArchive.schedule(db, ListeningArchive.historyAccount());
            return db.readPendingBatch(200);
        });
        int pushedSpans = 0;
        int pushedEvents = 0;

        int pages=manual?20:3;
        for (int page=0;page<pages;page++) {
            var batch=page==0?first:ListeningArchive.queryBlocking(db->db.readPendingBatch(200));
            if (generation!=ListeningArchive.currentGeneration() || !ListeningArchive.enabled()
                    || !first.installationId().equals(batch.installationId())) return "Archive stopped";
            if (batch.spans().isEmpty() && batch.events().isEmpty() && batch.media().isEmpty()) break;
            JSONObject body = new JSONObject()
                    .put("app_id", appId)
                    .put("schema_version", 2)
                    .put("installation_id", batch.installationId())
                    .put("media", batch.mediaJson())
                    .put("spans", batch.spansJson())
                    .put("events", batch.eventsJson());
            JSONObject resp = postJson(baseUrl + "/v1/events/batch", token, appId, deviceName, appVersion, body);
            if (!resp.optBoolean("ok", false) || resp.optInt("schema_version") != 2
                    || !batch.installationId().equals(resp.optString("installation_id"))
                    || resp.optInt("accepted_spans", -1) != batch.spans().size()
                    || resp.optInt("accepted_events", -1) != batch.events().size()) {
                throw new IOException("Batch ingest rejected");
            }
            pushedSpans += batch.spans().size();
            pushedEvents += batch.events().size();
            ListeningArchive.queryBlocking(db -> {
                db.markBatchSynced(batch);
                return Boolean.TRUE;
            });
            if (!batch.more()) break;
            if (page+1==pages) scheduleAutoOffload();
        }

        Set<AudioKey> missingAudio = new HashSet<>(), presentAudio = new HashSet<>();
        Set<String> missingThumbs = new HashSet<>();
        for (String status : new String[]{"missing", "present"}) {
            JSONArray descriptors = missingResp.getJSONArray(status);
            for (int i = 0; i < descriptors.length(); i++) {
                JSONObject item = descriptors.getJSONObject(i);
                String vid = item.getString("video_id");
                if ("audio".equals(item.getString("kind"))) {
                    ("missing".equals(status) ? missingAudio : presentAudio).add(new AudioKey(vid,
                            item.getString("track_key"), item.getInt("itag"), item.getBoolean("is_complete")));
                } else if ("missing".equals(status)) missingThumbs.add(vid);
            }
        }
        JSONArray known = missingResp.getJSONArray("known_audio");
        StreamAudioCapture.refreshServerSnapshot();
        for (int i = 0; i < known.length(); i++) {
            JSONObject item = known.getJSONObject(i);
            if (item.optInt("is_complete") == 1) StreamAudioCapture.markServerKnown(
                    item.getString("video_id"), item.getString("track_key"), item.getInt("itag"));
        }

        boolean reclaimOffloaded = SharedYouTubeSettings.ARCHIVE_RECLAIM_OFFLOADED.get();
        int offloadedAudio = 0, reclaimedAudio = 0, offloadedThumbs = 0;
        if (audioStore != null && missingResp.optInt("parts_protocol") == 1) {
            // A manual press can drain a normal backlog; cap both the requests and source bytes.
            long remainingBytes = manual ? 256L << 20 : 64L << 20;
            for (var track : audioStore.listTracks(true)) {
                if (offloadedAudio >= (manual ? 100 : MAX_BLOBS_PER_CYCLE) || remainingBytes <= 0) {
                    scheduleAutoOffload();
                    break;
                }
                if (track.serverAcked() && !reclaimOffloaded) continue;
                remainingBytes -= track.fileBytes();
                boolean[] complete = {false};
                if (!audioStore.exportParts(track, (parts, duration, file) -> {
                    JSONArray rows = new JSONArray();
                    for (var part : parts) {
                        // An older receiver cannot acknowledge the complete manifest.
                        if (part.type()>=4 && !missingResp.optBoolean("cluster_fragments")) return false;
                        rows.put(new JSONArray().put(part.type()).put(part.seq()).put(part.offset())
                                .put(part.start()).put(part.duration()).put(part.size()).put(part.hash()));
                    }
                    JSONObject manifest = new JSONObject().put("video", track.videoId()).put("track", track.trackKey())
                            .put("itag", track.itag()).put("container", track.container()).put("duration", duration)
                            .put("installation", first.installationId()).put("parts", rows);
                    JSONObject check = postJson(baseUrl + "/v1/parts/missing", token, appId, deviceName, appVersion, manifest);
                    JSONArray missing = check.getJSONArray("missing");
                    Set<String> needed = new HashSet<>();
                    for (int i = 0; i < missing.length(); i++) needed.add(missing.getString(i));
                    manifest.put("send", missing);
                    byte[] header = manifest.toString().getBytes(StandardCharsets.UTF_8);
                    long length = 4L + header.length;
                    Set<String> counted = new HashSet<>();
                    for (var part : parts) if (needed.contains(part.hash()) && counted.add(part.hash())) length += part.size();
                    String expected = AudioSegmentStore.hex(java.security.MessageDigest.getInstance("SHA-256").digest(header));
                    HttpURLConnection c = openBlobPut(baseUrl + "/v1/parts", token, appId, deviceName,
                            appVersion, track.container(), track.itag(), "stream", "");
                    try {
                        c.setInstanceFollowRedirects(false);
                        c.setFixedLengthStreamingMode(length);
                        try (var out = new java.io.DataOutputStream(c.getOutputStream())) {
                            out.writeInt(header.length);
                            out.write(header);
                            byte[] buffer = new byte[32768];
                            for (var part : parts) if (needed.remove(part.hash())) {
                                AudioSegmentStore.writePart(file, part, out, buffer);
                            }
                        }
                        if (c.getResponseCode() != 200) return false;
                        try (InputStream in = c.getInputStream()) {
                            JSONObject ack = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                            if (!ack.optBoolean("ok") || !expected.equals(ack.optString("manifest_sha256"))) return false;
                            complete[0] = ack.optBoolean("complete");
                            return true;
                        }
                    } finally {
                        c.disconnect();
                    }
                })) continue;
                offloadedAudio++;
                if (complete[0]) StreamAudioCapture.markServerKnown(track.videoId(), track.trackKey(), track.itag());
                // The receipt covers every original record, not just a playable prefix.
                boolean reclaim = reclaimOffloaded;
                if (audioStore.acknowledge(track, reclaim, false)) {
                    if (reclaim) reclaimedAudio++;
                    ListeningArchive.queryBlocking(db -> {
                        db.markAudioSynced(track.videoId(), track.trackKey(), track.itag(), ArchiveStore.SOURCE_STREAM);
                        return Boolean.TRUE;
                    });
                }
            }
            stagedTracks = List.of(); // Never upload the same stream again through the legacy blob path.
        }
        for (var track : stagedTracks) {
            String vid = track.videoId(), variant = track.trackKey();
            if (variant.isEmpty() && offline.containsKey(vid)) continue;
            AudioKey lane = new AudioKey(vid, variant, track.itag(), track.complete());
            if (missingAudio.contains(lane)) {
                if (offloadedAudio >= MAX_BLOBS_PER_CYCLE ||
                        !uploadStagedAudio(audioStore, track, baseUrl, token, appId, deviceName, appVersion)) continue;
                offloadedAudio++;
            } else if (!presentAudio.contains(lane)) continue;
            if (track.complete()) StreamAudioCapture.markServerKnown(vid, variant, track.itag());
            // Keep partial bases for later progress. They remain first in line for quota eviction.
            boolean reclaim = reclaimOffloaded && track.complete();
            if (track.serverAcked() && !reclaim && presentAudio.contains(lane)) continue;
            if (!audioStore.acknowledge(track, reclaim)) continue;
            if (reclaim) reclaimedAudio++;
            if (track.serverAcked()) continue;
            ListeningArchive.queryBlocking(db -> {
                db.markAudioSynced(vid, variant, track.itag(), ArchiveStore.SOURCE_STREAM);
                return Boolean.TRUE;
            });
        }
        for (var ref : offline.values()) {
            String vid = ref.videoId();
            AudioKey lane = new AudioKey(vid, "", ref.itag(), true);
            if (missingAudio.contains(lane)) {
                if (offloadedAudio >= MAX_BLOBS_PER_CYCLE ||
                        !uploadOfflineAudio(ref, baseUrl, token, appId, deviceName, appVersion)) continue;
                offloadedAudio++;
            } else if (!presentAudio.contains(lane)) continue;
            StreamAudioCapture.markServerKnown(vid, "", ref.itag());
            ListeningArchive.queryBlocking(db -> {
                db.markAudioSynced(vid, "", ref.itag(), ArchiveStore.SOURCE_OFFLINE_CACHE);
                return Boolean.TRUE;
            });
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

        int sheets=0;
        if (missingResp.optInt("storyboards")==1) {
            int limit=manual?20:4;
            while (sheets<limit && generation==ListeningArchive.currentGeneration()
                    && ListeningArchive.enabled() && SharedYouTubeSettings.ARCHIVE_ART.get()) {
                var item=ListeningArchive.queryBlocking(StoryboardArchive::next);
                if (item==null) break;
                String url=baseUrl+"/v1/storyboards";
                var header=item.header().put("installation",first.installationId());
                JSONObject receipt=postJson(url,token,appId,deviceName,appVersion,header);
                if (receipt.optBoolean("missing")) {
                    if (generation!=ListeningArchive.currentGeneration() || !ListeningArchive.enabled()
                            || !SharedYouTubeSettings.ARCHIVE_ART.get()) break;
                    header.put("jpeg",android.util.Base64.encodeToString(item.jpeg(),android.util.Base64.NO_WRAP));
                    receipt=postJson(url,token,appId,deviceName,appVersion,header);
                }
                if (!receipt.optBoolean("ok") || !item.digest().equals(receipt.optString("digest")))
                    throw new IOException("Storyboard receipt missing");
                ListeningArchive.queryBlocking(store->{
                    if (generation==ListeningArchive.currentGeneration())
                        store.textDatabase().delete("storyboards","rowid=? AND digest=?",
                                new String[]{Long.toString(item.row()),item.digest()});
                    return true;
                });
                sheets++;
            }
            if (sheets==limit) scheduleAutoOffload();
        }
        // Step 5: Sync Morphe settings JSON if enabled.
        String settingsNote = "";
        if (SharedYouTubeSettings.ARCHIVE_SYNC_SETTINGS.get()) {
            settingsNote = SettingsSync.syncNow(baseUrl, token, appId, deviceName, appVersion);
        }

        if (offloadedAudio >= MAX_BLOBS_PER_CYCLE
                || offloadedThumbs >= MAX_BLOBS_PER_CYCLE) scheduleAutoOffload();
        StringBuilder summary = new StringBuilder();
        summary.append("Offloaded ").append(offloadedAudio).append(" audio");
        if (reclaimedAudio > 0) summary.append(" (").append(reclaimedAudio).append(" reclaimed)");
        summary.append(", ").append(pushedSpans).append(" spans, ").append(pushedEvents).append(" events, ").append(offloadedThumbs).append(" covers");
        if (!settingsNote.isEmpty()) summary.append(" · ").append(settingsNote);
        if (sheets>0) summary.append(" · ").append(sheets).append(" storyboard sheets");

        if (missingResp.optInt("sync_health") == 1) {
            JSONObject health = ListeningArchive.queryBlocking(ArchiveStore::syncHealth);
            postJson(baseUrl + "/v1/sync-health", token, appId, deviceName, appVersion, health);
        }
        String finalSummary = summary.toString();
        long syncedAt = System.currentTimeMillis();
        ListeningArchive.queryBlocking(db -> {
            db.recordSyncStatus(syncedAt, finalSummary);
            return Boolean.TRUE;
        });
        return finalSummary;
    }

    private record AudioKey(String video, String variant, int itag, boolean complete) {}

    private static JSONObject audioDescriptor(String vid, String variant, int itag, boolean complete, long bytes)
            throws Exception {
        return new JSONObject().put("kind", "audio").put("video_id", vid).put("track_key", variant)
                .put("itag", itag).put("is_complete", complete).put("capture_bytes", bytes);
    }

    private static boolean acknowledged(HttpURLConnection conn, String video, String variant, int itag, boolean complete) throws IOException {
        if (conn.getResponseCode() != 200) return false;
        try (InputStream in = conn.getInputStream()) {
            JSONObject result = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            return result.optBoolean("ok") && result.optInt("audio_protocol") == 2
                    && itag == result.getInt("itag") && complete == result.getBoolean("is_complete")
                    && video.equals(result.getString("video_id")) && variant.equals(result.getString("track_key"));
        } catch (org.json.JSONException ex) {
            throw new IOException("Invalid audio acknowledgment", ex);
        }
    }

    private static boolean uploadStagedAudio(
            AudioSegmentStore store, AudioSegmentStore.TrackSummary track,
            String baseUrl, String token, String appId, String deviceName, String appVersion
    ) throws IOException {
        boolean[] ok = new boolean[1];
        String accountId = ListeningArchive.currentAccountId();
        store.exportTrack(track, (container, writer) -> {
            HttpURLConnection conn = openBlobPut(
                    baseUrl + "/v1/blobs/audio/" + track.videoId(),
                    token, appId, deviceName, appVersion, container, track.itag(), "stream", accountId);
            conn.setRequestProperty("X-Archive-Track", track.trackKey());
            conn.setRequestProperty("X-Archive-Complete", track.complete() ? "1" : "0");
            try {
                conn.setFixedLengthStreamingMode(track.captureBytes());
                try (OutputStream out = conn.getOutputStream()) {
                    writer.writeTo(out);
                }
                ok[0] = acknowledged(conn, track.videoId(), track.trackKey(), track.itag(), track.complete());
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
                conn.setFixedLengthStreamingMode(ref.length());
                try (OutputStream out = conn.getOutputStream()) {
                    writer.writeTo(out);
                }
                ok[0] = acknowledged(conn, ref.videoId(), "", ref.itag(), true);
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
