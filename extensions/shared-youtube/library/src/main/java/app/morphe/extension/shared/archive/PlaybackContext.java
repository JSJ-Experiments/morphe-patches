package app.morphe.extension.shared.archive;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;

/** Never request audio focus, enumerate paired devices or change routing. */
final class PlaybackContext {
    private static final AtomicBoolean pending = new AtomicBoolean();
    private static volatile long nextSample;
    private static String previousVideo = "", previousState = "";
    private static Object previousProfile, previousAccount;
    private static long previousGeneration = -1, foregroundGeneration = -1;
    private static long foregroundStart = -1;
    private static Object foregroundProfile, foregroundOwner;
    private static volatile String surface = "unknown";
    private static volatile boolean changedOutput;

    static void register(Context app) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                changedOutput=true;
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    ListeningArchive.playbackSignal("audio_becoming_noisy", "{}");
                }
            }
        };
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        // Broadcasts only invalidate the sample. Never trust device/volume extras.
        filter.addAction("android.media.VOLUME_CHANGED_ACTION");
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(receiver,filter);
        try {
            AudioManager audio=app.getSystemService(AudioManager.class);
            if (audio!=null) audio.registerAudioDeviceCallback(new android.media.AudioDeviceCallback() {
                @Override public void onAudioDevicesAdded(AudioDeviceInfo[] devices) { changedOutput=true; }
                @Override public void onAudioDevicesRemoved(AudioDeviceInfo[] devices) { changedOutput=true; }
            },new android.os.Handler(android.os.Looper.getMainLooper()));
        } catch (RuntimeException ignored) {}
    }

    static void surface(String value) {
        if (!value.equals(surface)) nextSample=0;
        surface = value;
    }

    // Lifecycle callbacks run on the main thread. Discard intervals spanning an owner change.
    static void foreground(boolean entered) {
        long now = SystemClock.elapsedRealtime();
        Object profile = ListeningArchive.profileEpoch(), owner = AuthUtils.getAccountEpoch();
        if (!entered && foregroundStart >= 0 && profile == foregroundProfile && owner == foregroundOwner
                && foregroundGeneration == ListeningArchive.currentGeneration() && ListeningArchive.enabled()) {
            ListeningArchive.recordEvent("foreground_interval", null,
                    "{\"elapsed_ms\":" + (now-foregroundStart) + "}");
        }
        nextSample=0;
        foregroundStart = entered && ListeningArchive.enabled() ? now : -1;
        foregroundGeneration = ListeningArchive.currentGeneration();
        foregroundProfile = profile;
        foregroundOwner = owner;
    }

    static void tick(String video, boolean foreground, long now, boolean changed) {
        if (!changed && now < nextSample && (!changedOutput || now < nextSample-29000)) return;
        if (!pending.compareAndSet(false,true)) return;
        changedOutput=false;
        nextSample = now + 30000;
        Object profile = ListeningArchive.profileEpoch(), owner = AuthUtils.getAccountEpoch();
        long generation = ListeningArchive.currentGeneration();
        String view = foreground ? surface : "background";
        Utils.runOnBackgroundThread(() -> {
            try {
                if (!ListeningArchive.enabled()) return;
                String value = sample(Utils.getContext(),view).toString();
                if (profile != ListeningArchive.profileEpoch() || owner != AuthUtils.getAccountEpoch()
                        || generation != ListeningArchive.currentGeneration() || !ListeningArchive.enabled()) return;
                if (!changed && previousGeneration==generation && profile == previousProfile && owner == previousAccount
                        && video.equals(previousVideo) && value.equals(previousState)) return;
                ListeningArchive.recordEvent(new ListeningArchive.Guard(owner,profile,generation),"playback_context",video,value);
                previousGeneration = generation;
                previousVideo = video;
                previousState = value;
                previousProfile = profile;
                previousAccount = owner;
            } catch (Exception | LinkageError ignored) {
                // Optional platform information should never affect playback.
            } finally {
                pending.set(false);
            }
        });
    }

    static int percent(int current,int max) {
        return max <= 0 ? -1 : Math.min(100, Math.max(0, Math.round(100f*current/max)));
    }

    private static JSONObject sample(Context ctx, String view) throws Exception {
        Configuration config = ctx.getResources().getConfiguration();
        JSONObject data = new JSONObject().put("surface",view).put("orientation",config.orientation)
                .put("night",config.uiMode & Configuration.UI_MODE_NIGHT_MASK)
                .put("offset_min",TimeZone.getDefault().getOffset(System.currentTimeMillis())/60000);
        PowerManager power = ctx.getSystemService(PowerManager.class);
        if (power != null) {
            data.put("interactive",power.isInteractive()).put("power_save",power.isPowerSaveMode());
            if (Build.VERSION.SDK_INT >= 29) data.put("thermal",power.getCurrentThermalStatus());
        }
        Intent info = ctx.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (info != null) {
            int level = info.getIntExtra(BatteryManager.EXTRA_LEVEL,-1);
            int scale = info.getIntExtra(BatteryManager.EXTRA_SCALE,-1);
            if (level>=0 && scale>0) data.put("battery_pct",percent(level,scale));
            if (info.hasExtra(BatteryManager.EXTRA_PLUGGED))
                data.put("plugged",info.getIntExtra(BatteryManager.EXTRA_PLUGGED,0));
        }
        NotificationManager notifications = ctx.getSystemService(NotificationManager.class);
        if (notifications != null) data.put("interruption_filter",notifications.getCurrentInterruptionFilter());
        PassiveLocation.attach(ctx,data);
        AudioManager audio = ctx.getSystemService(AudioManager.class);
        if (audio == null) return data;
        int v = audio.getStreamVolume(AudioManager.STREAM_MUSIC), max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        data.put("volume",v).put("volume_max",max).put("muted",audio.isStreamMute(AudioManager.STREAM_MUSIC));
        if (max>0) data.put("volume_pct",percent(v,max));
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                AudioAttributes attr = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
                JSONArray routes = new JSONArray();
                for (AudioDeviceInfo device : audio.getAudioDevicesForAttributes(attr)) {
                    JSONObject route = new JSONObject().put("type",device.getType());
                    if (app.morphe.extension.shared.settings.SharedYouTubeSettings.ARCHIVE_OUTPUT_NAMES.get()
                            && device.getProductName()!=null)
                        route.put("name",ArchiveText.clean(device.getProductName().toString(),96));
                    routes.put(route);
                }
                data.put("media_routes",routes);
            } catch (RuntimeException ignored) {}
            try { data.put("spatial_enabled",audio.getSpatializer().isEnabled()); }
            catch (RuntimeException ignored) {}
        }
        return data;
    }
}
