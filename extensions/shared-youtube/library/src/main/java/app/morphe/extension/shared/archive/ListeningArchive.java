package app.morphe.extension.shared.archive;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.shared.patches.OfflineVideoExporter;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

import static app.morphe.extension.shared.StringRef.str;

public final class ListeningArchive {
    private static final String APP_PREFERENCES_NAME = "youtube";
    private static final String APP_PREFERENCES_ACCOUNT_NAME_KEY = "user_account";
    private static final String INCOGNITO_ACCOUNT_NAME = "INCOGNITO_ACCOUNT_NAME";
    private static final String ACCOUNT_SIGNED_OUT = "signed_out";
    private static final long SEEK_STATE_JUMP_MS = 2500L;

    private static final PlaybackHealth health = new PlaybackHealth();
    private static final PlaybackRanges ranges = new PlaybackRanges();
    private static final ThreadPoolExecutor io = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128));
    private static ArchiveStore store;
    private static Object epoch;
    private static volatile boolean active;
    private static String sampledVideo = "";
    private static volatile Object profileEpoch; // Null until primary-account changes are observable.

    public static Object profileEpoch() { return profileEpoch; }

    // SharedPreferences holds listeners weakly. A primary-account switch need not change pageId.
    private static final SharedPreferences.OnSharedPreferenceChangeListener accountListener = (prefs, key) -> {
        if (key == null || APP_PREFERENCES_ACCOUNT_NAME_KEY.equals(key)) {
            synchronized (ListeningArchive.class) {
                profileEpoch = new Object();
                epoch = null; // recording() flushes with the old owner before reading the new one.
            }
        }
    };
    private static String cachedAccountId = "";
    private static String current = "", title = "", artist = "";
    private static long duration;
    private static Metadata metadata;
    private static String lastPlaylist, lastChannel, lastSessionMeta;
    private static boolean lastLive, lastShort;
    private static final AtomicLong generation = new AtomicLong();
    private static final AtomicBoolean lifecycleRegistered = new AtomicBoolean();
    private static final AtomicInteger startedActivities = new AtomicInteger();
    private static volatile WeakReference<Activity> lastActivity = new WeakReference<>(null);

    @Nullable
    static Activity getLastActivity() {
        return lastActivity.get();
    }

    // Debounces SQLite audio_tracks upserts so streaming segments don't hit SQLite repeatedly.
    private static final Set<String> recordedAudioKeys = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 256;
                }
            }));

    // Tracks which videoIds were already checked against the offline cache this session.
    private static final Set<String> offlineProbedVideos = ConcurrentHashMap.newKeySet();

    private record Metadata(String id, String title, String artist, long received) {}

    interface Operation {
        void run(ArchiveStore db) throws Exception;
    }

    interface Query<T> {
        T run(ArchiveStore db) throws Exception;
    }

    static <T> T queryBlocking(Query<T> query) throws Exception {
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Exception> error = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        io.execute(() -> {
            try {
                if (store == null) store = new ArchiveStore(Utils.getContext());
                result.set(query.run(store));
            } catch (Exception ex) {
                error.set(ex);
            } finally {
                latch.countDown();
            }
        });
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw new java.io.IOException("Archive DB query timed out");
        }
        if (error.get() != null) {
            throw error.get();
        }
        return result.get();
    }

    static final java.util.concurrent.atomic.AtomicLong dropped = new java.util.concurrent.atomic.AtomicLong();

    static void execute(boolean interactive, Operation operation) {
        try {
            io.execute(() -> {
                try {
                    if (store == null) store = new ArchiveStore(Utils.getContext());
                    operation.run(store);
                } catch (Exception ex) {
                    if (!interactive) dropped.incrementAndGet();
                    Logger.printException(() -> "Listening archive operation failed", ex);
                    if (interactive) notifyUser(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException ex) {
            if (!interactive) dropped.incrementAndGet();
            if (interactive) notifyUser(false);
        }
    }

    static void notifyUser(boolean success) {
        Utils.runOnMainThread(() -> Utils.showToastShort(str(success ? "morphe_archive_done" : "morphe_archive_error")));
    }

    public static long currentGeneration() {
        return generation.get();
    }

    static synchronized void clear() {
        generation.incrementAndGet();
        reset();
        recordedAudioKeys.clear();
        offlineProbedVideos.clear();
        Artwork.clearSessionCache();
        StreamAudioCapture.clear();
        execute(true, db -> {
            db.clear();
            notifyUser(true);
        });
    }

    private static void reset() {
        health.reset();
        ranges.reset();
        metadata = null;
        lastPlaylist = lastChannel = lastSessionMeta = null;
        current = title = artist = sampledVideo = "";
        duration = 0;
    }

    // Only hooks directly installed by the optional archive patch may activate it.
    public static void onCreate(Activity activity) {
        try {
            active = true;
            if (!lifecycleRegistered.get()) ensureLifecycleRegistered(activity);
            PassiveLocation.maybeRequestPermissions(activity);
        } catch (RuntimeException | LinkageError ignored) {}
    }

    static boolean foreground() { return startedActivities.get() > 0; }

    public static void activate() {
        active = true;
        if (!lifecycleRegistered.get() && enabled()) ensureLifecycleRegistered();
    }

    public static boolean enabled() {
        return active && SharedYouTubeSettings.ARCHIVE_ENABLED.get() && !AuthUtils.isIncognito();
    }

    /**
     * Pure helper formatting a privacy-safe account identifier (never includes OAuth tokens or cookies).
     * Returns {@code null} in incognito mode so recording stays paused.
     */
    @Nullable
    static String formatAccountId(@Nullable String accountName, @Nullable String pageId) {
        if (INCOGNITO_ACCOUNT_NAME.equals(accountName)) {
            return null;
        }
        String name = accountName == null ? "" : accountName.trim();
        String page = pageId == null ? "" : pageId.trim();
        if (!name.isEmpty() && !page.isEmpty()) {
            return name + "#" + page;
        }
        if (!name.isEmpty()) {
            return name;
        }
        if (!page.isEmpty()) {
            return "page:" + page;
        }
        return ACCOUNT_SIGNED_OUT;
    }

    @Nullable
    static String profileId(@Nullable String value) {
        if (value==null || value.isEmpty() || value.matches("p1:[a-f0-9]{64}")) return value;
        try {
            return "p1:"+SettingsSync.sha256Hex("morphe-profile-v1:"+value);
        } catch (Exception failure) {
            throw new IllegalStateException("Unable to identify archive profile");
        }
    }

    @Nullable
    private static String resolveCurrentAccountId() {
        try {
            Context ctx = Utils.getContext();
            String accountName = ctx == null ? null : ctx
                    .getSharedPreferences(APP_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .getString(APP_PREFERENCES_ACCOUNT_NAME_KEY, null);
            return profileId(formatAccountId(accountName, AuthUtils.getPageId()));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static String historyAccount() {
        if (AuthUtils.isIncognito()) return "";
        String resolved = resolveCurrentAccountId();
        return resolved == null ? "" : resolved;
    }

    static synchronized String currentAccountId() {
        // Only recording() can replace the cached owner after flushing the old play.
        if (AuthUtils.getAccountEpoch() != epoch || cachedAccountId.isEmpty()) return historyAccount();
        return cachedAccountId;
    }

    static void ensureLifecycleRegistered() {
        ensureLifecycleRegistered(Utils.getContext());
    }

    private static void ensureLifecycleRegistered(Context ctx) {
        if (!lifecycleRegistered.compareAndSet(false, true)) {
            return;
        }
        try {
            if (ctx == null) {
                lifecycleRegistered.set(false);
                return;
            }
            Context appCtx = ctx.getApplicationContext();
            if (!(appCtx instanceof Application app)) {
                lifecycleRegistered.set(false);
                return;
            }
            app.getSharedPreferences(APP_PREFERENCES_NAME, Context.MODE_PRIVATE)
                    .registerOnSharedPreferenceChangeListener(accountListener);
            profileEpoch = new Object();
            app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                @Override
                public void onActivityCreated(@NonNull Activity a, @Nullable Bundle b) {}

                @Override
                public void onActivityStarted(@NonNull Activity a) {
                    lastActivity = new WeakReference<>(a);
                    if (startedActivities.getAndIncrement() == 0) {
                        PlaybackContext.foreground(true);
                        if (enabled()) execute(false,db -> TextArchive.schedule(db,historyAccount()));
                    }
                }

                @Override
                public void onActivityResumed(@NonNull Activity a) {
                    lastActivity = new WeakReference<>(a);
                    if (startedActivities.compareAndSet(0,1)) PlaybackContext.foreground(true);
                    PassiveLocation.maybeRequestPermissions(a);
                }

                @Override
                public void onActivityPaused(@NonNull Activity a) {}

                @Override
                public void onActivityStopped(@NonNull Activity a) {
                    if (startedActivities.decrementAndGet() <= 0) {
                        startedActivities.set(0);
                        PlaybackContext.foreground(false);
                        onAppBackground();
                    }
                }

                @Override
                public void onActivitySaveInstanceState(@NonNull Activity a, @NonNull Bundle out) {}

                @Override
                public void onActivityDestroyed(@NonNull Activity a) {}
            });
            PlaybackContext.register(app);
            app.registerComponentCallbacks(new ComponentCallbacks2() {
                @Override
                public void onTrimMemory(int level) {
                    if (level == TRIM_MEMORY_UI_HIDDEN || level >= TRIM_MEMORY_BACKGROUND) {
                        onAppBackground();
                    }
                }

                @Override
                public void onConfigurationChanged(@NonNull Configuration newConfig) {}

                @Override
                public void onLowMemory() {}
            });
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Archive lifecycle registration skipped: " + ex.getMessage());
        }
    }

    public static synchronized boolean recording() {
        activate();
        Object account = AuthUtils.getAccountEpoch();
        if (account != epoch) {
            // Flush previous account's active range before switching accounts.
            flushLocked(true, false);
            reset();
            epoch = account;
            String resolved = resolveCurrentAccountId();
            cachedAccountId = resolved == null ? "" : resolved;
        }
        if (!enabled() || cachedAccountId.isEmpty()) {
            // Double-check account once in case prefs loaded after startup.
            if (enabled() && cachedAccountId.isEmpty()) {
                String resolved = resolveCurrentAccountId();
                if (resolved != null) {
                    cachedAccountId = resolved;
                } else {
                    flushLocked(true, false);
                    reset();
                    return false;
                }
            } else {
                flushLocked(true, false);
                reset();
                return false;
            }
        }
        ensureLifecycleRegistered();
        ArchiveOffloadClient.bootstrapOnLaunch();
        return true;
    }

    private static String text(String value) {
        return value == null ? "" : value.substring(0, Math.min(value.length(), 512));
    }

    public static synchronized void metadata(MediaMetadata data, String id) {
        if (data == null || !recording()) return;
        String mediaId = data.getString(MediaMetadata.METADATA_KEY_MEDIA_ID);
        String resolvedId = BaseVideoInformation.isVideoId(mediaId) ? mediaId : id;
        // Event-driven flush: track changed in MediaSession metadata.
        if (BaseVideoInformation.isVideoId(resolvedId) && !current.isEmpty() && !resolvedId.equals(current)) {
            flushLocked(true, false);
            health.reset();
        }
        metadata = new Metadata(resolvedId,
                text(data.getString(MediaMetadata.METADATA_KEY_TITLE)),
                text(data.getString(MediaMetadata.METADATA_KEY_ARTIST)), SystemClock.elapsedRealtime());
        if (!BaseVideoInformation.isVideoId(resolvedId)) return;
        if (SharedYouTubeSettings.ARCHIVE_ART.get()) {
            android.graphics.Bitmap artBmp = data.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (artBmp == null) artBmp = data.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            Artwork.captureBitmap(generation.get(), resolvedId, artBmp);
        }
        String album=text(data.getString(MediaMetadata.METADATA_KEY_ALBUM));
        String albumArtist=text(data.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST));
        String composer=text(data.getString(MediaMetadata.METADATA_KEY_COMPOSER));
        String date=text(data.getString(MediaMetadata.METADATA_KEY_DATE));
        if (!album.isEmpty() || !albumArtist.isEmpty() || !composer.isEmpty() || !date.isEmpty()) {
            String key=resolvedId+"\0"+album+"\0"+albumArtist+"\0"+composer+"\0"+date;
            if (!key.equals(lastSessionMeta)) {
                lastSessionMeta=key;
                var guard=guard();
                execute(false,store->{
                    if (!guard.valid()) return;
                    var m=new org.json.JSONObject().put("source","media_session");
                    if (!album.isEmpty()) m.put("album",ArchiveText.clean(album,512));
                    if (!albumArtist.isEmpty()) m.put("album_artist",ArchiveText.clean(albumArtist,256));
                    if (!composer.isEmpty()) m.put("composer",ArchiveText.clean(composer,256));
                    if (!date.isEmpty()) m.put("date",ArchiveText.clean(date,64));
                    details(store,guard,resolvedId,m);
                });
            }
        }
    }

    private static void details(ArchiveStore store, Guard guard, String video, org.json.JSONObject m) throws Exception {
        var scope=new TextArchive.Scope(historyAccount(),guard.owner(),guard.profile(),guard.generation());
        if (scope.valid() && !scope.account().isEmpty())
            TextArchive.passive(store,scope,video,m.toString(),null,null);
    }

    /** Pass the front player's IDs only after actual progress, never a pending preload. */
    public static synchronized void playerDetails(String video,String channel,String playlist,boolean live) {
        playerDetails(video, channel, playlist, live, false);
    }

    public static synchronized void playerDetails(String video,String channel,String playlist,boolean live,boolean isShort) {
        if (!video.equals(current) || !ranges.heardCurrentPlay() || !enabled()) return;
        if (java.util.Objects.equals(lastPlaylist,playlist) && java.util.Objects.equals(lastChannel,channel)
                && live==lastLive && isShort==lastShort) return;
        lastPlaylist=playlist;
        lastChannel=channel;
        lastLive=live;
        lastShort=isShort;
        var guard=guard();
        execute(false,store->{
            if (!guard.valid()) return;
            var m=new org.json.JSONObject().put("source","front_player");
            if (channel!=null && channel.matches("[a-zA-Z0-9_-]{1,64}")) m.put("channelId",channel);
            if (playlist!=null && playlist.matches("[a-zA-Z0-9_-]{1,128}")) m.put("playlist_id",playlist);
            if (live) m.put("isLive",true);
            if (isShort) m.put("is_short",true);
            if (m.length()>1) details(store,guard,video,m);
        });
    }

    public static void playlist(String video,String playlist,int index) {
        if (!enabled() || !BaseVideoInformation.isVideoId(video) || playlist==null || playlist.isEmpty()) return;
        var guard=guard();
        execute(false,store->{
            if (!guard.valid() || !playlist.matches("[a-zA-Z0-9_-]{1,128}")) return;
            var m=new org.json.JSONObject().put("source","playlist_response").put("playlist_id",playlist);
            if (index>=0) m.put("playlist_index",index);
            details(store,guard,video,m);
        });
    }

    static synchronized void playbackSignal(String kind,String data) {
        if (!current.isEmpty() && ranges.heardCurrentPlay() && enabled() && epoch==AuthUtils.getAccountEpoch())
            recordEvent(kind,current,data);
    }

    public static void focusChanged(int change) {
        try {
            if (change>=-3 && change<=1 && change!=0)
                playbackSignal("audio_focus","{\"change\":"+change+"}");
        } catch (RuntimeException | LinkageError ignored) {}
    }

    /**
     * Event-driven flush on MediaSession playback state transitions:
     * pause, stop, session end, track skip, or seek.
     */
    public static synchronized void onPlaybackState(@Nullable PlaybackState state) {
        if (!recording()) return;
        if (state == null) {
            flushLocked(true, true);
            health.reset();
            ranges.endPlay();
            return;
        }
        int s = state.getState();
        if (health.isNewError(s)) {
            // Never serialize platform error messages; they may include request details.
            recordEvent("playback_error", current, "{}");
        }
        boolean jumped = state.getPosition() >= 0 && ranges.heardCurrentPlay()
                && Math.abs(state.getPosition() - ranges.lastPosition()) > SEEK_STATE_JUMP_MS;
        if (jumped) health.reset();
        long stalled = health.transition(s, SystemClock.elapsedRealtime(), ranges.heardCurrentPlay());
        if (stalled >= 0) recordEvent("rebuffer", current, "{\"duration_ms\":" + stalled + "}");
        switch (s) {
            case PlaybackState.STATE_PAUSED -> flushLocked(true, false);
            case PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR -> {
                flushLocked(true, true);
                ranges.endPlay();
                ArchiveOffloadClient.scheduleAutoOffload();
            }
            case PlaybackState.STATE_SKIPPING_TO_NEXT,
                 PlaybackState.STATE_SKIPPING_TO_PREVIOUS,
                 PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM -> {
                flushLocked(true, false);
                ranges.skipping(SystemClock.elapsedRealtime());
            }
            case PlaybackState.STATE_FAST_FORWARDING,
                 PlaybackState.STATE_REWINDING -> flushLocked(true, false);
            case PlaybackState.STATE_BUFFERING -> flushLocked(true, false);
            case PlaybackState.STATE_PLAYING -> {
                PlaybackRanges.Range previous = ranges.speed(state.getPlaybackSpeed());
                if (previous != null) persist(previous, cachedAccountId);
                if (jumped) {
                    flushLocked(true, false);
                }
            }
            default -> {}
        }
    }

    /**
     * Event-driven flush when the app moves into the background.
     * Keeps active span open if background audio continues playing, while durably checkpointing WAL.
     */
    public static synchronized void onAppBackground() {
        flushLocked(false, true);
        UnhandledEndpoints.flushIfDue(true);
        ArchiveOffloadClient.scheduleAutoOffload();
    }

    private static void flushLocked(boolean endSpan, boolean checkpointWal) {
        PlaybackRanges.Range range = ranges.flush(endSpan);
        if (range != null && enabled()) {
            persist(range, cachedAccountId);
        }
        if (checkpointWal && enabled()) {
            long version = generation.get();
            execute(false, db -> {
                if (version != generation.get()) return;
                db.checkpointWal();
                db.recordDailySampleIfNeeded(Utils.getContext(), StreamAudioCapture.getStore());
            });
        }
    }

    public static void surface(String value) {
        PlaybackContext.surface(value);
    }

    public static synchronized void tick(String video, long position, long length, String name, String channel) {
        if (!recording() || !BaseVideoInformation.isVideoId(video) || position < 0) {
            flushLocked(true, false);
            reset();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        PlaybackRanges.Range range = ranges.sample(video, position, now, System.currentTimeMillis(),
                length > 0 ? length : video.equals(current) ? duration : 0);
        if (ranges.heardCurrentPlay()) {
            PlaybackContext.tick(video, startedActivities.get() > 0, now, !video.equals(sampledVideo));
            sampledVideo = video;
        }
        if (range != null && !video.equals(range.video())) persist(range, cachedAccountId);
        if (!video.equals(current)) {
            if (!current.isEmpty()) health.reset();
            lastPlaylist = lastChannel = lastSessionMeta = null;
            lastLive = lastShort = false;
            current = video;
            duration = 0;
            title = artist = "";
        }
        if (length > 0 && length != duration) {
            duration = length;
            StreamAudioCapture.updateKnownDuration(video, length);
        }
        if (metadata != null && video.equals(metadata.id())) {
            if (title.isEmpty()) title = metadata.title();
            if (artist.isEmpty()) artist = metadata.artist();
            metadata = null;
        } else if (metadata != null && now - metadata.received() > 3000) {
            metadata = null;
        }
        if (name != null && !name.isEmpty()) title = text(name);
        if (channel != null && !channel.isEmpty()) artist = text(channel);
        if (range != null && video.equals(range.video())) persist(range, cachedAccountId);
    }

    /**
     * Read-only Smart Downloads -> Archive bridge: runs on the first persisted span (after any online
     * stream has already staged its init segment and short-circuited {@code hasTrack()} in RAM).
     */
    private static void probeOfflineCacheBridge(ArchiveStore db, String videoId, String accountId, long version) {
        if (version != generation.get() || !StreamAudioCapture.isEnabled()) return;
        if (offlineProbedVideos.size() >= 256) offlineProbedVideos.clear();
        if (!offlineProbedVideos.add(videoId)) return;
        OfflineVideoExporter.OfflineAudioInfo info = OfflineVideoExporter.getOfflineAudioInfo(videoId);
        if (info != null && version == generation.get()) {
            db.recordAudioTrack(videoId, info.itag(), info.container(),
                    ArchiveStore.SOURCE_OFFLINE_CACHE, accountId, info.length(), "");
        }
    }

    static void onAudioStaged(long version, String videoId, int itag, String container, String variant) {
        if (version != generation.get() || !enabled()) return;
        String key = videoId + ":" + itag + ":" + variant;
        if (!recordedAudioKeys.add(key)) {
            return;
        }
        String accountId = currentAccountId();
        execute(false, db -> {
            if (version == generation.get() && enabled()) {
                db.recordAudioTrack(videoId, itag, container, ArchiveStore.SOURCE_STREAM, accountId, 0L, variant);
            }
        });
    }

    /**
     * Records an opportunistic user or system event (e.g. Smart Downloads pin/protect/exclude).
     * No-op when recording is disabled or in Incognito mode.
     */
    public record Guard(Object owner, Object profile, long generation) {
        public boolean valid() {
            return profile != null && profile == profileEpoch && owner == AuthUtils.getAccountEpoch()
                    && generation == currentGeneration() && enabled();
        }
    }

    public static Guard guard() {
        return new Guard(AuthUtils.getAccountEpoch(), profileEpoch, generation.get());
    }

    /** Records a player Auto/ABR or manual video quality change with passive network context. */
    public static void recordVideoQuality(String videoId, int resolution, @Nullable String label,
                                          String mode, boolean isAuto, long positionMs) {
        if (!recording() || !AudioSegmentStore.isSafeVideoId(videoId)) return;
        Guard guard = guard();
        if (!guard.valid()) return;
        try {
            org.json.JSONObject json = new org.json.JSONObject()
                    .put("resolution", resolution)
                    .put("mode", mode)
                    .put("is_auto", isAuto);
            if (label != null && !label.isEmpty()) json.put("label", ArchiveText.clean(label, 64));
            if (positionMs >= 0L) json.put("position_ms", positionMs);
            StreamNetwork.Snapshot net = StreamNetwork.snapshot();
            if (net != null) {
                if (net.transport() != null && !net.transport().isEmpty()) json.put("transport", net.transport());
                json.put("vpn", net.vpn());
                if (SharedYouTubeSettings.ARCHIVE_NETWORK_NAMES.get() && net.ssid() != null && !net.ssid().isEmpty()) {
                    json.put("ssid", net.ssid());
                }
                if (SharedYouTubeSettings.ARCHIVE_LOCATION.get() && net.bssid() != null && !net.bssid().isEmpty()) {
                    json.put("bssid", net.bssid());
                }
            }
            recordEvent(guard, "video_quality_changed", videoId, json.toString());
        } catch (Exception ignored) {}
    }

    public static void recordEvent(String kind, @Nullable String videoId, @Nullable String payload) {
        if (!enabled()) return;
        recordEvent(guard(),kind,videoId,payload);
    }

    public static void recordEvent(Guard guard, String kind, @Nullable String videoId, @Nullable String payload) {
        if (kind == null || kind.isEmpty() || !guard.valid()) return;
        long ts = System.currentTimeMillis();
        long version = generation.get();
        String accountId = currentAccountId();
        String safeVideo = videoId == null ? "" : videoId;
        String safePayload = payload == null ? "" : payload;
        execute(false, db -> {
            if (version == generation.get() && guard.valid() && accountId.equals(historyAccount())) {
                db.recordEvent(ts, kind, safeVideo, safePayload, accountId);
            }
        });
    }

    private static void persist(PlaybackRanges.Range range, String accountId) {
        String t = title, a = artist;
        // Livestreams can transiently report a small DVR window (e.g. 12s) while playback is hours in.
        long d = (duration > 0 && range.to() > duration + 5000L) ? 0L : duration;
        long version = generation.get();
        execute(false, db -> {
            if (version != generation.get()) return;
            db.save(range, t, a, d, accountId);
            ArchiveOffloadClient.scheduleAutoOffload();
            probeOfflineCacheBridge(db, range.video(), accountId, version);
            db.recordDailySampleIfNeeded(Utils.getContext(), StreamAudioCapture.getStore());
            if (SharedYouTubeSettings.ARCHIVE_ART.get()) {
                byte[] passiveArt = Artwork.consumePassive(range.video());
                if (passiveArt != null && db.artworkIfMissing(range.video(), passiveArt)) {
                    Artwork.markSaved(range.video());
                }
                Artwork.schedule(db, version);
            }
            TextArchive.drain(db, accountId, range.video());
            TextArchive.schedule(db, accountId);
        });
    }

    static synchronized void receivedPassive(long version, String id, byte[] jpeg) {
        if (version == generation.get() && enabled() && SharedYouTubeSettings.ARCHIVE_ART.get()) {
            execute(false, db -> {
                if (version == generation.get() && enabled() && db.artworkIfMissing(id, jpeg)) {
                    Artwork.markSaved(id);
                }
            });
        }
    }

    static synchronized void received(long version, String id, byte[] jpeg) {
        if (version == generation.get() && enabled() && SharedYouTubeSettings.ARCHIVE_ART.get()) {
            execute(false, db -> {
                if (version == generation.get() && enabled()) {
                    db.artwork(id, jpeg);
                    Artwork.markSaved(id);
                }
            });
        }
    }
}
