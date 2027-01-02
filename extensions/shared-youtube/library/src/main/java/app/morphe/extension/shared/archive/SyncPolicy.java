package app.morphe.extension.shared.archive;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import androidx.annotation.Nullable;


import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/**
 * Evaluates configurable device rules before automatic server offload & settings sync.
 */
final class SyncPolicy {
    private SyncPolicy() {
    }

    static boolean isServerConfigured() {
        return isValidServerUrl(getServerUrl()) && (!getServerToken().isEmpty() || hasEnrollSecret());
    }

    static boolean hasEnrollSecret() {
        String s = ArchiveDefaults.getDefaultEnrollSecret();
        return s != null && !s.trim().isEmpty();
    }

    static String getEnrollSecret() {
        String s = ArchiveDefaults.getDefaultEnrollSecret();
        return s == null ? "" : s.trim();
    }

    static String getServerUrl() {
        String raw = SharedYouTubeSettings.ARCHIVE_SERVER_URL.get();
        if (raw == null || raw.trim().isEmpty()) {
            raw = ArchiveDefaults.getDefaultServerUrl();
        }
        if (raw == null) return "";
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    /**
     * Derives a stable device identifier from Android's signing-key-scoped {@code ANDROID_ID}.
     * Survives clearing app data and reinstalls whenever the APK keeps the same signing key,
     * and stays consistent across YouTube and YouTube Music on the same device.
     */
    @SuppressLint("HardwareIds")
    static String getStableDeviceId() {
        String raw = null;
        try {
            Context ctx = Utils.getContext();
            if (ctx != null) {
                raw = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ANDROID_ID);
            }
        } catch (RuntimeException ignored) {
        }
        if (raw == null || raw.trim().isEmpty()) {
            raw = Build.BRAND + ":" + Build.MODEL + ":" + Build.FINGERPRINT;
        }
        return formatStableDeviceId(raw);
    }

    static String formatStableDeviceId(String rawSeed) {
        try {
            String hex = SettingsSync.sha256Hex("morphe-archive:" + rawSeed);
            return "and_" + hex.substring(0, 16);
        } catch (Exception ex) {
            return "and_" + Integer.toHexString(rawSeed.hashCode());
        }
    }

    static String getServerToken() {
        String raw = SharedYouTubeSettings.ARCHIVE_SERVER_TOKEN.get();
        return raw == null ? "" : raw.trim();
    }

    static String getDeviceName() {
        String custom = SharedYouTubeSettings.ARCHIVE_DEVICE_NAME.get();
        if (custom != null && !custom.trim().isEmpty()) {
            return custom.trim();
        }
        String model = Build.MODEL;
        return model != null && !model.isEmpty() ? model : "Android";
    }

    static boolean isValidServerUrl(@Nullable String url) {
        if (url == null || url.isEmpty()) return false;
        return url.length() > 10 && (url.regionMatches(true, 0, "https://", 0, 8)
                || url.regionMatches(true, 0, "http://", 0, 7));
    }

    static boolean isSsidAllowed(@Nullable String currentSsid, @Nullable String allowlistCsv) {
        if (allowlistCsv == null || allowlistCsv.trim().isEmpty()) {
            return true;
        }
        if (currentSsid == null || currentSsid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(currentSsid)) {
            return false;
        }
        String clean = stripQuotes(currentSsid);
        for (String token : allowlistCsv.split(",")) {
            String candidate = token.trim();
            if (!candidate.isEmpty() && candidate.equalsIgnoreCase(clean)) {
                return true;
            }
        }
        return false;
    }

    static boolean isAutoOffloadAllowed(
            boolean offloadEnabled,
            boolean serverConfigured,
            boolean incognito,
            boolean chargingOnly,
            boolean charging,
            int batteryPct,
            int minBatteryPct,
            boolean wifiOnly,
            boolean unmeteredWifi,
            boolean networkConnected,
            boolean ssidAllowed,
            boolean idleOnly,
            boolean deviceIdleOrScreenOff
    ) {
        if (!offloadEnabled || !serverConfigured || incognito || !networkConnected) {
            return false;
        }
        if (!Artwork.allowed(chargingOnly, charging, batteryPct, minBatteryPct)) {
            return false;
        }
        if (wifiOnly && (!unmeteredWifi || !ssidAllowed)) {
            return false;
        }
        return !idleOnly || deviceIdleOrScreenOff;
    }

    static boolean canOffloadNow(boolean manual) {
        if (!isServerConfigured() || AuthUtils.isIncognito()) {
            return false;
        }
        Context c = Utils.getContext();
        if (c == null) return false;

        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        NetworkCapabilities caps = cm.getNetworkCapabilities(cm.getActiveNetwork());
        boolean connected = caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        if (manual) {
            return connected;
        }

        boolean unmeteredWifi = connected
                && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);

        String ssidAllowlist = SharedYouTubeSettings.ARCHIVE_WIFI_SSIDS.get();
        boolean ssidAllowed = true;
        if (unmeteredWifi && ssidAllowlist != null && !ssidAllowlist.trim().isEmpty()) {
            ssidAllowed = isSsidAllowed(readCurrentWifiSsid(c, caps), ssidAllowlist);
        }

        BatteryManager bm = c.getSystemService(BatteryManager.class);
        boolean charging = bm != null && bm.isCharging();
        int battery = bm == null ? 0 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);

        PowerManager pm = c.getSystemService(PowerManager.class);
        boolean idleOrScreenOff = pm != null && (!pm.isInteractive() || pm.isDeviceIdleMode());

        return isAutoOffloadAllowed(
                SharedYouTubeSettings.ARCHIVE_OFFLOAD_ENABLED.get(),
                true,
                false,
                SharedYouTubeSettings.ARCHIVE_CHARGING.get(),
                charging,
                battery,
                SharedYouTubeSettings.ARCHIVE_MIN_BATTERY.get(),
                SharedYouTubeSettings.ARCHIVE_WIFI_ONLY.get(),
                unmeteredWifi,
                connected,
                ssidAllowed,
                SharedYouTubeSettings.ARCHIVE_IDLE_ONLY.get(),
                idleOrScreenOff
        );
    }

    @Nullable
    static String readCurrentWifiSsid(Context context, @Nullable NetworkCapabilities caps) {
        try {
            if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && caps.getTransportInfo() instanceof WifiInfo info) {
                String ssid = info.getSSID();
                if (ssid != null && !ssid.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(ssid)) {
                    return ssid;
                }
            }
            WifiManager wm = context.getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) return info.getSSID();
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    @Nullable
    static String readCurrentWifiBssid(Context context, @Nullable NetworkCapabilities caps) {
        try {
            if (caps != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && caps.getTransportInfo() instanceof WifiInfo info) {
                String bssid = PassiveLocation.cleanBssid(info.getBSSID());
                if (bssid != null) return bssid;
            }
            WifiManager wm = context.getApplicationContext().getSystemService(WifiManager.class);
            if (wm != null) {
                @SuppressWarnings("deprecation")
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) return PassiveLocation.cleanBssid(info.getBSSID());
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    static String stripQuotes(String ssid) {
        if (ssid.length() >= 2 && ssid.startsWith("\"") && ssid.endsWith("\"")) {
            return ssid.substring(1, ssid.length() - 1);
        }
        return ssid;
    }
}
