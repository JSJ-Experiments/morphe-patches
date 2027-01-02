package app.morphe.extension.music.patches;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.media.session.PlaybackState;

import org.json.JSONException;
import org.junit.Test;

import java.util.List;

public class MusicPlaybackSessionPatchTest {
    private static final String FIRST = "abcdefghijk";
    private static final String SECOND = "lmnopqrstuv";
    private static final String THIRD = "wxyz1234567";

    @Test
    public void roundTripPreservesExactMixOrderAndUpcomingTracks() throws JSONException {
        var queue = new MusicPlaybackSessionPatch.QueueSnapshot(List.of(FIRST, SECOND, THIRD), 1);
        var snapshot = new MusicPlaybackSessionPatch.SessionSnapshot(
                "user#page", SECOND, 64_200L, queue, 1_798_800_000_000L, "Pixel");

        var restored = MusicPlaybackSessionPatch.SessionSnapshot.fromJson(snapshot.toJson());
        assertEquals(snapshot, restored);
        assertEquals(List.of(THIRD), restored.queue().upcomingAfterSelected());
    }

    @Test
    public void rejectsMismatchedSelectedVideoOrUnsupportedVersion() {
        var queue = new MusicPlaybackSessionPatch.QueueSnapshot(List.of(FIRST, SECOND), 0);
        assertThrows(IllegalArgumentException.class, () -> new MusicPlaybackSessionPatch.SessionSnapshot(
                "user", SECOND, 1000L, queue, 1L, null));
        assertThrows(JSONException.class, () -> MusicPlaybackSessionPatch.SessionSnapshot.fromJson("{\"version\":9}"));
    }

    @Test
    public void crossDeviceSessionReplacesPausedNativeTrackButNeverActivePlayback() {
        var queue = new MusicPlaybackSessionPatch.QueueSnapshot(List.of(FIRST, SECOND, THIRD), 0);
        var remote = new MusicPlaybackSessionPatch.SessionSnapshot(
                "user#page", FIRST, 25_000L, queue, 2_000L, "OtherPhone");
        var local = new MusicPlaybackSessionPatch.SessionSnapshot(
                "user#page", FIRST, 25_000L, queue, 2_000L, null);

        assertTrue(MusicPlaybackSessionPatch.canReplaceOnResume(PlaybackState.STATE_PAUSED));
        assertTrue(MusicPlaybackSessionPatch.canReplaceOnResume(PlaybackState.STATE_NONE));
        assertFalse(MusicPlaybackSessionPatch.canReplaceOnResume(PlaybackState.STATE_PLAYING));

        assertTrue(MusicPlaybackSessionPatch.shouldApplyRemoteOverNative(SECOND, remote, PlaybackState.STATE_PAUSED));
        assertFalse(MusicPlaybackSessionPatch.shouldApplyRemoteOverNative(SECOND, remote, PlaybackState.STATE_PLAYING));
        assertFalse(MusicPlaybackSessionPatch.shouldApplyRemoteOverNative(SECOND, local, PlaybackState.STATE_PAUSED));
        assertTrue(MusicPlaybackSessionPatch.shouldApplyRemoteOverNative("", local, PlaybackState.STATE_NONE));
    }
}
