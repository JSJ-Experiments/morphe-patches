package app.morphe.extension.music.patches;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.AtomicFile;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;

import app.morphe.extension.music.patches.jam.JamPlayback;
import app.morphe.extension.music.patches.jam.QueueCommand;
import app.morphe.extension.music.patches.jam.YouTubeMusicBridge;
import app.morphe.extension.music.settings.Settings;
import app.morphe.extension.music.shared.VideoInformation;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.archive.ArchiveSessionSync;
import app.morphe.extension.shared.archive.ListeningArchive;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.shared.utils.ActivityLifecycleAdapter;
import app.morphe.extension.shared.utils.ActivityUtils;
import app.morphe.extension.shared.utils.AtomicFiles;

import static app.morphe.extension.shared.StringRef.str;

/**
 * Continue Listening + exact Mix/queue order preservation for YouTube Music.
 * Saves active track, position, and exact main + autoplay Mix queue order locally and optionally syncs
 * across devices through the self-hosted archive server.
 */
@SuppressWarnings("unused")
public final class MusicPlaybackSessionPatch {
    private static final String APP_ID = "youtube_music";
    private static final String PREFS_NAME = "youtube";
    private static final String ACCOUNT_KEY = "user_account";
    private static final String INCOGNITO_ACCOUNT = "INCOGNITO_ACCOUNT_NAME";
    private static final int SNAPSHOT_VERSION = 1;
    private static final int MAX_QUEUE_ITEMS = 200;
    private static final int MAX_RESTORE_ENQUEUE = 50;
    private static final long SAVE_INTERVAL_MS = 5_000L;
    private static final long STARTUP_TIMEOUT_MS = 12_000L;
    private static final long REMOTE_PULL_TIMEOUT_MS = 2_500L;
    private static final long ROUTER_WAIT_MS = 2_500L;
    private static final long STARTUP_POLL_MS = 300L;
    private static final long RESUME_PULL_COOLDOWN_MS = 15_000L;

    public record QueueSnapshot(List<String> videoIds, int selectedIndex) {
        public QueueSnapshot {
            videoIds = List.copyOf(videoIds);
            if (videoIds.isEmpty() || videoIds.size() > MAX_QUEUE_ITEMS
                    || selectedIndex < 0 || selectedIndex >= videoIds.size()
                    || !videoIds.stream().allMatch(BaseVideoInformation::isVideoId)) {
                throw new IllegalArgumentException("Invalid music queue snapshot");
            }
        }

        public List<String> upcomingAfterSelected() {
            int from = selectedIndex + 1;
            if (from >= videoIds.size()) return List.of();
            int to = Math.min(videoIds.size(), from + MAX_RESTORE_ENQUEUE);
            return videoIds.subList(from, to);
        }
    }

    public record SessionSnapshot(String account, String videoId, long positionMs,
                                  @Nullable QueueSnapshot queue, long updatedMs,
                                  @Nullable String sourceDevice) {
        public SessionSnapshot {
            if (account.isEmpty() || !BaseVideoInformation.isVideoId(videoId) || positionMs < 0L
                    || (queue != null && !videoId.equals(queue.videoIds().get(queue.selectedIndex())))) {
                throw new IllegalArgumentException("Invalid music playback session");
            }
        }

        boolean sameState(@Nullable SessionSnapshot other) {
            return other != null
                    && account.equals(other.account)
                    && videoId.equals(other.videoId)
                    && positionMs == other.positionMs
                    && Objects.equals(queue, other.queue);
        }

        @Nullable
        JSONObject queueToJson() throws JSONException {
            if (queue == null) return null;
            return new JSONObject()
                    .put("videos", new JSONArray(queue.videoIds()))
                    .put("selected", queue.selectedIndex());
        }

        String toJson() throws JSONException {
            JSONObject obj = new JSONObject()
                    .put("version", SNAPSHOT_VERSION)
                    .put("account", account)
                    .put("video", videoId)
                    .put("position", positionMs)
                    .put("updatedMs", updatedMs);
            if (sourceDevice != null && !sourceDevice.isEmpty()) obj.put("sourceDevice", sourceDevice);
            JSONObject q = queueToJson();
            if (q != null) obj.put("queue", q);
            return obj.toString();
        }

        static SessionSnapshot fromJson(String json) throws JSONException {
            JSONObject obj = new JSONObject(json);
            if (obj.getInt("version") != SNAPSHOT_VERSION) {
                throw new JSONException("Unsupported music session version");
            }
            QueueSnapshot q = null;
            JSONObject qObj = obj.optJSONObject("queue");
            if (qObj != null) {
                JSONArray vids = qObj.getJSONArray("videos");
                if (vids.length() > MAX_QUEUE_ITEMS) throw new JSONException("Music queue too large");
                List<String> ids = new ArrayList<>(vids.length());
                for (int i = 0; i < vids.length(); i++) ids.add(vids.getString(i));
                q = new QueueSnapshot(ids, qObj.getInt("selected"));
            }
            String src = obj.optString("sourceDevice", "");
            return new SessionSnapshot(
                    obj.getString("account"),
                    obj.getString("video"),
                    obj.getLong("position"),
                    q,
                    Math.max(0L, obj.optLong("updatedMs", 0L)),
                    src.isEmpty() ? null : src);
        }
    }

    private static final Application.ActivityLifecycleCallbacks LIFECYCLE = new ActivityLifecycleAdapter() {
        @Override
        public void onActivityResumed(@NonNull Activity activity) {
            if (activity != owner.get()) return;
            if (checkingStartup && startupDeadline == 0L) {
                long now = SystemClock.elapsedRealtime();
                startupStarted = now;
                startupDeadline = now + STARTUP_TIMEOUT_MS;
                Utils.runOnMainThreadDelayed(() -> restoreIfReady(activity), STARTUP_POLL_MS);
            } else if (!checkingStartup && !restoring && syncEnabled()) {
                long now = SystemClock.elapsedRealtime();
                if (now - lastResumePullTime >= RESUME_PULL_COOLDOWN_MS) {
                    lastResumePullTime = now;
                    Utils.runOnMainThreadDelayed(() -> checkCrossDeviceOnResume(activity), 600L);
                }
            }
        }

        @Override
        public void onActivityPaused(@NonNull Activity activity) {
            if (activity == owner.get()) save(true);
        }

        @Override
        public void onActivityStopped(@NonNull Activity activity) {
            if (activity == owner.get()) save(true);
        }

        @Override
        public void onActivityDestroyed(@NonNull Activity activity) {
            if (activity == owner.get()) {
                cancelStartup();
                owner.clear();
            }
        }
    };

    private static WeakReference<Activity> owner = new WeakReference<>(null);
    private static volatile WeakReference<MediaSession> mediaSession = new WeakReference<>(null);
    @Nullable private static AtomicFile storage;
    @Nullable private static volatile SessionSnapshot saved;
    @Nullable private static volatile QueueSnapshot latestQueue;
    private static volatile long lastQueueCaptureElapsed;
    private static volatile int lastPlaybackState = PlaybackState.STATE_NONE;
    @Nullable private static volatile String restoredVideoId;
    private static volatile boolean restoredAwaitingPlay;
    private static volatile long restorePauseUntilElapsed;
    private static volatile boolean queueEnqueueInFlight;
    @Nullable private static volatile String queueEnqueuedVideoId;
    @Nullable private static volatile SessionSnapshot activeRestoredSession;
    private static boolean initialized;

    /** True while the active track belongs to a queue restored by Continue Listening (so analytics won't treat it as a fresh YT Mix). */
    public static boolean isRestoredSessionQueue(@Nullable String videoId) {
        SessionSnapshot s = activeRestoredSession;
        if (s == null || videoId == null || videoId.isEmpty()) return false;
        if (videoId.equals(s.videoId())) return true;
        return s.queue() != null && s.queue().videoIds().contains(videoId);
    }

    @Nullable
    public static String restoredSessionSourceDevice(@Nullable String videoId) {
        if (!isRestoredSessionQueue(videoId)) return null;
        SessionSnapshot s = activeRestoredSession;
        return s == null ? null : s.sourceDevice();
    }
    private static boolean checkingStartup;
    private static boolean restoring;
    private static boolean remotePullStarted;
    private static boolean remotePullDone = true;
    private static long remotePullDeadline;
    private static long startupStarted;
    private static long startupDeadline;
    private static long lastSaveElapsed;
    private static long lastResumePullTime;

    private MusicPlaybackSessionPatch() {}

    private static boolean enabled() {
        try {
            return Settings.MUSIC_RESTORE_SESSION.get() && !AuthUtils.isIncognito();
        } catch (RuntimeException | LinkageError ignored) {
            return false;
        }
    }

    private static boolean syncEnabled() {
        return enabled() && Settings.MUSIC_RESTORE_SESSION_SYNC.get() && ArchiveSessionSync.isConfigured();
    }

    public static void onCreate(Activity activity) {
        try {
            if (!enabled() || activity == owner.get()) return;
            boolean first = !initialized;
            if (first) {
                storage = new AtomicFile(new File(activity.getNoBackupFilesDir(), "morphe_music_playback_session.json"));
                saved = read();
                activity.getApplication().registerActivityLifecycleCallbacks(LIFECYCLE);
                initialized = true;
            }
            cancelStartup();
            owner = new WeakReference<>(activity);
            startupDeadline = 0L;
            Intent intent = activity.getIntent();
            if (intent != null && Intent.ACTION_MAIN.equals(intent.getAction()) && intent.getData() == null) {
                boolean remoteSync = syncEnabled();
                checkingStartup = saved != null || remoteSync;
                remotePullStarted = false;
                remotePullDone = !remoteSync;
                remotePullDeadline = 0L;
            }
        } catch (Exception ex) {
            Logger.printException(() -> "Music playback session initialization failed", ex);
        }
    }

    public static void onTick(long position) {
        if (!enabled()) return;
        Utils.runOnMainThreadNowOrLater(() -> save(false));
    }

    public static void onPlaybackState(@Nullable PlaybackState state) {
        onPlaybackState(null, state);
    }

    public static void onPlaybackState(@Nullable MediaSession session, @Nullable PlaybackState state) {
        if (session != null) {
            mediaSession = new WeakReference<>(session);
        }
        if (!enabled() || state == null) return;
        int s = state.getState();
        lastPlaybackState = s;
        long now = SystemClock.elapsedRealtime();
        String expected = restoredVideoId;
        if (restorePauseUntilElapsed > now && expected != null && expected.equals(VideoInformation.getVideoId())) {
            if (s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING) {
                pauseActiveSession(session != null ? session : mediaSession.get());
                return;
            }
            if (s == PlaybackState.STATE_PAUSED && !restoring) {
                restorePauseUntilElapsed = 0L;
            }
        } else if (s == PlaybackState.STATE_PLAYING) {
            restoredAwaitingPlay = false;
        }
        if (s == PlaybackState.STATE_PAUSED || s == PlaybackState.STATE_STOPPED
                || s == PlaybackState.STATE_SKIPPING_TO_NEXT || s == PlaybackState.STATE_SKIPPING_TO_PREVIOUS) {
            Utils.runOnMainThreadNowOrLater(() -> save(true));
        }
    }

    private static void pauseActiveSession(@Nullable MediaSession session) {
        if (session == null) return;
        Utils.runOnMainThreadNowOrLater(() -> {
            try {
                session.getController().getTransportControls().pause();
            } catch (Throwable ignored) {}
        });
    }

    @Nullable
    private static String currentAccount() {
        try {
            if (AuthUtils.isIncognito()) return null;
            Context ctx = Utils.getContext();
            String name = ctx == null ? null : ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(ACCOUNT_KEY, null);
            if (INCOGNITO_ACCOUNT.equals(name)) return null;
            String page = AuthUtils.getPageId();
            String cleanName = name == null ? "" : name.trim();
            String cleanPage = page == null ? "" : page.trim();
            if (!cleanName.isEmpty() && !cleanPage.isEmpty()) return cleanName + "#" + cleanPage;
            if (!cleanName.isEmpty()) return cleanName;
            if (!cleanPage.isEmpty()) return "page:" + cleanPage;
            return "signed_out";
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Nullable
    private static SessionSnapshot read() {
        if (storage == null) return null;
        try {
            return SessionSnapshot.fromJson(AtomicFiles.readText(storage));
        } catch (FileNotFoundException ex) {
            return null;
        } catch (IOException | JSONException | IllegalArgumentException ex) {
            Logger.printDebug(() -> "Could not read music playback session: " + ex.getMessage());
            storage.delete();
            return null;
        }
    }

    private static void update(@Nullable SessionSnapshot snapshot) {
        if (storage == null) return;
        if (snapshot == null) {
            if (saved == null) return;
            storage.delete();
            saved = null;
            return;
        }
        if (snapshot.sameState(saved) && Objects.equals(snapshot.sourceDevice(), saved.sourceDevice())) return;
        try {
            AtomicFiles.writeText(storage, snapshot.toJson());
            saved = snapshot;
        } catch (IOException | JSONException ex) {
            Logger.printDebug(() -> "Could not save music playback session: " + ex.getMessage());
        }
    }

    private static void refreshQueueAsync(String expectedVideoId) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastQueueCaptureElapsed < 2_500L) return;
        lastQueueCaptureElapsed = now;
        try {
            YouTubeMusicBridge.QueueAccess access = YouTubeMusicBridge.currentQueueAccess();
            if (access == null) return;
            Executor exec = access.patch_jamExecutor();
            if (exec == null) return;
            exec.execute(() -> {
                try {
                    QueueSnapshot captured = captureQueueFromAccess(access, expectedVideoId);
                    if (captured != null) {
                        latestQueue = captured;
                        Utils.runOnMainThread(() -> {
                            SessionSnapshot cur = saved;
                            if (cur != null && expectedVideoId.equals(cur.videoId())
                                    && !captured.equals(cur.queue()) && enabled()) {
                                SessionSnapshot enriched = new SessionSnapshot(
                                        cur.account(), cur.videoId(), cur.positionMs(),
                                        captured, System.currentTimeMillis(), null);
                                update(enriched);
                            }
                        });
                    }
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
    }

    @Nullable
    static QueueSnapshot captureQueueFromAccess(YouTubeMusicBridge.QueueAccess access, String currentVideoId) {
        try {
            Object[] main = access.patch_jamItems();
            Object[] auto = access.patch_jamAutoplayItems();
            int currentIdx = access.patch_jamCurrent();
            List<String> ids = new ArrayList<>();
            int selected = -1;
            if (main != null) {
                for (int i = 0; i < main.length && ids.size() < MAX_QUEUE_ITEMS; i++) {
                    String vid = access.patch_jamVideoId(main[i]);
                    if (!BaseVideoInformation.isVideoId(vid)) continue;
                    if (i == currentIdx && currentVideoId.equals(vid)) selected = ids.size();
                    ids.add(vid);
                }
            }
            if (auto != null) {
                for (int i = 0; i < auto.length && ids.size() < MAX_QUEUE_ITEMS; i++) {
                    String vid = access.patch_jamVideoId(auto[i]);
                    if (!BaseVideoInformation.isVideoId(vid)) continue;
                    ids.add(vid);
                }
            }
            if (selected < 0) {
                for (int i = 0; i < ids.size(); i++) {
                    if (currentVideoId.equals(ids.get(i))) {
                        selected = i;
                        break;
                    }
                }
            }
            return selected >= 0 ? new QueueSnapshot(ids, selected) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void save(boolean flush) {
        try {
            if (!enabled() || owner.get() == null || checkingStartup || restoring) return;
            String videoId = VideoInformation.getVideoId();
            long position = VideoInformation.getVideoTime();
            if (!BaseVideoInformation.isVideoId(videoId) || position < 0L) return;
            long now = SystemClock.elapsedRealtime();
            boolean videoChanged = saved == null || !videoId.equals(saved.videoId());
            if (videoChanged) {
                restoredAwaitingPlay = false;
                if (!isRestoredSessionQueue(videoId)) {
                    activeRestoredSession = null;
                }
            }
            // Don't bump updatedMs or overwrite the server while a restored session is still paused and untouched.
            if (restoredAwaitingPlay && videoId.equals(restoredVideoId)
                    && lastPlaybackState != PlaybackState.STATE_PLAYING) {
                return;
            }
            if (!flush && !videoChanged && now - lastSaveElapsed < SAVE_INTERVAL_MS) return;
            String account = currentAccount();
            if (account == null) return;
            lastSaveElapsed = now;
            refreshQueueAsync(videoId);
            QueueSnapshot q = latestQueue;
            if (q == null || !videoId.equals(q.videoIds().get(q.selectedIndex()))) {
                q = saved != null && account.equals(saved.account()) && videoId.equals(saved.videoId())
                        ? saved.queue() : null;
            }
            SessionSnapshot next = new SessionSnapshot(account, videoId, position, q, System.currentTimeMillis(), null);
            update(next);
            if (syncEnabled()) {
                ArchiveSessionSync.pushAsync(
                        APP_ID,
                        account,
                        videoId,
                        position,
                        "VIDEO",
                        "",
                        next.queueToJson(),
                        null,
                        false,
                        next.updatedMs(),
                        !flush && !videoChanged,
                        Settings.MUSIC_RESTORE_SESSION_LIVE.get());
            }
        } catch (Exception ex) {
            Logger.printDebug(() -> "Music playback session save failed: " + ex.getMessage());
        }
    }

    @Nullable
    private static SessionSnapshot fromRemote(String account, ArchiveSessionSync.RemoteSession remote) {
        try {
            QueueSnapshot q = null;
            if (remote.queue() != null) {
                q = new QueueSnapshot(remote.queue().videoIds(), remote.queue().selectedIndex());
            }
            String localId = ArchiveSessionSync.localDeviceId();
            String src = (!remote.deviceId().isEmpty() && remote.deviceId().equals(localId))
                    || remote.deviceName().isEmpty() ? null : remote.deviceName();
            return new SessionSnapshot(account, remote.videoId(), remote.positionMs(), q, remote.updatedMs(), src);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void startRemotePull(Activity activity, String account) {
        remotePullStarted = true;
        remotePullDeadline = SystemClock.elapsedRealtime() + REMOTE_PULL_TIMEOUT_MS;
        ArchiveSessionSync.pullAsync(APP_ID, account, remote -> {
            if (activity != owner.get()) return;
            remotePullDone = true;
            if (remote != null) {
                long localTs = saved != null && account.equals(saved.account()) ? saved.updatedMs() : 0L;
                if (remote.updatedMs() > localTs) {
                    if (remote.dismissed()) {
                        update(null);
                    } else {
                        SessionSnapshot merged = fromRemote(account, remote);
                        if (merged != null) update(merged);
                    }
                }
            }
            if (checkingStartup) restoreIfReady(activity);
        });
    }

    static boolean canReplaceOnResume(int playbackState) {
        return playbackState != PlaybackState.STATE_PLAYING;
    }

    static boolean shouldApplyRemoteOverNative(String activeVideoId, SessionSnapshot snapshot, int playbackState) {
        if (playbackState == PlaybackState.STATE_PLAYING) return false;
        if (activeVideoId.isEmpty()) return true;
        return !activeVideoId.equals(snapshot.videoId())
                && snapshot.sourceDevice() != null && !snapshot.sourceDevice().isEmpty();
    }

    private static void checkCrossDeviceOnResume(Activity activity) {
        if (!syncEnabled() || activity != owner.get() || !ActivityUtils.isActive(activity)
                || !activity.hasWindowFocus() || checkingStartup || restoring
                || !canReplaceOnResume(lastPlaybackState)) return;
        String account = currentAccount();
        if (account == null) return;
        ArchiveSessionSync.pullAsync(APP_ID, account, remote -> {
            if (remote == null || remote.dismissed() || !syncEnabled() || activity != owner.get()
                    || !ActivityUtils.isActive(activity) || !activity.hasWindowFocus()
                    || checkingStartup || restoring || !canReplaceOnResume(lastPlaybackState)) return;
            String localId = ArchiveSessionSync.localDeviceId();
            if (!localId.isEmpty() && localId.equals(remote.deviceId())) return;
            long localTs = saved != null && account.equals(saved.account()) ? saved.updatedMs() : 0L;
            if (remote.updatedMs() <= localTs) return;
            SessionSnapshot merged = fromRemote(account, remote);
            if (merged == null) return;
            update(merged);
            applyRestore(activity, merged);
        });
    }

    private static void restoreIfReady(Activity activity) {
        try {
            if (!checkingStartup || activity != owner.get()) return;
            if (!enabled() || !ActivityUtils.isActive(activity)) {
                cancelStartup();
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (now >= startupDeadline) {
                cancelStartup();
                return;
            }
            if (lastPlaybackState == PlaybackState.STATE_PLAYING) {
                cancelStartup();
                return;
            }
            String account = currentAccount();
            if (account != null && !remotePullDone) {
                if (!remotePullStarted) startRemotePull(activity, account);
                if (!remotePullDone && now < remotePullDeadline) {
                    Utils.runOnMainThreadDelayed(() -> restoreIfReady(activity), STARTUP_POLL_MS);
                    return;
                }
                remotePullDone = true;
            }
            SessionSnapshot snapshot = saved;
            if (snapshot == null) {
                if (remotePullDone) cancelStartup();
                else Utils.runOnMainThreadDelayed(() -> restoreIfReady(activity), STARTUP_POLL_MS);
                return;
            }
            if (account == null || !activity.hasWindowFocus()) {
                Utils.runOnMainThreadDelayed(() -> restoreIfReady(activity), STARTUP_POLL_MS);
                return;
            }
            if (!account.equals(snapshot.account())) {
                cancelStartup();
                return;
            }
            String activeVid = VideoInformation.getVideoId();
            if (!activeVid.isEmpty() && activeVid.equals(snapshot.videoId())) {
                // YTM natively resumed the same track (paused). Still restore its saved Mix queue if missing.
                if (Settings.MUSIC_RESTORE_SESSION_PRESERVE_QUEUE.get()
                        && snapshot.queue() != null && !snapshot.queue().upcomingAfterSelected().isEmpty()) {
                    checkingStartup = false;
                    restoring = true;
                    restoredVideoId = snapshot.videoId();
                    restoredAwaitingPlay = true;
                    activeRestoredSession = snapshot;
                    recordSessionRestoredEvent(snapshot, true);
                    long deadline = SystemClock.elapsedRealtime() + 8_000L;
                    Utils.runOnMainThreadDelayed(() -> finishRestoreSeekAndQueue(snapshot, deadline, true, false, true), 500L);
                    return;
                }
                cancelStartup();
                return;
            }
            if (!shouldApplyRemoteOverNative(activeVid, snapshot, lastPlaybackState)) {
                cancelStartup();
                return;
            }
            JamPlayback.Router router = JamPlayback.currentRouter();
            if (router == null && now - startupStarted < ROUTER_WAIT_MS) {
                Utils.runOnMainThreadDelayed(() -> restoreIfReady(activity), STARTUP_POLL_MS);
                return;
            }
            checkingStartup = false;
            applyRestore(activity, snapshot);
        } catch (Exception ex) {
            cancelStartup();
            Logger.printDebug(() -> "Music playback session restore skipped: " + ex.getMessage());
        }
    }

    private static void applyRestore(Activity activity, SessionSnapshot snapshot) {
        restoring = true;
        restoredVideoId = snapshot.videoId();
        restoredAwaitingPlay = true;
        activeRestoredSession = snapshot;
        queueEnqueueInFlight = false;
        queueEnqueuedVideoId = null;
        restorePauseUntilElapsed = SystemClock.elapsedRealtime() + 8_000L;
        boolean launched = false;
        try {
            JamPlayback.Router router = JamPlayback.currentRouter();
            if (router != null) {
                router.patch_jamWatch(QueueCommand.watch(snapshot.videoId()));
                launched = true;
            }
        } catch (Throwable ignored) {}
        if (!launched) {
            try {
                Intent view = new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://music.youtube.com/watch?v=" + snapshot.videoId()))
                        .setPackage(activity.getPackageName());
                activity.startActivity(view);
                launched = true;
            } catch (Throwable ignored) {}
        }
        if (!launched) {
            restoring = false;
            restorePauseUntilElapsed = 0L;
            return;
        }
        String label = snapshot.sourceDevice() != null && !snapshot.sourceDevice().isEmpty()
                ? str("morphe_music_restore_session_from", snapshot.sourceDevice())
                : str("morphe_music_restore_session_done");
        Utils.showToastShort(label);
        boolean hasQueue = Settings.MUSIC_RESTORE_SESSION_PRESERVE_QUEUE.get()
                && snapshot.queue() != null && !snapshot.queue().upcomingAfterSelected().isEmpty();
        recordSessionRestoredEvent(snapshot, hasQueue);
        long deadline = SystemClock.elapsedRealtime() + 10_000L;
        Utils.runOnMainThreadDelayed(() -> finishRestoreSeekAndQueue(snapshot, deadline, false, false, false), 350L);
    }

    private static void recordSessionRestoredEvent(SessionSnapshot snapshot, boolean restoredQueue) {
        try {
            if (!ListeningArchive.enabled()) return;
            var guard = ListeningArchive.guard();
            if (!guard.valid()) return;
            var json = new JSONObject()
                    .put("restored_session", true)
                    .put("position_ms", snapshot.positionMs())
                    .put("restored_queue", restoredQueue);
            if (snapshot.queue() != null) json.put("queue_size", snapshot.queue().videoIds().size());
            if (snapshot.sourceDevice() != null && !snapshot.sourceDevice().isEmpty()) {
                json.put("source_device", snapshot.sourceDevice());
                json.put("cross_device", true);
            }
            ListeningArchive.recordEvent(guard, "session_restored", snapshot.videoId(), json.toString());
        } catch (Throwable ignored) {}
    }

    private static void finishRestoreSeekAndQueue(SessionSnapshot snapshot, long deadline,
                                                  boolean sought, boolean queued, boolean paused) {
        try {
            if (SystemClock.elapsedRealtime() >= deadline) {
                restoring = false;
                restorePauseUntilElapsed = 0L;
                return;
            }
            boolean match = snapshot.videoId().equals(VideoInformation.getVideoId());
            boolean doneSeek = sought || snapshot.positionMs() < 2_000L;
            if (!doneSeek && match && VideoInformation.getVideoLength() > 0L && VideoInformation.getVideoTime() >= 0L) {
                doneSeek = VideoInformation.seekTo(snapshot.positionMs());
            }
            boolean donePause = paused;
            if (!donePause && match) {
                int st = lastPlaybackState;
                if (st == PlaybackState.STATE_PAUSED) {
                    if (doneSeek) donePause = true;
                } else if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                    pauseActiveSession(mediaSession.get());
                }
            }
            boolean wantQueue = Settings.MUSIC_RESTORE_SESSION_PRESERVE_QUEUE.get()
                    && snapshot.queue() != null && !snapshot.queue().upcomingAfterSelected().isEmpty();
            boolean doneQueue = queued || !wantQueue || snapshot.videoId().equals(queueEnqueuedVideoId);
            if (!doneQueue && match && !queueEnqueueInFlight) {
                YouTubeMusicBridge.QueueAccess access = YouTubeMusicBridge.currentQueueAccess();
                if (access != null) {
                    Executor exec = access.patch_jamExecutor();
                    if (exec != null) {
                        List<String> upcoming = snapshot.queue().upcomingAfterSelected();
                        queueEnqueueInFlight = true;
                        exec.execute(() -> {
                            try {
                                Object[] existingMain = access.patch_jamItems();
                                int curIdx = access.patch_jamCurrent();
                                if (existingMain == null || curIdx < 0 || curIdx >= existingMain.length
                                        || !snapshot.videoId().equals(access.patch_jamVideoId(existingMain[curIdx]))) {
                                    queueEnqueueInFlight = false;
                                    return;
                                }
                                // Skip if Lane 0 already has upcoming tracks matching the saved head (avoid duplicates).
                                if (curIdx + 1 < existingMain.length) {
                                    String nextExisting = access.patch_jamVideoId(existingMain[curIdx + 1]);
                                    if (upcoming.get(0).equals(nextExisting)) {
                                        queueEnqueuedVideoId = snapshot.videoId();
                                        queueEnqueueInFlight = false;
                                        return;
                                    }
                                }
                                queueEnqueuedVideoId = snapshot.videoId();
                                Utils.runOnMainThread(() -> enqueueSequentially(snapshot, access, exec, upcoming, 0, 0L));
                            } catch (Throwable ignored) {
                                queueEnqueueInFlight = false;
                            }
                        });
                    }
                }
            }
            if (doneSeek && doneQueue && donePause) {
                restoring = false;
                // Keep a brief guard against post-seek auto-resume, then let manual Play taps work immediately.
                restorePauseUntilElapsed = Math.min(restorePauseUntilElapsed, SystemClock.elapsedRealtime() + 500L);
                return;
            }
            boolean fSeek = doneSeek, fQueue = doneQueue, fPause = donePause;
            Utils.runOnMainThreadDelayed(() -> finishRestoreSeekAndQueue(snapshot, deadline, fSeek, fQueue, fPause), 350L);
        } catch (Throwable ignored) {
            restoring = false;
            restorePauseUntilElapsed = 0L;
        }
    }

    /**
     * Enqueue restored Mix tracks one at a time, waiting for each track to land in Lane 0 before sending
     * the next request so network jitter cannot scramble the saved Mix order.
     */
    private static void enqueueSequentially(SessionSnapshot snapshot, YouTubeMusicBridge.QueueAccess access,
                                            Executor exec, List<String> upcoming, int index, long waitDeadline) {
        if (index >= upcoming.size() || !enabled()
                || (!snapshot.videoId().equals(VideoInformation.getVideoId())
                && !isRestoredSessionQueue(VideoInformation.getVideoId()))) {
            queueEnqueueInFlight = false;
            return;
        }
        String targetId = upcoming.get(index);
        long now = SystemClock.elapsedRealtime();
        exec.execute(() -> {
            try {
                Object[] items = access.patch_jamItems();
                int curIdx = access.patch_jamCurrent();
                boolean alreadyInLane = false;
                if (items != null && curIdx >= 0) {
                    for (int i = curIdx + 1; i < items.length; i++) {
                        if (targetId.equals(access.patch_jamVideoId(items[i]))) {
                            alreadyInLane = true;
                            break;
                        }
                    }
                }
                if (waitDeadline == 0L) {
                    if (alreadyInLane) {
                        Utils.runOnMainThread(() -> enqueueSequentially(snapshot, access, exec, upcoming, index + 1, 0L));
                        return;
                    }
                    access.patch_jamEnqueue(QueueCommand.encode(targetId, false));
                    long nextDeadline = SystemClock.elapsedRealtime() + 2_500L;
                    Utils.runOnMainThreadDelayed(
                            () -> enqueueSequentially(snapshot, access, exec, upcoming, index, nextDeadline), 200L);
                    return;
                }
                if (alreadyInLane || now >= waitDeadline) {
                    Utils.runOnMainThread(() -> enqueueSequentially(snapshot, access, exec, upcoming, index + 1, 0L));
                    return;
                }
                Utils.runOnMainThreadDelayed(
                        () -> enqueueSequentially(snapshot, access, exec, upcoming, index, waitDeadline), 200L);
            } catch (Throwable ignored) {
                queueEnqueueInFlight = false;
            }
        });
    }

    private static void cancelStartup() {
        checkingStartup = false;
        remotePullStarted = false;
        remotePullDone = true;
        remotePullDeadline = 0L;
    }
}
