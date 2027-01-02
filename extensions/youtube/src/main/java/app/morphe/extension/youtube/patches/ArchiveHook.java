package app.morphe.extension.youtube.patches;

import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.archive.ListeningArchive;
import app.morphe.extension.youtube.patches.playback.quality.RememberVideoQualityPatch;

@SuppressWarnings("unused")
public final class ArchiveHook {
    private static volatile boolean qualityObserverRegistered;
    private static volatile String lastQualityKey = "";
    private static volatile String userPickVideo = "";
    private static volatile int userPickResolution = Integer.MIN_VALUE;
    private static volatile long userPickElapsedMs;

    private static void ensureQualityObserver() {
        if (qualityObserverRegistered) return;
        qualityObserverRegistered = true;
        VideoInformation.onQualityChange.addObserver(quality -> {
            try {
                if (quality == null || !ListeningArchive.recording()) return;
                String video = VideoInformation.getVideoId();
                if (video == null || video.length() != 11) return;
                int res = quality.patch_getResolution();
                String label = quality.patch_getQualityName();
                long pos = VideoInformation.getVideoTime();
                long now = SystemClock.elapsedRealtime();
                boolean recentUserPick = video.equals(userPickVideo) && now - userPickElapsedMs <= 4_000L;
                String mode;
                boolean isAuto;
                if (recentUserPick) {
                    if (userPickResolution == VideoInformation.AUTOMATIC_VIDEO_QUALITY_VALUE) {
                        mode = "auto_abr";
                        isAuto = true;
                    } else {
                        mode = "user_manual";
                        isAuto = false;
                    }
                } else if (RememberVideoQualityPatch.getDefaultQualityResolution()
                        != VideoInformation.AUTOMATIC_VIDEO_QUALITY_VALUE) {
                    mode = "morphe_default";
                    isAuto = false;
                } else {
                    mode = "auto_abr";
                    isAuto = true;
                }
                String key = video + "|" + res + "|" + (label == null ? "" : label) + "|" + mode;
                if (key.equals(lastQualityKey)) return;
                lastQualityKey = key;
                ListeningArchive.recordVideoQuality(video, res, label, mode, isAuto, pos);
            } catch (RuntimeException ex) {
                Logger.printDebug(() -> "Archive quality observer failed: " + ex.getMessage());
            }
        });
    }

    public static void onUserQualitySelected(int resolution) {
        try {
            if (!ListeningArchive.recording()) return;
            String video = VideoInformation.getVideoId();
            if (video == null || video.length() != 11) return;
            userPickVideo = video;
            userPickResolution = resolution;
            userPickElapsedMs = SystemClock.elapsedRealtime();
            boolean isAuto = resolution == VideoInformation.AUTOMATIC_VIDEO_QUALITY_VALUE;
            String label = isAuto ? "Auto" : (resolution + "p");
            String key = video + "|" + resolution + "|" + label + "|user_manual";
            lastQualityKey = key;
            ListeningArchive.recordVideoQuality(video, resolution, label, "user_manual", isAuto,
                    VideoInformation.getVideoTime());
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Archive user quality hook failed: " + ex.getMessage());
        }
    }

    public static void onTick(long position) {
        try {
            if (!ListeningArchive.recording()) return;
            ensureQualityObserver();
            ListeningArchive.surface(VideoInformation.isShortsPlayerInFront() ? "shorts" :
                    app.morphe.extension.youtube.shared.PlayerType.getCurrent().name());
            String video=VideoInformation.getVideoId();
            ListeningArchive.tick(video, position, VideoInformation.getVideoLength(),
                    VideoInformation.getVideoTitle(), VideoInformation.getChannelName());
            boolean isShort = VideoInformation.isShortsPlayerInFront()
                    || (VideoInformation.lastVideoIdIsShort() && video != null
                    && video.equals(VideoInformation.getPlayerResponseVideoId()));
            if (video!=null) ListeningArchive.playerDetails(video,VideoInformation.getChannelId(),
                    VideoInformation.getPlaylistId(),VideoInformation.isLiveStream(),isShort);
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Archive playback sample failed", ex);
        }
    }

    public static void onMetadata(MediaMetadata data) {
        try {
            if (ListeningArchive.recording()) ListeningArchive.metadata(data, VideoInformation.getVideoId());
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Archive metadata unavailable", ex);
        }
    }

    public static void onPlaybackState(@Nullable PlaybackState state) {
        try {
            ListeningArchive.onPlaybackState(state);
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Archive playback state hook failed", ex);
        }
    }
}
