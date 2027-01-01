package app.morphe.extension.shared.archive;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.*;

public class StorageMetricsTest {

    @Test
    public void computesMultiDayAndDayOneGrowthRates() {
        long day = StorageMetrics.MS_PER_DAY;
        long now = 100 * day;

        // Multi-day samples: grew by 50 MB total (40 MB audio) over 5 days -> 10 MB/day, 300 MB/mo.
        List<StorageMetrics.DailySample> samples = List.of(
                new StorageMetrics.DailySample(95, 10L * 1024 * 1024, 5L * 1024 * 1024, 95 * day),
                new StorageMetrics.DailySample(98, 40L * 1024 * 1024, 25L * 1024 * 1024, 98 * day)
        );
        StorageMetrics.Snapshot multiDay = new StorageMetrics.Snapshot(
                15L * 1024 * 1024, 2L * 1024 * 1024, 20,
                45L * 1024 * 1024, 12, 2,
                50, 120, 15, 2,
                20L * 1024 * 1024, 40L * 1024 * 1024,
                4, 8, 40, 80,
                256L * 1024 * 1024, 10L * 1024 * 1024 * 1024,
                95 * day, now - 600_000L, now, samples
        );

        StorageMetrics.GrowthEstimate growth = StorageMetrics.computeGrowth(multiDay);
        assertEquals(10.0 * 1024 * 1024, growth.dailyTotalBytes(), 1024.0);
        assertEquals(300.0 * 1024 * 1024, growth.monthlyTotalBytes(), 30_720.0);
        assertEquals(8.0 * 1024 * 1024, growth.dailyAudioBytes(), 1024.0);
        assertEquals(240.0 * 1024 * 1024, growth.monthlyAudioBytes(), 30_720.0);

        // Day-1 fallback (only 10 minutes of usage): denominator clamped to 1 day so no wild spikes.
        StorageMetrics.Snapshot dayOne = new StorageMetrics.Snapshot(
                2L * 1024 * 1024, 512 * 1024, 5,
                8L * 1024 * 1024, 2, 0,
                3, 5, 1, 1,
                0L, 10L * 1024 * 1024,
                0, 2, 0, 5,
                256L * 1024 * 1024, 5L * 1024 * 1024 * 1024,
                now - 600_000L, 0L, now, List.of()
        );
        StorageMetrics.GrowthEstimate dayOneGrowth = StorageMetrics.computeGrowth(dayOne);
        assertEquals(10.0 * 1024 * 1024, dayOneGrowth.dailyTotalBytes(), 1.0);
        assertEquals(8.0 * 1024 * 1024, dayOneGrowth.dailyAudioBytes(), 1.0);
    }

    @Test
    public void formatsRemainingCapacityAndDashboardSections() {
        assertEquals("Quota reached (LRU evicting)", StorageMetrics.formatRemainingTime(0, 1000, true));
        assertEquals("Calculating (no growth yet)", StorageMetrics.formatRemainingTime(10_000, 0, false));
        assertEquals("~12 hours", StorageMetrics.formatRemainingTime(500, 1000, false));
        assertEquals("~10 days", StorageMetrics.formatRemainingTime(10_000, 1000, false));
        assertEquals("~3.0 months", StorageMetrics.formatRemainingTime(90_000, 1000, false));
        assertEquals("> 5 years", StorageMetrics.formatRemainingTime(5_000_000, 1000, false));
        assertEquals("Never (local cache only)", StorageMetrics.formatLastSync(0, 100_000));

        StorageMetrics.Snapshot snap = new StorageMetrics.Snapshot(
                4L * 1024 * 1024, 1L * 1024 * 1024, 10,
                16L * 1024 * 1024, 5, 1,
                20, 45, 3, 1,
                6L * 1024 * 1024, 14L * 1024 * 1024,
                2, 3, 15, 30,
                256L * 1024 * 1024, 4L * 1024 * 1024 * 1024,
                1_000_000L, 0L, 1_000_000L + StorageMetrics.MS_PER_DAY * 2, List.of()
        );
        String text = StorageMetrics.formatDashboard(snap);
        assertTrue(text.contains("TOTAL STORAGE"));
        assertTrue(text.contains("History database:"));
        assertTrue(text.contains("Metadata (DB minus art):"));
        assertTrue(text.contains("Thumbnails:"));
        assertTrue(text.contains("BREAKDOWN BY CATEGORY"));
        assertTrue(text.contains("80.0%")); // 16 MB / 20 MB audio
        assertTrue(text.contains("5.0%"));  // 1 MB / 20 MB thumbnails
        assertTrue(text.contains("15.0%")); // 3 MB / 20 MB metadata DB
        assertTrue(text.contains("OFFLOAD / SYNC STATUS"));
        assertTrue(text.contains("Offloaded / synced:"));
        assertTrue(text.contains("Pending offload:"));
        assertTrue(text.contains("Last successful sync/offload:"));
        assertTrue(text.contains("Daily growth:"));
        assertTrue(text.contains("Monthly growth:"));
        assertTrue(text.contains("Audio quota left:"));
        assertTrue(text.contains("Device free:"));
    }
}
