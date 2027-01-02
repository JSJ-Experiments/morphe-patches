package app.morphe.extension.shared.archive;

import org.junit.Test;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import static org.junit.Assert.*;

public class PlaybackRangesTest {
    @Test public void seekDoesNotCountUnheardInterval() {
        PlaybackRanges s = new PlaybackRanges();
        assertNull(s.sample("a", 5000, 0, 10000));
        assertEquals(new PlaybackRanges.Range("a", 10000, 5000, 6000, 1000, 1, 1, 1, 1, 0), s.sample("a", 6000, 1000, 11000));
        assertNull(s.sample("a", 7000, 2000, 12000));
        assertEquals(new PlaybackRanges.Range("a", 10000, 5000, 7000, 2000, 1, 1, 2, 1, 0), s.sample("a", 99000, 3000, 13000));
        assertEquals(new PlaybackRanges.Range("a", 13000, 99000, 100000, 1000, 1, 2, 1, 1, 0), s.sample("a", 100000, 4000, 14000));
    }

    @Test public void pausesRepeatsAndSwitchesHaveSeparateSpans() {
        PlaybackRanges s = new PlaybackRanges();
        s.sample("a", 0, 0, 0);
        assertNull(s.sample("a", 0, 1000, 1000));
        assertEquals(1000, s.sample("a", 1000, 2000, 2000).started());
        assertNull(s.sample("a", 2000, 3000, 3000));
        assertEquals(2000, s.sample("a", 0, 4000, 4000).to());
        assertEquals(4000, s.sample("a", 1000, 5000, 5000).started());
        assertNull(s.sample("a", 2000, 6000, 6000));
        assertEquals("a", s.sample("b", 0, 7000, 7000).video());
        assertNull(s.sample("b", 1000, 50000, 50000));
        assertEquals(1000, s.sample("b", 2000, 51000, 51000).elapsed());
        s.reset();
        assertNull(s.sample("b", 3000, 52000, 52000));
    }

    @Test public void checkpointDoesNotSumRepeatedSnapshots() {
        PlaybackRanges s = new PlaybackRanges();
        int emitted = 0;
        for (int i = 0; i <= 101; i++) {
            var r = s.sample("a", i * 2000, i * 1000, i * 1000);
            if (r == null) continue;
            assertEquals(0, r.started());
            assertEquals(i * 1000, r.elapsed());
            assertEquals(i * 2000, r.to());
            emitted++;
        }
        assertEquals(11, emitted);
    }

    @Test public void trailingTicksDoNotSplitPlayButWrapAndLongIdleDo() {
        PlaybackRanges s = new PlaybackRanges();
        s.sample("a", 5000, 1000, 1000);
        assertEquals(1, s.sample("a", 6000, 2000, 2000).play());
        s.flush(true);
        s.skipping(2000);
        s.sample("a", 7000, 3000, 3000);
        assertEquals(1, s.sample("a", 8000, 4000, 4000).play());
        s.sample("a", 1000, 5000, 5000);
        assertEquals(2, s.sample("a", 3000, 6000, 6000).play());
        s.sample("a", 17000, 10000, 10000, 20000);
        s.sample("a", 1800, 11000, 11000, 20000);
        assertEquals(3, s.sample("a", 3800, 12000, 12000).play());
        s.flush(true);
        s.sample("a", 3800, 1000000, 0);
        assertEquals(4, s.sample("a", 4800, 1001000, 1000).play());
        s.reset();
        assertEquals(0, s.lastPosition());
    }

    @Test public void batteryPolicy() {
        assertFalse(Artwork.allowed(true, false, 99, 70));
        assertTrue(Artwork.allowed(true, true, 0, 70));
        assertFalse(Artwork.allowed(false, false, 69, 70));
        assertTrue(Artwork.allowed(false, false, 70, 70));
        assertFalse(Artwork.allowed(false, false, Integer.MIN_VALUE, 70));
    }

    @Test public void refusesTruncatedAndOversizeArtwork() throws Exception {
        byte[] jpeg = {-1, -40, 0, -1, -39};
        assertArrayEquals(jpeg, Artwork.readJpeg(new ByteArrayInputStream(jpeg)));
        for (byte[] invalid : new byte[][]{new byte[0], {-1,-40,0,0}, new byte[262145]}) {
            assertThrows(IOException.class, () -> Artwork.readJpeg(new ByteArrayInputStream(invalid)));
        }
    }

    @Test public void eventDrivenFlushPreservesOrEndsSpanAppropriately() {
        PlaybackRanges s = new PlaybackRanges();
        // Start playing at 0s -> 1s (first flush at 1s), then 2s -> 3s (dirty, unsaved).
        s.sample("a", 0, 0, 1000);
        assertNotNull(s.sample("a", 1000, 1000, 2000));
        assertNull(s.sample("a", 2000, 2000, 3000));
        assertNull(s.sample("a", 3000, 3000, 4000));
        assertTrue(s.isDirty());

        // App moves to background (endSpan=false): flushes immediately WITHOUT breaking active span.
        PlaybackRanges.Range bg = s.flush(false);
        assertEquals(new PlaybackRanges.Range("a", 1000, 0, 3000, 3000, 1, 1, 2, 1, 0), bg);
        assertFalse(s.isDirty());
        assertNull(s.flush(false));

        // Background audio keeps playing to 4s -> stays in same continuous span (started=1000, from=0).
        assertNull(s.sample("a", 4000, 4000, 5000));
        // Playback pauses (endSpan=true): flushes and ends span so resume starts a fresh span.
        PlaybackRanges.Range paused = s.flush(true);
        assertEquals(new PlaybackRanges.Range("a", 1000, 0, 4000, 4000, 1, 1, 3, 1, 0), paused);
        assertNull(s.activeVideo());

        // Resume at 4s -> 5s starts a fresh span starting at wall=10000, from=4000.
        assertNull(s.sample("a", 4000, 9000, 10000));
        PlaybackRanges.Range resumed = s.sample("a", 5000, 10000, 11000);
        assertEquals(new PlaybackRanges.Range("a", 10000, 4000, 5000, 1000, 1, 2, 1, 1, 0), resumed);
    }

    @Test public void formatsAccountIdentifiersSafely() {
        assertEquals("user@example.com", ListeningArchive.formatAccountId("user@example.com", ""));
        assertEquals("user@example.com#12345", ListeningArchive.formatAccountId("user@example.com", "12345"));
        assertEquals("page:12345", ListeningArchive.formatAccountId(null, "12345"));
        assertEquals("signed_out", ListeningArchive.formatAccountId(null, null));
        assertNull(ListeningArchive.formatAccountId("INCOGNITO_ACCOUNT_NAME", ""));
        String alias=ListeningArchive.profileId("user@example.com");
        assertTrue(alias.matches("p1:[0-9a-f]{64}"));
        assertEquals(alias,ListeningArchive.profileId(alias));
        assertFalse(alias.equals(ListeningArchive.profileId("user@example.com#12345")));
        assertNull(ListeningArchive.profileId(null));
        assertEquals("",ListeningArchive.profileId(""));
    }
}
