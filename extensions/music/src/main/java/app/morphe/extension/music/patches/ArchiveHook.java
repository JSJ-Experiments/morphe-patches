package app.morphe.extension.music.patches;

import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;

import androidx.annotation.Nullable;

import app.morphe.extension.music.shared.VideoInformation;
import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.archive.ListeningArchive;

@SuppressWarnings("unused")
public final class ArchiveHook {
    public static void onTick(long position) {
        try {
            MusicPlaybackSessionPatch.onTick(position);
            if (!ListeningArchive.recording()) return;
            ListeningArchive.surface("music");
            ListeningArchive.tick(VideoInformation.getVideoId(), position, VideoInformation.getVideoLength(),
                    null, null);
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

    public static void onPlaybackState(@Nullable MediaSession session, @Nullable PlaybackState state) {
        try {
            MusicPlaybackSessionPatch.onPlaybackState(session, state);
            ListeningArchive.onPlaybackState(state);
        } catch (RuntimeException ex) {
            Logger.printException(() -> "Archive playback state hook failed", ex);
        }
    }

    public static void onPlaybackState(@Nullable PlaybackState state) {
        onPlaybackState(null, state);
    }
}
