package app.morphe.extension.youtube.patches;

import android.media.MediaMetadata;
import android.media.session.PlaybackState;

import androidx.annotation.Nullable;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.archive.ListeningArchive;

@SuppressWarnings("unused")
public final class ArchiveHook {
    public static void onTick(long position) {
        try {
            if (!ListeningArchive.recording()) return;
            ListeningArchive.surface(VideoInformation.isShortsPlayerInFront() ? "shorts" :
                    app.morphe.extension.youtube.shared.PlayerType.getCurrent().name());
            String video=VideoInformation.getVideoId();
            ListeningArchive.tick(video, position, VideoInformation.getVideoLength(),
                    VideoInformation.getVideoTitle(), VideoInformation.getChannelName());
            if (video!=null) ListeningArchive.playerDetails(video,VideoInformation.getChannelId(),
                    VideoInformation.getPlaylistId(),VideoInformation.isLiveStream());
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
