package app.morphe.extension.shared.archive;

import android.media.session.PlaybackState;

/** Only completed PLAYING → BUFFERING → PLAYING intervals on the same item count. */
final class PlaybackHealth {
    private int previous = PlaybackState.STATE_NONE;
    private long bufferingSince = -1;

    void reset() {
        previous = PlaybackState.STATE_NONE;
        bufferingSince = -1;
    }

    boolean isNewError(int state) {
        return state == PlaybackState.STATE_ERROR && previous != state;
    }

    long transition(int state, long now, boolean heard) {
        if (state == previous) return -1;
        long duration = -1;
        if (state == PlaybackState.STATE_BUFFERING && previous == PlaybackState.STATE_PLAYING && heard) {
            bufferingSince = now;
        } else {
            if (state == PlaybackState.STATE_PLAYING && bufferingSince >= 0) {
                duration = now - bufferingSince;
            }
            bufferingSince = -1;
        }
        previous = state;
        return duration;
    }
}
