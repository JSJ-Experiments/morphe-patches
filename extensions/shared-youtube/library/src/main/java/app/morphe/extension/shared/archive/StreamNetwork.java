package app.morphe.extension.shared.archive;

import android.annotation.SuppressLint;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.net.wifi.WifiInfo;
import android.telephony.TelephonyManager;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import app.morphe.extension.shared.Utils;

/** Default network, not proof of the route taken by a particular socket. No SSID, IP or network IDs. */
final class StreamNetwork extends ConnectivityManager.NetworkCallback {
    private static volatile Snapshot current;
    private static StreamNetwork registered;
    private final ConnectivityManager manager;
    private volatile boolean active = true;

    private StreamNetwork(ConnectivityManager manager) {
        super();
        this.manager = manager;
    }

    @androidx.annotation.RequiresApi(31)
    private StreamNetwork(ConnectivityManager manager, int flags) {
        super(flags);
        this.manager = manager;
    }

    private boolean assetNetwork;
    private Network previous;
    private final Object registration = new Object();
    private int changes;

    record Snapshot(String transport, boolean vpn, boolean metered, int down, int up, int signal, int changes, Object registration,
                    String cellular, String ssid, String bssid, int linkMbps) {
        JSONObject json() throws JSONException {
            JSONObject out = new JSONObject().put("transport", transport).put("vpn", vpn).put("metered", metered);
            if (down > 0) out.put("estimated_down_kbps", down);
            if (up > 0) out.put("estimated_up_kbps", up);
            if ("wifi".equals(transport) && signal < 0 && signal >= -127) out.put("wifi_rssi_dbm", signal);
            if (linkMbps > 0) out.put("wifi_link_kbps", linkMbps * 1000L);
            if (ssid != null && SharedYouTubeSettings.ARCHIVE_NETWORK_NAMES.get()) out.put("ssid", ssid);
            if (bssid != null && SharedYouTubeSettings.ARCHIVE_LOCATION.get()) out.put("bssid", bssid);
            if (cellular != null) out.put("cellular", cellular);
            return out;
        }
    }

    @Nullable static Snapshot snapshot() { return current; }

    /** Called only by the sampler worker, never by the network read hook. */
    @SuppressLint("MissingPermission")
    static synchronized void register() {
        if (registered != null) return;
        try {
            ConnectivityManager manager = Utils.getContext().getSystemService(ConnectivityManager.class);
            if (manager == null) return;
            StreamNetwork observer = Build.VERSION.SDK_INT >= 31
                    ? new StreamNetwork(manager, FLAG_INCLUDE_LOCATION_INFO)
                    : new StreamNetwork(manager);
            manager.registerDefaultNetworkCallback(observer);
            registered = observer;
        } catch (RuntimeException ignored) {
            // No extra permissions or fallback network requests.
        }
    }

    static synchronized void unregister() {
        StreamNetwork observer = registered;
        if (observer == null) return;
        registered = null;
        synchronized (observer) {
            observer.active = false;
            current = null;
        }
        try {
            observer.manager.unregisterNetworkCallback(observer);
        } catch (RuntimeException ignored) { }
    }

    @SuppressLint("MissingPermission")
    @Override public synchronized void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (!active) return;
        boolean ready=caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        if (ready && !assetNetwork) TextArchive.reconnected();
        assetNetwork=ready;
        if (!StreamAudioCapture.isEnabled()) {
            current = null;
            previous = null;
            return;
        }
        if (!network.equals(previous)) changes++;
        previous = network;
        String transport = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? "wifi"
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? "cellular"
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? "ethernet" : "other";
        String cellular = null, ssid = null, bssid = null;
        int link = 0;
        if ("wifi".equals(transport)) {
            if (Build.VERSION.SDK_INT >= 29 && caps.getTransportInfo() instanceof WifiInfo info) {
                link = info.getLinkSpeed();
            }
            if (SharedYouTubeSettings.ARCHIVE_NETWORK_NAMES.get()) {
                String name = SyncPolicy.readCurrentWifiSsid(Utils.getContext(), caps);
                if (name != null) {
                    name = SyncPolicy.stripQuotes(name);
                    if (!name.isEmpty() && !"<unknown ssid>".equalsIgnoreCase(name)) ssid = name;
                }
            }
            if (SharedYouTubeSettings.ARCHIVE_LOCATION.get()) {
                bssid = SyncPolicy.readCurrentWifiBssid(Utils.getContext(), caps);
            }
        } else if ("cellular".equals(transport)) {
            try {
                TelephonyManager phone = Utils.getContext().getSystemService(TelephonyManager.class);
                if (phone != null) cellular = switch (phone.getDataNetworkType()) {
                    case TelephonyManager.NETWORK_TYPE_NR -> "5g";
                    case TelephonyManager.NETWORK_TYPE_LTE -> "lte";
                    default -> null;
                };
            } catch (RuntimeException ignored) { } // No new phone permissions.
        }
        current = new Snapshot(transport, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                caps.getLinkDownstreamBandwidthKbps(), caps.getLinkUpstreamBandwidthKbps(),
                Build.VERSION.SDK_INT >= 29 ? caps.getSignalStrength() : Integer.MIN_VALUE, changes, registration, cellular, ssid, bssid, link);
    }

    @Override public synchronized void onLost(Network network) {
        if (!active) return;
        assetNetwork=false;
        if (network.equals(previous)) {
            current = null;
            previous = null;
        }
    }
}
