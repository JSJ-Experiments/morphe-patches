package app.morphe.extension.shared.archive;

import static android.media.session.PlaybackState.*;
import static org.junit.Assert.*;

import org.junit.Test;

public class PlaybackContextTest {
    @Test public void sessionsUseProgressNotWallTimeOrIdleSamples() {
        PlaybackRanges r = new PlaybackRanges();
        r.sample("a", 0, 0, 4000);
        var a = r.sample("a", 1000, 1000, 5000);
        r.endPlay();
        r.sample("b", 0, 900999, 1);
        var b = r.sample("b", 1000, 901999, 2);
        assertEquals(a.session(), b.session());
        assertNotEquals(a.play(), b.play());
        r.sample("b", 1000, 1801999, 3);
        var resumed = r.sample("b", 2000, 1802999, 4);
        assertNotEquals(b.session(), resumed.session());
        assertNotEquals(b.play(), resumed.play());
        r.reset();
        r.sample("b", 2000, 1803999, 5);
        assertNotEquals(resumed.session(), r.sample("b", 3000, 1804999, 6).session());
    }

    @Test public void speedTransitionsKeepPlayAndSession() {
        PlaybackRanges r = new PlaybackRanges();
        r.speed(1f);
        r.sample("a", 0, 0, 0);
        var first = r.sample("a", 1000, 1000, 1000);
        r.sample("a", 2000, 2000, 2000);
        assertNull(r.speed(1f));
        assertNull(r.speed(Float.NaN));
        assertEquals(1000, r.speed(1.5f).speedMilli());
        r.sample("a", 3000, 3000, 3000);
        var next = r.sample("a", 4500, 4000, 4000);
        assertEquals(1500, next.speedMilli());
        assertEquals(first.play(), next.play());
        assertEquals(first.session(), next.session());
        assertNotEquals(first.span(), next.span());
    }

    @Test public void startupDuplicatesAndAbandonedStallsAreNotRebuffers() {
        var h = new PlaybackHealth();
        assertEquals(-1, h.transition(STATE_BUFFERING, 0, false));
        assertEquals(-1, h.transition(STATE_PLAYING, 100, false));
        h.transition(STATE_BUFFERING, 1000, true);
        h.transition(STATE_BUFFERING, 1100, true);
        assertEquals(250, h.transition(STATE_PLAYING, 1250, true));
        assertEquals(-1, h.transition(STATE_PLAYING, 1300, true));
        h.transition(STATE_BUFFERING, 1500, true);
        h.transition(STATE_PAUSED, 1600, true);
        assertEquals(-1, h.transition(STATE_PLAYING, 1700, true));
        assertTrue(h.isNewError(STATE_ERROR));
        h.transition(STATE_ERROR, 1800, true);
        assertFalse(h.isNewError(STATE_ERROR));
        h.reset();
        assertEquals(-1, h.transition(STATE_PLAYING, 2000, false));
    }

    @Test public void firstSpeedKeepsBaselineAndFastPlaybackCounts() {
        var r = new PlaybackRanges();
        r.sample("fast", 0, 0, 0);
        assertNull(r.speed(8f));
        var first = r.sample("fast", 8000, 1000, 1000);
        assertEquals(8000, first.speedMilli());
        assertEquals(1000, first.elapsed());
        assertEquals(0, first.from());
    }
}
