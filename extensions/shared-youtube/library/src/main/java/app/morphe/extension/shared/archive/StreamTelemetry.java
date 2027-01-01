package app.morphe.extension.shared.archive;

import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.spoof.MicroGStreamSpoofingPatch;

/**
 * NetFetch exposes response chunks but no end hook. Sample at most the first 30 seconds,
 * closing after two idle seconds. One timer per admitted request, never one per chunk.
 */
final class StreamTelemetry implements Runnable {
    private static final int LIMIT = 64;
    private static final long IDLE_MS = 2000, FIRST_BYTE_MS = 8000, MAX_MS = 30000;
    private static boolean cleanupScheduled; // Timer thread only.
    private static final AtomicInteger pending = new AtomicInteger();
    private static final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1, task -> {
        Thread t = new Thread(task, "Archive-stream-sampler");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private final StreamMetrics metrics;
    private final long wall = System.currentTimeMillis();
    private final long generation = ListeningArchive.currentGeneration();
    private final Object account = AuthUtils.getAccountEpoch();
    private final Object profile = ListeningArchive.profileEpoch();
    private final String provider;
    private volatile JSONObject route;
    private String owner; // Resolved on the sampler worker, never on the network thread.
    private final StreamNetwork.Snapshot initialNetwork = StreamNetwork.snapshot();
    // Single writer: either the synchronized UMP parser or a thread-local range reader.
    private volatile boolean writing, sealed, ended;
    private int drainRetries;
    private String closeReason;
    private long closedAt;
    private volatile long lastChunk = -1;

    private StreamTelemetry(StreamMetrics metrics) {
        this.metrics = metrics;
        provider = MicroGStreamSpoofingPatch.archiveProviderState();
    }

    @Nullable
    static StreamTelemetry open(String url, String transport, @Nullable String hint) {
        return open(new StreamMetrics(url, transport, hint, SystemClock.elapsedRealtime()));
    }

    @Nullable
    static StreamTelemetry open(StreamMetrics metrics) {
        if (pending.incrementAndGet() > LIMIT) {
            pending.decrementAndGet();
            return null;
        }
        boolean submitted = false;
        try {
            StreamTelemetry sample = new StreamTelemetry(metrics);
            timer.execute(sample::start);
            submitted = true;
            return sample;
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            if (!submitted) pending.decrementAndGet();
        }
    }

    private void start() {
        boolean scheduled = false;
        try {
            if (!valid()) return;
            ListeningArchive.ensureLifecycleRegistered();
            // Drop requests opened before the listener could observe a profile switch.
            if (profile == null || !valid()) return;
            owner = ListeningArchive.historyAccount();
            if (owner.isEmpty() || !valid()) return;
            StreamNetwork.register();
            StreamRoute.sample(metrics.edge, () -> !sealed && valid(), value -> route = value);
            timer.schedule(this, IDLE_MS, TimeUnit.MILLISECONDS);
            scheduled = true;
        } finally {
            if (!scheduled) release();
        }
    }

    private void release() {
        sealed = true;
        if (pending.decrementAndGet() == 0 && !cleanupScheduled) {
            cleanupScheduled = true;
            timer.schedule(() -> {
                cleanupScheduled = false;
                if (pending.get() == 0) StreamNetwork.unregister();
            }, 30, TimeUnit.SECONDS);
        }
    }

    @Nullable
    StreamMetrics begin(int size) {
        if (sealed) return null;
        writing = true;
        if (sealed) {
            writing = false;
            return null;
        }
        long now = SystemClock.elapsedRealtime();
        metrics.chunk(size, now);
        lastChunk = now;
        return metrics;
    }

    void finishChunk() { writing = false; }
    void end() { ended = true; }

    private boolean valid() {
        return generation == ListeningArchive.currentGeneration() && account == AuthUtils.getAccountEpoch()
                && profile == ListeningArchive.profileEpoch() && StreamAudioCapture.isEnabled();
    }

    static long deadline(long started, long last) {
        return last < 0 ? started + FIRST_BYTE_MS : Math.min(started + MAX_MS, last + IDLE_MS);
    }

    @Override public void run() {
        boolean rescheduled = false;
        try {
            if (!valid()) return;
            if (!sealed) {
                long now = SystemClock.elapsedRealtime();
                long until = deadline(metrics.started, lastChunk);
                boolean finished = ended;
                if (!finished && now < until) {
                    timer.schedule(this, until - now, TimeUnit.MILLISECONDS);
                    rescheduled = true;
                    return;
                }
                // Never block the network reader on serialization or SQLite.
                sealed = true;
                closedAt = Math.min(now, until);
                closeReason = finished ? "end" : closedAt >= metrics.started + MAX_MS ? "limit" : "idle";
            }
            if (writing) {
                if (++drainRetries > 10) return;
                timer.schedule(this, 10, TimeUnit.MILLISECONDS);
                rescheduled = true;
                return;
            }
            if (lastChunk < 0) return;
            JSONObject data = metrics.payload().put("provider_at_open", provider)
                    .put("sample_end", closeReason).put("edge_route", route);
            StreamNetwork.Snapshot network = StreamNetwork.snapshot();
            if (initialNetwork != null) data.put("network_at_open", initialNetwork.json());
            if (network != null) {
                data.put("network_at_sample", network.json());
                if (initialNetwork != null && initialNetwork.registration() == network.registration()) {
                    data.put("default_network_changes", network.changes() - initialNetwork.changes());
                }
            }
            if (MicroGStreamSpoofingPatch.rejectionDuring(metrics.started, closedAt)) {
                data.put("app_rejection_observed", true);
            }
            if (!valid()) return;
            String payload = data.toString(), video = metrics.videoId();
            ListeningArchive.execute(false, db -> {
                if (owner.equals(ListeningArchive.historyAccount()) && valid()) {
                    db.recordEvent(wall, "stream_sample", video, payload, owner);
                }
            });
        } catch (Exception ignored) {
            // Optional telemetry must never interfere with playback or staging.
        } finally {
            if (!rescheduled) release();
        }
    }
}
