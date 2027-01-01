package app.morphe.extension.shared.archive;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.StatFs;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import app.morphe.extension.shared.requests.Requester;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/** Persistent eligibility in SQLite. Download one thumbnail at a time. */
final class Artwork {
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static long nextAttempt;
    private static final int MAX_BYTES = 256 * 1024;

    static boolean allowed(boolean chargingOnly, boolean charging, int battery, int minimum) {
        return charging || (!chargingOnly && battery >= Math.max(0, Math.min(100, minimum)));
    }

    private static boolean ready() {
        if (!ListeningArchive.enabled() || !SharedYouTubeSettings.ARCHIVE_ART.get()) return false;
        return readyNetwork(false);
    }

    static boolean assetReady() {
        return readyNetwork(true);
    }

    private static boolean readyNetwork(boolean ethernet) {
        Context c = Utils.getContext();
        BatteryManager power = c.getSystemService(BatteryManager.class);
        android.content.Intent battery = c.registerReceiver(null,
                new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
        boolean mainsOnly = battery != null && !battery.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true);
        if (power == null || !allowed(SharedYouTubeSettings.ARCHIVE_CHARGING.get(), mainsOnly || power.isCharging(),
                power.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY),
                SharedYouTubeSettings.ARCHIVE_MIN_BATTERY.get())) return false;
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || ethernet && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && new StatFs(c.getFilesDir().getPath()).getAvailableBytes() > 500L * 1024 * 1024;
    }

    static void schedule(ArchiveStore db, long generation) {
        long now = SystemClock.elapsedRealtime();
        if (now < nextAttempt || busy.get()) return;
        nextAttempt = now + 10000;
        if (!ready()) return;
        int minutes = SharedYouTubeSettings.ARCHIVE_MAX_MINUTES.get();
        long maxDurationMs = minutes <= 0 ? Long.MAX_VALUE : Math.min(1440, minutes) * 60000L;
        String id = db.nextArtwork(maxDurationMs, System.currentTimeMillis());
        if (id == null) return;
        db.defer(id);
        busy.set(true);
        Utils.runOnBackgroundThread(() -> {
            try {
                if (ready()) ListeningArchive.received(generation, id, download(id));
            } catch (IOException | RuntimeException ignored) {
                // Retry at most hourly, without logging private video IDs.
            } finally {
                busy.set(false);
            }
        });
    }

    private static byte[] download(String id) throws IOException {
        HttpURLConnection connection = Requester.openConnection("https://i.ytimg.com/vi/" + id + "/mqdefault.jpg");
        try {
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(5000);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            if (connection.getResponseCode() != 200 || connection.getContentLengthLong() > MAX_BYTES)
                throw new IOException();
            try (InputStream input = connection.getInputStream()) {
                return readJpeg(input);
            }
        } finally {
            connection.disconnect();
        }
    }

    static byte[] readJpeg(InputStream input) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (output.size() + n > MAX_BYTES) throw new IOException();
            output.write(buffer, 0, n);
        }
        byte[] image = output.toByteArray();
        int n = image.length;
        if (n < 4 || image[0] != -1 || image[1] != (byte) 0xd8 || image[n-2] != -1 || image[n-1] != (byte) 0xd9)
            throw new IOException();
        return image;
    }
}
