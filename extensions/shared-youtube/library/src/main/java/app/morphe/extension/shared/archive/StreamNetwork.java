package app.morphe.extension.shared.archive;

import android.annotation.SuppressLint;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;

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

    private StreamNetwork(ConnectivityManager manager) { this.manager = manager; }

    private Network previous;
    private final Object registration = new Object();
    private int changes;

    record Snapshot(String transport, boolean vpn, boolean metered, int down, int up, int signal, int changes, Object registration) {
        JSONObject json() throws JSONException {
            JSONObject out = new JSONObject().put("transport", transport).put("vpn", vpn).put("metered", metered);
            if (down > 0) out.put("estimated_down_kbps", down);
            if (up > 0) out.put("estimated_up_kbps", up);
            if ("wifi".equals(transport) && signal < 0 && signal >= -127) out.put("wifi_rssi_dbm", signal);
            return out;
        }
    }

    @Nullable static Snapshot snapshot() { return current; }

    /** Called only by the sampler worker, never by the network read hook. */
    @SuppressLint("MissingPermission")
    static void register() {
        if (registered != null) return;
        try {
            ConnectivityManager manager = Utils.getContext().getSystemService(ConnectivityManager.class);
            if (manager == null) return;
            StreamNetwork observer = new StreamNetwork(manager);
            manager.registerDefaultNetworkCallback(observer);
            registered = observer;
        } catch (RuntimeException ignored) {
            // No extra permissions or fallback network requests.
        }
    }

    static void unregister() {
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

    @Override public synchronized void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (!active) return;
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
        current = new Snapshot(transport, caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                caps.getLinkDownstreamBandwidthKbps(), caps.getLinkUpstreamBandwidthKbps(),
                Build.VERSION.SDK_INT >= 29 ? caps.getSignalStrength() : Integer.MIN_VALUE, changes, registration);
    }

    @Override public synchronized void onLost(Network network) {
        if (!active) return;
        if (network.equals(previous)) {
            current = null;
            previous = null;
        }
    }
}
