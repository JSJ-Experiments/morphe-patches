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
    private static final long IDLE_MS = 2000, MAX_MS = 30000;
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
    private String owner; // Resolved on the sampler worker, never on the network thread.
    private final StreamNetwork.Snapshot initialNetwork = StreamNetwork.snapshot();
    // Single writer: either the synchronized UMP parser or a thread-local range reader.
    private volatile boolean writing, sealed, ended;
    private volatile long lastChunk = -1;

    private StreamTelemetry(String url, String transport, String hint) {
        metrics = new StreamMetrics(url, transport, hint, SystemClock.elapsedRealtime());
        provider = MicroGStreamSpoofingPatch.archiveProviderState();
    }

    @Nullable
    static StreamTelemetry open(String url, String transport, @Nullable String hint) {
        if (pending.incrementAndGet() > LIMIT) {
            pending.decrementAndGet();
            return null;
        }
        try {
            StreamTelemetry sample = new StreamTelemetry(url, transport, hint);
            timer.execute(sample::start);
            return sample;
        } catch (RuntimeException ignored) {
            pending.decrementAndGet();
            return null;
        }
    }

    private void start() {
        try {
            if (!valid()) {
                release();
                return;
            }
            owner = ListeningArchive.historyAccount();
            if (owner.isEmpty()) {
                release();
                return;
            }
            StreamNetwork.register();
            timer.schedule(this, IDLE_MS, TimeUnit.MILLISECONDS);
        } catch (RuntimeException ignored) {
            release();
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

    @Override public void run() {
        boolean rescheduled = false;
        try {
            if (!valid()) return;
            long now = SystemClock.elapsedRealtime();
            long remaining = metrics.started + MAX_MS - now;
            long last = lastChunk;
            if (last >= 0) remaining = Math.min(remaining, last + IDLE_MS - now);
            if (!ended && remaining > 0 && !sealed) {
                timer.schedule(this, Math.min(IDLE_MS, remaining), TimeUnit.MILLISECONDS);
                rescheduled = true;
                return;
            }
            // Seal before inspecting writing. A reader can never wait on serialization or SQLite.
            sealed = true;
            if (writing) {
                timer.schedule(this, 10, TimeUnit.MILLISECONDS);
                rescheduled = true;
                return;
            }
            if (lastChunk < 0) return;
            JSONObject data = metrics.payload().put("provider_at_open", provider)
                    .put("sample_end", ended ? "end" : now - metrics.started >= MAX_MS ? "limit" : "idle");
            StreamNetwork.Snapshot network = StreamNetwork.snapshot();
            if (initialNetwork != null) data.put("network_at_open", initialNetwork.json());
            if (network != null) {
                data.put("network_at_sample", network.json());
                if (initialNetwork != null) data.put("default_network_changes", network.changes() - initialNetwork.changes());
            }
            if (MicroGStreamSpoofingPatch.rejectionDuring(metrics.started, lastChunk)) {
                data.put("app_rejection_observed", true);
            }
            if (!valid()) return;
            String payload = data.toString(), video = metrics.videoId();
            ListeningArchive.execute(false, db -> {
                if (valid() && owner.equals(ListeningArchive.historyAccount())) {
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
