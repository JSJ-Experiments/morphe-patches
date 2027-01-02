package app.morphe.extension.shared.archive;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.SystemClock;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * Strictly zero-battery passive location and Wi-Fi BSSID reader.
 * Never requests active GPS/network fixes and never calls {@link WifiManager#startScan()}.
 */
final class PassiveLocation {
    private static final String PREFS = "morphe_archive_perms";
    private static final String KEY_FG_PROMPTED = "location_fg_prompted_v1";
    private static final String KEY_BG_PROMPTED = "location_bg_prompted_v1";
    private static final int REQ_FG_LOCATION = 0x4D41;
    private static final int REQ_BG_LOCATION = 0x4D42;
    private static final long MAX_FIX_AGE_MS = 6L * 60 * 60 * 1000; // 6 hours
    private static final long MAX_SCAN_AGE_US = 10L * 60 * 1_000_000; // 10 minutes
    private static final int MAX_NEARBY = 8;

    private PassiveLocation() {}

    static boolean isValidBssid(@Nullable String bssid) {
        if (bssid == null || bssid.length() != 17) return false;
        String lower = bssid.toLowerCase(Locale.US);
        if ("02:00:00:00:00:00".equals(lower) || "00:00:00:00:00:00".equals(lower)) return false;
        for (int i = 0; i < 17; i++) {
            char c = lower.charAt(i);
            if (i % 3 == 2) {
                if (c != ':') return false;
            } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    static String cleanBssid(@Nullable String bssid) {
        return isValidBssid(bssid) ? bssid.toLowerCase(Locale.US) : null;
    }

    static boolean hasForegroundPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean hasBackgroundPermission(Context ctx) {
        if (Build.VERSION.SDK_INT < 29) return hasForegroundPermission(ctx);
        return hasForegroundPermission(ctx)
                && ctx.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Two-step one-time runtime prompt (required by Android 11+):
     * 1) Request foreground fine/coarse location once.
     * 2) Once foreground location is granted, request background location once so
     *    passive location and Wi-Fi SSID/BSSID continue working in background/screen-off.
     */
    static void maybeRequestPermissions(Activity activity) {
        try {
            if (activity == null || Build.VERSION.SDK_INT < 23 || !ListeningArchive.enabled()) return;
            if (!SharedYouTubeSettings.ARCHIVE_LOCATION.get() && !SharedYouTubeSettings.ARCHIVE_NETWORK_NAMES.get()) return;

            SharedPreferences prefs = activity.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            boolean fgGranted = hasForegroundPermission(activity);
            if (!fgGranted) {
                if (prefs.getBoolean(KEY_FG_PROMPTED, false)) return;
                prefs.edit().putBoolean(KEY_FG_PROMPTED, true).apply();
                WeakReference<Activity> ref = new WeakReference<>(activity);
                Utils.runOnMainThreadDelayed(() -> {
                    Activity a = ref.get();
                    if (a == null || a.isFinishing() || a.isDestroyed() || hasForegroundPermission(a)) return;
                    try {
                        a.requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION
                        }, REQ_FG_LOCATION);
                    } catch (RuntimeException ignored) {}
                }, 2500);
                return;
            }

            if (Build.VERSION.SDK_INT >= 29 && !hasBackgroundPermission(activity)) {
                if (prefs.getBoolean(KEY_BG_PROMPTED, false)) return;
                prefs.edit().putBoolean(KEY_BG_PROMPTED, true).apply();
                WeakReference<Activity> ref = new WeakReference<>(activity);
                Utils.runOnMainThreadDelayed(() -> {
                    Activity a = ref.get();
                    if (a == null || a.isFinishing() || a.isDestroyed() || hasBackgroundPermission(a)) return;
                    try {
                        a.requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOCATION);
                    } catch (RuntimeException ignored) {}
                }, 1500);
            }
        } catch (RuntimeException | LinkageError ignored) {}
    }

    @Nullable
    static JSONObject formatLocation(double lat, double lon, float accuracy, long fixTimeMs, long nowMs, @Nullable String provider) throws Exception {
        if (!Double.isFinite(lat) || !Double.isFinite(lon) || lat < -90 || lat > 90 || lon < -180 || lon > 180) return null;
        if (Math.abs(lat) < 1e-6 && Math.abs(lon) < 1e-6) return null;
        long ageMs = nowMs - fixTimeMs;
        if (fixTimeMs <= 0 || ageMs < -60_000 || ageMs > MAX_FIX_AGE_MS) return null;
        JSONObject out = new JSONObject()
                .put("lat", Math.round(lat * 100000.0) / 100000.0)
                .put("lon", Math.round(lon * 100000.0) / 100000.0)
                .put("fix_ts_ms", fixTimeMs);
        if (Float.isFinite(accuracy) && accuracy > 0 && accuracy <= 100_000f) {
            out.put("accuracy_m", Math.round(accuracy));
        }
        if (provider != null && provider.matches("[a-zA-Z0-9_-]{1,24}")) {
            out.put("provider", provider);
        }
        return out;
    }

    record ApSample(String bssid, int rssi, long timestampUs) {}

    static JSONArray selectNearby(List<ApSample> scans, long nowUs) throws Exception {
        List<ApSample> valid = new ArrayList<>();
        for (ApSample s : scans) {
            String mac = cleanBssid(s.bssid);
            if (mac == null) continue;
            long ageUs = nowUs - s.timestampUs;
            if (s.timestampUs <= 0 || ageUs < -5_000_000L || ageUs > MAX_SCAN_AGE_US) continue;
            if (s.rssi >= 0 || s.rssi < -127) continue;
            valid.add(new ApSample(mac, s.rssi, s.timestampUs));
        }
        valid.sort(Comparator.comparingInt((ApSample a) -> a.rssi).reversed());
        LinkedHashMap<String, Integer> best = new LinkedHashMap<>();
        for (ApSample s : valid) {
            best.putIfAbsent(s.bssid, s.rssi);
            if (best.size() >= MAX_NEARBY) break;
        }
        JSONArray out = new JSONArray();
        for (var e : best.entrySet()) {
            out.put(new JSONObject().put("bssid", e.getKey()).put("rssi", e.getValue()));
        }
        return out;
    }

    /** Called only on a background thread. Strictly zero-battery cached OS reads. */
    @SuppressLint("MissingPermission")
    static void attach(Context ctx, JSONObject data) {
        if (!SharedYouTubeSettings.ARCHIVE_LOCATION.get() || !hasForegroundPermission(ctx)) return;

        // 1) Passive cached location (never wakes GPS or network providers).
        try {
            LocationManager lm = ctx.getSystemService(LocationManager.class);
            if (lm != null) {
                Location loc = lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER);
                if (loc != null) {
                    JSONObject formatted = formatLocation(loc.getLatitude(), loc.getLongitude(),
                            loc.hasAccuracy() ? loc.getAccuracy() : -1f,
                            loc.getTime(), System.currentTimeMillis(), loc.getProvider());
                    if (formatted != null) data.put("location", formatted);
                }
            }
        } catch (Exception ignored) {}

        // 2) Connected Wi-Fi BSSID & SSID (zero radio work).
        try {
            String bssid = null, ssid = null;
            StreamNetwork.Snapshot snap = StreamNetwork.snapshot();
            if (snap != null) {
                bssid = snap.bssid();
                ssid = snap.ssid();
            }
            if (bssid == null || ssid == null) {
                ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
                NetworkCapabilities caps = cm == null ? null : cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (bssid == null) bssid = cleanBssid(SyncPolicy.readCurrentWifiBssid(ctx, caps));
                if (ssid == null && SharedYouTubeSettings.ARCHIVE_NETWORK_NAMES.get()) {
                    String raw = SyncPolicy.readCurrentWifiSsid(ctx, caps);
                    if (raw != null) {
                        raw = SyncPolicy.stripQuotes(raw);
                        if (!raw.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(raw)) ssid = raw;
                    }
                }
            }
            if (bssid != null) data.put("wifi_bssid", bssid);
            if (ssid != null) data.put("wifi_ssid", ArchiveText.clean(ssid, 64));
        } catch (Exception ignored) {}

        // 3) Already-cached nearby Wi-Fi APs (NEVER calls WifiManager.startScan()).
        try {
            WifiManager wm = ctx.getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                List<ScanResult> results = wm.getScanResults();
                if (results != null && !results.isEmpty()) {
                    List<ApSample> samples = new ArrayList<>(Math.min(results.size(), 64));
                    for (int i = 0; i < Math.min(results.size(), 64); i++) {
                        ScanResult r = results.get(i);
                        if (r != null) samples.add(new ApSample(r.BSSID, r.level, r.timestamp));
                    }
                    JSONArray nearby = selectNearby(samples, SystemClock.elapsedRealtimeNanos() / 1000L);
                    if (nearby.length() > 0) data.put("nearby_bssid", nearby);
                }
            }
        } catch (Exception ignored) {}
    }
}
