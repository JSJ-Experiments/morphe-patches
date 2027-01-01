package app.morphe.extension.shared.archive;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Pure-Java storage analytics, growth estimation, and dashboard formatting for Listening Archive.
 */
final class StorageMetrics {
    static final long MS_PER_DAY = 86_400_000L;
    static final double DAYS_PER_MONTH = 30.0;

    record DailySample(long dayEpoch, long totalBytes, long audioBytes, long recordedMs) {}

    record Snapshot(
            long dbFileBytes,
            long thumbnailBytes,
            int thumbnailCount,
            long audioStagingBytes,
            int audioTrackCount,
            int offlineRefCount,
            int mediaCount,
            int spanCount,
            int eventCount,
            int accountCount,
            long syncedBytes,
            long unsyncedBytes,
            int syncedTrackCount,
            int unsyncedTrackCount,
            int syncedSpanCount,
            int unsyncedSpanCount,
            long audioQuotaBytes,
            long deviceAvailableBytes,
            long firstActivityMs,
            long lastSyncUtcMs,
            long nowMs,
            List<DailySample> samples
    ) {
        long totalBytes() {
            return dbFileBytes + audioStagingBytes;
        }

        long metadataDbBytes() {
            return Math.max(0L, dbFileBytes - thumbnailBytes);
        }
    }

    record GrowthEstimate(double dailyTotalBytes, double monthlyTotalBytes,
                          double dailyAudioBytes, double monthlyAudioBytes) {}

    private StorageMetrics() {
    }

    /**
     * Estimates daily and 30-day monthly storage growth from daily samples (preferred when >= 1 day
     * of history exists) with a Day-1 fallback clamped to at least 1 day to avoid wild spikes.
     */
    static GrowthEstimate computeGrowth(Snapshot snap) {
        long total = snap.totalBytes();
        long audio = snap.audioStagingBytes();
        if (total <= 0) {
            return new GrowthEstimate(0.0, 0.0, 0.0, 0.0);
        }

        // 1. Prefer observed growth across persisted daily snapshots within the last 30 days.
        DailySample earliest = null;
        if (snap.samples() != null && !snap.samples().isEmpty()) {
            long cutoffMs = snap.nowMs() - (long) (DAYS_PER_MONTH * MS_PER_DAY);
            for (DailySample s : snap.samples()) {
                if (s.recordedMs() >= cutoffMs && (earliest == null || s.recordedMs() < earliest.recordedMs())) {
                    earliest = s;
                }
            }
        }

        if (earliest != null && snap.nowMs() - earliest.recordedMs() >= MS_PER_DAY) {
            double days = (snap.nowMs() - earliest.recordedMs()) / (double) MS_PER_DAY;
            double deltaTotal = Math.max(0L, total - earliest.totalBytes());
            double deltaAudio = Math.max(0L, audio - earliest.audioBytes());
            if (deltaTotal > 0 || total == earliest.totalBytes()) {
                double dailyTotal = deltaTotal / days;
                double dailyAudio = deltaAudio / days;
                return new GrowthEstimate(dailyTotal, dailyTotal * DAYS_PER_MONTH,
                        dailyAudio, dailyAudio * DAYS_PER_MONTH);
            }
        }

        // 2. Fallback: total accumulated divided by elapsed days since first activity (min 1.0 day).
        double elapsedDays = 1.0;
        if (snap.firstActivityMs() > 0 && snap.nowMs() > snap.firstActivityMs()) {
            elapsedDays = Math.max(1.0, (snap.nowMs() - snap.firstActivityMs()) / (double) MS_PER_DAY);
        }
        double dailyTotal = total / elapsedDays;
        double dailyAudio = audio / elapsedDays;
        return new GrowthEstimate(dailyTotal, dailyTotal * DAYS_PER_MONTH,
                dailyAudio, dailyAudio * DAYS_PER_MONTH);
    }

    static double percent(long part, long total) {
        if (total <= 0 || part <= 0) return 0.0;
        return Math.min(100.0, (part * 100.0) / total);
    }

    static String formatBytes(long bytes) {
        if (bytes < 0) bytes = 0;
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
    }

    static String formatRemainingTime(long remainingBytes, double dailyBytes, boolean isQuota) {
        if (remainingBytes <= 0) {
            return isQuota ? "Quota reached (LRU evicting)" : "Storage full";
        }
        if (dailyBytes < 1.0) {
            return "Calculating (no growth yet)";
        }
        double days = remainingBytes / dailyBytes;
        if (days < 1.0) {
            long hours = Math.max(1L, Math.round(days * 24.0));
            return "~" + hours + (hours == 1 ? " hour" : " hours");
        }
        if (days < 60.0) {
            long wholeDays = Math.round(days);
            return "~" + wholeDays + (wholeDays == 1 ? " day" : " days");
        }
        double months = days / DAYS_PER_MONTH;
        if (months < 24.0) {
            return String.format(Locale.US, "~%.1f months", months);
        }
        double years = days / 365.25;
        if (years > 5.0) {
            return "> 5 years";
        }
        return String.format(Locale.US, "~%.1f years", years);
    }

    static String formatLastSync(long lastSyncUtcMs, long nowMs) {
        if (lastSyncUtcMs <= 0) {
            return "Never (local cache only)";
        }
        DateFormat fmt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        String formatted = fmt.format(new Date(lastSyncUtcMs));
        long ageMs = Math.max(0L, nowMs - lastSyncUtcMs);
        String ago;
        if (ageMs < 60_000L) {
            ago = "just now";
        } else if (ageMs < 3_600_000L) {
            ago = (ageMs / 60_000L) + " min ago";
        } else if (ageMs < MS_PER_DAY) {
            ago = (ageMs / 3_600_000L) + " hr ago";
        } else {
            ago = (ageMs / MS_PER_DAY) + " d ago";
        }
        return formatted + " (" + ago + ")";
    }

    static String bar(double pct) {
        int filled = (int) Math.round(Math.max(0.0, Math.min(100.0, pct)) / 10.0);
        StringBuilder sb = new StringBuilder(12);
        sb.append('[');
        for (int i = 0; i < 10; i++) {
            sb.append(i < filled ? '#' : '.');
        }
        sb.append(']');
        return sb.toString();
    }

    static JSONObject toDashboardJson(Snapshot s, String appName, String currentAccount,
                                      boolean serverConfigured, String offloadStatus) throws JSONException {
        GrowthEstimate growth = computeGrowth(s);
        long remainingAudioQuota = Math.max(0L, s.audioQuotaBytes() - s.audioStagingBytes());
        String quotaRemain = formatRemainingTime(remainingAudioQuota, growth.dailyAudioBytes(), true);
        String deviceRemain = formatRemainingTime(s.deviceAvailableBytes(), growth.dailyTotalBytes(), false);

        JSONArray samplesArr = new JSONArray();
        if (s.samples() != null) {
            for (DailySample sample : s.samples()) {
                samplesArr.put(new JSONObject()
                        .put("dayEpoch", sample.dayEpoch())
                        .put("totalBytes", sample.totalBytes())
                        .put("audioBytes", sample.audioBytes())
                        .put("recordedMs", sample.recordedMs()));
            }
        }

        return new JSONObject()
                .put("appName", appName == null ? "" : appName)
                .put("totalBytes", s.totalBytes())
                .put("dbFileBytes", s.dbFileBytes())
                .put("metadataDbBytes", s.metadataDbBytes())
                .put("thumbnailBytes", s.thumbnailBytes())
                .put("thumbnailCount", s.thumbnailCount())
                .put("audioStagingBytes", s.audioStagingBytes())
                .put("audioTrackCount", s.audioTrackCount())
                .put("offlineRefCount", s.offlineRefCount())
                .put("mediaCount", s.mediaCount())
                .put("spanCount", s.spanCount())
                .put("eventCount", s.eventCount())
                .put("accountCount", s.accountCount())
                .put("currentAccount", currentAccount == null ? "" : currentAccount)
                .put("syncedBytes", s.syncedBytes())
                .put("unsyncedBytes", s.unsyncedBytes())
                .put("syncedTrackCount", s.syncedTrackCount())
                .put("unsyncedTrackCount", s.unsyncedTrackCount())
                .put("syncedSpanCount", s.syncedSpanCount())
                .put("unsyncedSpanCount", s.unsyncedSpanCount())
                .put("audioQuotaBytes", s.audioQuotaBytes())
                .put("deviceAvailableBytes", s.deviceAvailableBytes())
                .put("dailyTotalBytes", Math.round(growth.dailyTotalBytes()))
                .put("monthlyTotalBytes", Math.round(growth.monthlyTotalBytes()))
                .put("dailyAudioBytes", Math.round(growth.dailyAudioBytes()))
                .put("monthlyAudioBytes", Math.round(growth.monthlyAudioBytes()))
                .put("quotaRemainingText", quotaRemain)
                .put("deviceRemainingText", deviceRemain)
                .put("lastSyncUtcMs", s.lastSyncUtcMs())
                .put("lastSyncText", formatLastSync(s.lastSyncUtcMs(), s.nowMs()))
                .put("serverConfigured", serverConfigured)
                .put("offloadStatus", offloadStatus == null ? "" : offloadStatus)
                .put("samples", samplesArr);
    }

    static String formatDashboard(Snapshot s) {
        long total = s.totalBytes();
        long metaDb = s.metadataDbBytes();
        double audioPct = percent(s.audioStagingBytes(), total);
        double thumbPct = percent(s.thumbnailBytes(), total);
        double metaPct = percent(metaDb, total);

        long syncTotal = s.syncedBytes() + s.unsyncedBytes();
        double syncedPct = percent(s.syncedBytes(), syncTotal);
        double unsyncedPct = percent(s.unsyncedBytes(), syncTotal);

        GrowthEstimate growth = computeGrowth(s);
        long remainingAudioQuota = Math.max(0L, s.audioQuotaBytes() - s.audioStagingBytes());
        String quotaRemain = formatRemainingTime(remainingAudioQuota, growth.dailyAudioBytes(), true);
        String deviceRemain = formatRemainingTime(s.deviceAvailableBytes(), growth.dailyTotalBytes(), false);

        StringBuilder sb = new StringBuilder(768);
        sb.append("TOTAL STORAGE\n");
        sb.append("  Total used: ").append(formatBytes(total)).append('\n');
        sb.append("  History database: ").append(formatBytes(s.dbFileBytes())).append('\n');
        sb.append("  Metadata (DB minus art): ").append(formatBytes(metaDb)).append('\n');
        sb.append("  Thumbnails: ").append(formatBytes(s.thumbnailBytes()))
                .append(" (").append(s.thumbnailCount()).append(" covers)\n");
        sb.append("  Audio local cache: ").append(formatBytes(s.audioStagingBytes()))
                .append(" / ").append(formatBytes(s.audioQuotaBytes()))
                .append(" (").append(s.audioTrackCount()).append(" staged");
        if (s.offlineRefCount() > 0) {
            sb.append(", ").append(s.offlineRefCount()).append(" Smart Downloads refs");
        }
        sb.append(")\n");
        sb.append("  Records: ").append(s.mediaCount()).append(" items · ")
                .append(s.spanCount()).append(" spans · ")
                .append(s.eventCount()).append(" events · ")
                .append(s.accountCount()).append(s.accountCount() == 1 ? " account\n" : " accounts\n");

        sb.append("\nBREAKDOWN BY CATEGORY\n");
        sb.append(String.format(Locale.US, "  %s %5.1f%%  Audio cache (%s)\n",
                bar(audioPct), audioPct, formatBytes(s.audioStagingBytes())));
        sb.append(String.format(Locale.US, "  %s %5.1f%%  Thumbnails (%s)\n",
                bar(thumbPct), thumbPct, formatBytes(s.thumbnailBytes())));
        sb.append(String.format(Locale.US, "  %s %5.1f%%  History & metadata (%s)\n",
                bar(metaPct), metaPct, formatBytes(metaDb)));

        sb.append("\nOFFLOAD / SYNC STATUS\n");
        sb.append(String.format(Locale.US, "  Offloaded / synced: %s (%.1f%%)\n",
                formatBytes(s.syncedBytes()), syncedPct));
        sb.append(String.format(Locale.US, "  Pending offload:    %s (%.1f%%)\n",
                formatBytes(s.unsyncedBytes()), unsyncedPct));
        sb.append("  Tracks: ").append(s.syncedTrackCount()).append(" offloaded · ")
                .append(s.unsyncedTrackCount()).append(" pending\n");
        sb.append("  Spans:  ").append(s.syncedSpanCount()).append(" synced · ")
                .append(s.unsyncedSpanCount()).append(" pending\n");
        sb.append("  Last successful sync/offload:\n    ")
                .append(formatLastSync(s.lastSyncUtcMs(), s.nowMs())).append('\n');

        sb.append("\nGROWTH & REMAINING CAPACITY\n");
        sb.append("  Daily growth:   ").append(formatBytes(Math.round(growth.dailyTotalBytes()))).append("/day")
                .append(" (audio: ").append(formatBytes(Math.round(growth.dailyAudioBytes()))).append("/day)\n");
        sb.append("  Monthly growth: ").append(formatBytes(Math.round(growth.monthlyTotalBytes()))).append("/mo")
                .append(" (audio: ").append(formatBytes(Math.round(growth.monthlyAudioBytes()))).append("/mo)\n");
        sb.append("  Audio quota left: ").append(formatBytes(remainingAudioQuota))
                .append(" (").append(quotaRemain).append(")\n");
        sb.append("  Device free:      ").append(formatBytes(s.deviceAvailableBytes()))
                .append(" (").append(deviceRemain).append(")");
        return sb.toString();
    }
}
