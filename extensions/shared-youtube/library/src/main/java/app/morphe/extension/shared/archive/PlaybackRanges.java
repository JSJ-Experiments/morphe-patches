package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

/** Main-thread sampler. A seek is a discontinuity, not listening time. */
final class PlaybackRanges {
    record Range(String video, long started, long from, long to, long elapsed,
                 long play, long span, int revision, long session, int speedMilli) {}

    // Process-local counters. The store namespaces them off the playback thread.
    private static final long SESSION_GAP = 15 * 60_000L;
    private long play, span, session;
    private long lastProgress = -1, lastProgressPlay;
    private int speedMilli;
    private int revision;
    private String playVideo;

    private String video;
    private long lastTick, lastPosition, started, from, elapsed, lastFlush;
    private boolean dirty;
    private long skipUntil;

    void skipping(long clock) {
        // Outgoing ticks may continue while MediaSession already reports the next item.
        skipUntil = clock + 5000;
    }

    void reset() {
        lastProgress = -1;
        endPlay();
    }

    // Stops end plays, not listening sessions. Privacy/account boundaries call reset instead.
    void endPlay() {
        speedMilli = 0;
        playVideo = null;
        skipUntil = lastPosition = 0;
        video = null;
        dirty = false;
    }

    @Nullable
    Range speed(float speed) {
        if (!(speed > 0 && speed <= 32)) return null;
        int next = Math.round(speed * 1000);
        if (next == speedMilli) return null;
        if (speedMilli == 0 && revision == 0) {
            speedMilli = next;
            return null;
        }
        Range previous = flush(true);
        speedMilli = next;
        return previous;
    }

    boolean heardCurrentPlay() {
        return playVideo != null && lastProgress >= 0 && play == lastProgressPlay;
    }

    boolean isDirty() {
        return dirty;
    }

    long lastPosition() {
        return lastPosition;
    }

    @Nullable
    String activeVideo() {
        return video;
    }

    /**
     * Immediately flushes any pending unsaved range.
     *
     * @param endSpan {@code true} on hard boundaries (pause, stop, seek, track switch, session end)
     *                so subsequent playback starts a fresh continuous span; {@code false} for a
     *                checkpoint (e.g. app moving to background while audio continues playing).
     */
    @Nullable
    Range flush(boolean endSpan) {
        Range result = dirty ? snapshot() : null;
        dirty = false;
        if (endSpan) {
            video = null;
        } else {
            lastFlush = lastTick;
        }
        return result;
    }

    // Snapshots replace the previous row for this continuous range.
    @Nullable
    Range sample(String id, long position, long clock, long wall) {
        return sample(id, position, clock, wall, 0);
    }

    @Nullable
    Range sample(String id, long position, long clock, long wall, long duration) {
        long dt = clock - lastTick;
        long advance = position - lastPosition;
        Range result = null;
        if (!id.equals(video) || dt <= 0 || dt > 4000 || advance < 0
                || advance > Math.max(4000, speedMilli) * dt / 1000 + 500 || advance == 0) {
            if (dirty) result = snapshot();
            // Treat a large wrap as repeat-one, not an ordinary rewind. Scale for short tracks.
            boolean restart = advance < 0 && (clock < skipUntil && position < 3000
                    || duration > 0 && lastPosition >= duration - Math.min(4000, duration / 3)
                    && position <= Math.min(3000, duration / 3));
            if (!id.equals(playVideo) || restart || dt >= SESSION_GAP) {
                skipUntil = 0;
                playVideo = id;
                play++;
            }
            span++;
            revision = 0;
            video = id;
            started = wall;
            from = position;
            elapsed = 0;
            lastFlush = 0;
            dirty = false;
        } else {
            // Only observed progress extends a session. Paused/stationary ticks do not.
            if (lastProgress < 0 || lastTick - lastProgress >= SESSION_GAP) {
                if (lastProgress >= 0 && play == lastProgressPlay) play++;
                session++;
            }
            lastProgressPlay = play;
            lastProgress = clock;
            elapsed += dt;
            dirty = true;
        }
        lastTick = clock;
        lastPosition = position;
        if (dirty && (lastFlush == 0 || clock - lastFlush >= 10000)) {
            result = snapshot();
            lastFlush = clock;
            dirty = false;
        }
        return result;
    }

    private Range snapshot() {
        return new Range(video, started, from, lastPosition, elapsed, play, span, ++revision, session, speedMilli);
    }
}
