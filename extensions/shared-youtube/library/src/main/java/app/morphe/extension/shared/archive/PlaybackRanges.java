package app.morphe.extension.shared.archive;

import androidx.annotation.Nullable;

/** Main-thread sampler. A seek is a discontinuity, not listening time. */
final class PlaybackRanges {
    record Range(String video, long started, long from, long to, long elapsed,
                 long play, long span, int revision) {}

    // Process-local counters. The store namespaces them off the playback thread.
    private long play, span;
    private int revision;
    private String playVideo;

    private String video;
    private long lastTick, lastPosition, started, from, elapsed, lastFlush;
    private boolean dirty;

    void reset() {
        playVideo = null;
        video = null;
        dirty = false;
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
        long dt = clock - lastTick;
        long advance = position - lastPosition;
        Range result = null;
        if (!id.equals(video) || dt <= 0 || dt > 4000 || advance < 0
                || advance > 4 * dt + 500 || advance == 0) {
            if (dirty) result = snapshot();
            if (!id.equals(playVideo)) {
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
        return new Range(video, started, from, lastPosition, elapsed, play, span, ++revision);
    }
}
