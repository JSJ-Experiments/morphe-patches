package app.morphe.extension.shared.archive;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.os.StatFs;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.BaseVideoInformation;
import app.morphe.extension.shared.requests.Requester;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/** Persistent eligibility in SQLite. Prefers passive capture from already-loaded artwork; downloads at most one fallback thumbnail at a time. */
final class Artwork {
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static long nextAttempt;
    private static final int MAX_BYTES = 256 * 1024;
    static final int MAX_PASSIVE_RAW_BYTES = 512 * 1024;
    private static final int MAX_BITMAP_DIM = 480;

    // Tiny bounded RAM cache for thumbnails observed over Cronet or MediaMetadata just before playback starts.
    private static final Map<String, byte[]> passiveCache = Collections.synchronizedMap(
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
                    return size() > 32;
                }
            });

    // Video IDs confirmed saved in SQLite art table this session.
    private static final Set<String> savedSession = Collections.synchronizedSet(
            Collections.newSetFromMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > 256;
                }
            }));

    private static final Set<String> inFlightBitmaps = Collections.synchronizedSet(new java.util.HashSet<>());

    static boolean allowed(boolean chargingOnly, boolean charging, int battery, int minimum) {
        return charging || (!chargingOnly && battery >= Math.max(0, Math.min(100, minimum)));
    }

    static void markSaved(String videoId) {
        if (videoId != null) {
            savedSession.add(videoId);
            passiveCache.remove(videoId);
        }
    }

    static boolean hasCapturedRecently(String videoId) {
        return videoId != null && (savedSession.contains(videoId) || passiveCache.containsKey(videoId));
    }

    static void clearSessionCache() {
        passiveCache.clear();
        savedSession.clear();
        inFlightBitmaps.clear();
    }

    /** Extracts a safe 11-char video ID from a YouTube thumbnail URL path, or null if not a standard video thumbnail. */
    @Nullable
    static String extractThumbnailVideoId(@Nullable String host, @Nullable String path) {
        if (host == null || path == null) return null;
        if (!("i.ytimg.com".equals(host) || "i9.ytimg.com".equals(host) || "img.youtube.com".equals(host))) {
            return null;
        }
        String prefix;
        String suffix;
        if (path.startsWith("/vi/")) {
            prefix = "/vi/";
            suffix = ".jpg";
        } else if (path.startsWith("/vi_webp/")) {
            prefix = "/vi_webp/";
            suffix = ".webp";
        } else {
            return null;
        }
        int slash = path.indexOf('/', prefix.length());
        if (slash <= prefix.length()) return null;
        String id = path.substring(prefix.length(), slash);
        if (!BaseVideoInformation.isVideoId(id)) return null;
        String file = path.substring(slash + 1);
        if (!file.endsWith(suffix)) return null;
        String stem = file.substring(0, file.length() - suffix.length());
        return switch (stem) {
            case "mqdefault", "hqdefault", "sddefault", "maxresdefault", "default", "0", "hq720" -> id;
            default -> null;
        };
    }

    static boolean isValidJpeg(@Nullable byte[] image) {
        if (image == null || image.length < 4 || image.length > MAX_BYTES) return false;
        int n = image.length;
        return image[0] == -1 && image[1] == (byte) 0xd8 && image[n - 2] == -1 && image[n - 1] == (byte) 0xd9;
    }

    @Nullable
    static byte[] consumePassive(String videoId) {
        if (videoId == null) return null;
        return passiveCache.remove(videoId);
    }

    /** Stores an already-fetched JPEG/WebP thumbnail passively (zero extra requests, works on metered/VPN networks). */
    static void onPassiveBytes(ListeningArchive.Guard guard, String videoId, byte[] raw) {
        if (!guard.valid() || !SharedYouTubeSettings.ARCHIVE_ART.get()
                || !AudioSegmentStore.isSafeVideoId(videoId) || raw == null || raw.length < 12) return;
        byte[] jpeg = decodeToJpeg(raw);
        if (!isValidJpeg(jpeg)) return;
        passiveCache.put(videoId, jpeg);
        ListeningArchive.receivedPassive(guard.generation(), videoId, jpeg);
    }

    /** Captures an in-memory MediaMetadata artwork Bitmap off the caller thread with zero network requests. */
    static void captureBitmap(long generation, String videoId, @Nullable Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled() || !SharedYouTubeSettings.ARCHIVE_ART.get()
                || !ListeningArchive.enabled() || !AudioSegmentStore.isSafeVideoId(videoId)) return;
        if (savedSession.contains(videoId) || !inFlightBitmaps.add(videoId)) return;
        Bitmap copy;
        try {
            copy = bitmap.copy(Bitmap.Config.ARGB_8888, false);
        } catch (RuntimeException ignored) {
            inFlightBitmaps.remove(videoId);
            return;
        }
        if (copy == null) {
            inFlightBitmaps.remove(videoId);
            return;
        }
        Utils.runOnBackgroundThread(() -> {
            try {
                byte[] jpeg = encodeBitmapToJpeg(copy);
                if (isValidJpeg(jpeg)) {
                    passiveCache.put(videoId, jpeg);
                    ListeningArchive.receivedPassive(generation, videoId, jpeg);
                }
            } catch (RuntimeException ignored) {
            } finally {
                inFlightBitmaps.remove(videoId);
                copy.recycle();
            }
        });
    }

    @Nullable
    static byte[] decodeToJpeg(byte[] raw) {
        if (isValidJpeg(raw)) return raw;
        if (raw.length > MAX_PASSIVE_RAW_BYTES) return null;
        Bitmap decoded = null;
        try {
            decoded = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (decoded == null) return null;
            return encodeBitmapToJpeg(decoded);
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            if (decoded != null) decoded.recycle();
        }
    }

    @Nullable
    private static byte[] encodeBitmapToJpeg(Bitmap src) {
        Bitmap scaled = src;
        boolean ownsScaled = false;
        try {
            int w = src.getWidth(), h = src.getHeight();
            if (w <= 0 || h <= 0) return null;
            int max = Math.max(w, h);
            if (max > MAX_BITMAP_DIM) {
                float ratio = (float) MAX_BITMAP_DIM / max;
                scaled = Bitmap.createScaledBitmap(src, Math.max(1, Math.round(w * ratio)),
                        Math.max(1, Math.round(h * ratio)), true);
                ownsScaled = scaled != src;
            }
            for (int quality : new int[]{85, 72}) {
                ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
                if (scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                    byte[] bytes = out.toByteArray();
                    if (isValidJpeg(bytes)) return bytes;
                }
            }
            return null;
        } finally {
            if (ownsScaled) scaled.recycle();
        }
    }

    private static boolean ready() {
        if (!ListeningArchive.enabled() || !SharedYouTubeSettings.ARCHIVE_ART.get()) return false;
        return readyNetwork(true);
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
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false;
        if (SharedYouTubeSettings.ARCHIVE_WIFI_ONLY.get()) {
            boolean wifiOrEth = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    || (ethernet && caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
            // Allow VPN-over-WiFi (e.g. Mihomo TUN) where Android may drop NET_CAPABILITY_NOT_METERED.
            boolean unmeteredOrVpn = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
            if (!wifiOrEth || !unmeteredOrVpn) return false;
        }
        return new StatFs(c.getFilesDir().getPath()).getAvailableBytes() > 500L * 1024 * 1024;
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
        if (!isValidJpeg(image)) throw new IOException();
        return image;
    }
}
