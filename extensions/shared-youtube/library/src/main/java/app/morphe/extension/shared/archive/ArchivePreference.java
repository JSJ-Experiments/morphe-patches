package app.morphe.extension.shared.archive;

import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.preference.Preference;
import android.text.format.DateUtils;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.SimpleTimeZone;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.patches.AppCheckPatch;
import app.morphe.extension.shared.settings.preference.AbstractPreferenceFragment;

import static app.morphe.extension.shared.StringRef.str;

@SuppressWarnings({"deprecation", "unused"})
public final class ArchivePreference extends Preference {
    public ArchivePreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        ListeningArchive.activate();
        setPersistent(false);
    }

    @Override
    protected void onClick() {
        switch (getKey()) {
            case "morphe_archive_dashboard" -> showHtmlDashboard();
            case "morphe_archive_sync_now" -> triggerManualSync(null);
            case "morphe_archive_export" -> triggerExportZip();
            case "morphe_archive_clear" -> new AlertDialog.Builder(getContext())
                    .setTitle(getTitle()).setMessage(getSummary())
                    .setPositiveButton(android.R.string.ok, (d, i) -> ListeningArchive.clear())
                    .setNegativeButton(android.R.string.cancel, null).show();
            case "morphe_archive_recent" -> search();
        }
    }

    private void triggerExportZip() {
        AbstractPreferenceFragment fragment = AbstractPreferenceFragment.instance.get();
        if (fragment != null && fragment.isAdded()) {
            fragment.pickFolderActivity(tree -> ListeningArchive.execute(true, db -> {
                db.export(Utils.getContext(), tree);
                ListeningArchive.notifyUser(true);
            }));
        }
    }

    private void triggerManualSync(ArchiveOffloadClient.Callback callback) {
        if (!SyncPolicy.isServerConfigured()) {
            String msg = str("morphe_archive_sync_not_configured");
            Utils.runOnMainThread(() -> Utils.showToastShort(msg));
            if (callback != null) callback.onComplete(false, msg);
            return;
        }
        Utils.runOnMainThread(() -> Utils.showToastShort(str("morphe_archive_sync_started")));
        ArchiveOffloadClient.triggerManualOffload((ok, msg) -> {
            Utils.runOnMainThread(() -> Utils.showToastShort(msg));
            if (callback != null) callback.onComplete(ok, msg);
        });
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void showHtmlDashboard() {
        Context uiCtx = getContext();
        try {
            Dialog dialog = new Dialog(uiCtx, android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
            WebView webView = new WebView(uiCtx);
            WebSettings ws = webView.getSettings();
            ws.setJavaScriptEnabled(true);
            ws.setAllowFileAccess(false);
            ws.setAllowContentAccess(false);
            ws.setDomStorageEnabled(false);
            ws.setBlockNetworkLoads(true);

            final boolean[] pageLoaded = {false};
            final String[] pendingJson = {null};

            Runnable pushMetrics = () -> ListeningArchive.execute(false, db -> {
                Context appCtx = Utils.getContext();
                AudioSegmentStore audioStore = StreamAudioCapture.getStore();
                db.recordDailySampleIfNeeded(appCtx, audioStore);
                StorageMetrics.Snapshot snap = db.collectStorageSnapshot(appCtx, audioStore);
                JSONObject json = StorageMetrics.toDashboardJson(
                        snap,
                        Utils.getApplicationName(),
                        ListeningArchive.currentAccountId(),
                        SyncPolicy.isServerConfigured(),
                        db.getLastSyncStatus()
                );
                String payload = json.toString();
                Utils.runOnMainThread(() -> {
                    if (!dialog.isShowing()) return;
                    pendingJson[0] = payload;
                    if (pageLoaded[0]) {
                        webView.evaluateJavascript(
                                "window.renderDashboard(" + JSONObject.quote(payload) + ");", null);
                    }
                });
            });

            webView.addJavascriptInterface(new Object() {
                @JavascriptInterface
                public void close() {
                    Utils.runOnMainThread(dialog::dismiss);
                }

                @JavascriptInterface
                public void refresh() {
                    pushMetrics.run();
                }

                @JavascriptInterface
                public void offloadNow() {
                    triggerManualSync((ok, msg) -> Utils.runOnMainThread(() -> {
                        if (!dialog.isShowing()) return;
                        webView.evaluateJavascript(
                                "window.setStatusBanner(" + JSONObject.quote(msg) + "," + (!ok) + ");", null);
                        pushMetrics.run();
                    }));
                }

                @JavascriptInterface
                public void exportZip() {
                    Utils.runOnMainThread(() -> {
                        dialog.dismiss();
                        triggerExportZip();
                    });
                }
            }, "ArchiveBridge");

            webView.setWebViewClient(new WebViewClient() {
                @Override
                public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                    return true; // Fully offline local page; block all navigation.
                }

                @Override
                public void onPageFinished(WebView view, String url) {
                    pageLoaded[0] = true;
                    if (pendingJson[0] != null) {
                        view.evaluateJavascript(
                                "window.renderDashboard(" + JSONObject.quote(pendingJson[0]) + ");", null);
                    }
                }
            });

            dialog.setContentView(webView, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            dialog.setOnDismissListener(d -> {
                webView.removeJavascriptInterface("ArchiveBridge");
                webView.destroy();
            });
            dialog.show();
            webView.loadDataWithBaseURL("https://morphe-archive.local/",
                    StorageDashboardHtml.HTML, "text/html", "UTF-8", null);
            ArchiveOffloadClient.bootstrapOnLaunch();
            pushMetrics.run();
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "WebView dashboard unavailable, falling back to text dialog: " + ex.getMessage());
            showTextDashboardFallback();
        }
    }

    private void showTextDashboardFallback() {
        ListeningArchive.execute(true, db -> {
            Context appCtx = Utils.getContext();
            AudioSegmentStore audioStore = StreamAudioCapture.getStore();
            db.recordDailySampleIfNeeded(appCtx, audioStore);
            String report = StorageMetrics.formatDashboard(db.collectStorageSnapshot(appCtx, audioStore));
            Utils.runOnMainThread(() -> {
                if (getPreferenceManager() == null) return;
                new AlertDialog.Builder(getContext())
                        .setTitle(getTitle())
                        .setMessage(report)
                        .setPositiveButton(android.R.string.ok, null)
                        .show();
            });
        });
    }

    private void search() {
        EditText query = new EditText(getContext());
        query.setSingleLine(true);
        query.setHint(getSummary());
        new AlertDialog.Builder(getContext()).setTitle(getTitle()).setView(query)
                .setPositiveButton(android.R.string.search_go, (d, i) -> results(query.getText().toString().trim(), 0))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private static boolean sameProfile(Object epoch, String account) {
        return epoch == AuthUtils.getAccountEpoch() && account.equals(ListeningArchive.historyAccount());
    }

    private void results(String query, long anchor) {
        if (AuthUtils.isIncognito()) return;
        Object epoch = AuthUtils.getAccountEpoch();
        ListeningArchive.execute(true, db -> {
            String account = ListeningArchive.historyAccount();
            var items = db.timeline(account, query, anchor);
            String[] labels = new String[items.size()];
            BitmapDrawable[] covers = new BitmapDrawable[items.size()];
            DateFormat date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 4;
            var decoded = new HashMap<String, BitmapDrawable>();
            Date time = new Date(0);
            int previousOffset = Integer.MIN_VALUE;
            for (int i = 0; i < items.size(); i++) {
                var item = items.get(i);
                int offset = item.offset() == null ? 0 : item.offset();
                if (previousOffset != offset) {
                    date.setTimeZone(new SimpleTimeZone(offset * 60000, "recorded"));
                    previousOffset = offset;
                }
                time.setTime(item.started());
                labels[i] = (anchor == item.seq() ? "▶ " : "") + item.label() + "\n"
                        + date.format(time)
                        + " · " + DateUtils.formatElapsedTime(item.listened() / 1000)
                        + (item.offset() == null ? " UTC · " + str("morphe_archive_legacy") : "");
                if (!item.ranges().isEmpty()) {
                    labels[i] += "\n" + rangeLabel(item.ranges().get(0))
                            + (item.ranges().size() > 1 ? " …" : "");
                }
                if (anchor == 0) continue;
                if (!decoded.containsKey(item.id())) {
                    byte[] jpeg = db.cover(item.id());
                    var bitmap = jpeg == null ? null : BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
                    decoded.put(item.id(), bitmap == null ? null : new BitmapDrawable(getContext().getResources(), bitmap));
                }
                covers[i] = decoded.get(item.id());
            }
            Utils.runOnMainThread(() -> {
                if (getPreferenceManager() == null || !sameProfile(epoch, account)) return;
                try {
                    AlertDialog.Builder dialog = new AlertDialog.Builder(getContext()).setTitle(anchor == 0
                            ? getTitle() : str("morphe_archive_around") + " · " + android.os.Build.MODEL
                            + " · " + (AppCheckPatch.IS_YOUTUBE_MUSIC ? "YouTube Music" : "YouTube"));
                    if (items.isEmpty()) dialog.setMessage(str("morphe_archive_empty"));
                    else dialog.setAdapter(new ArrayAdapter<String>(getContext(), android.R.layout.simple_list_item_1, labels) {
                        @Override public View getView(int index, View view, ViewGroup parent) {
                            TextView row = (TextView) super.getView(index, view, parent);
                            row.setSingleLine(false);
                            row.setMaxLines(5);
                            row.setCompoundDrawablesRelativeWithIntrinsicBounds(covers[index], null, null, null);
                            row.setCompoundDrawablePadding(16);
                            return row;
                        }
                    }, (d, i) -> {
                        if (!sameProfile(epoch, account)) return;
                        var item = items.get(i);
                        if (anchor == 0 && item.seq() > 0) results(query, item.seq());
                        else chooseRange(item, epoch, account);
                    });
                    dialog.setNegativeButton(android.R.string.cancel, null).show();
                } catch (RuntimeException ex) {
                    ListeningArchive.notifyUser(false);
                }
            });
        });
    }

    private static String rangeLabel(long[] range) {
        return DateUtils.formatElapsedTime(range[0] / 1000) + " – "
                + DateUtils.formatElapsedTime(range[1] / 1000);
    }

    private void chooseRange(ArchiveStore.Item item, Object epoch, String account) {
        var ranges = item.ranges();
        if (ranges.isEmpty()) return;
        if (ranges.size() == 1) {
            open(item.id(), ranges.get(0)[0]);
            return;
        }
        String[] labels = new String[Math.min(12, ranges.size())];
        for (int i = 0; i < labels.length; i++) labels[i] = rangeLabel(ranges.get(i));
        if (ranges.size() > labels.length) labels[labels.length - 1] += " …";
        new AlertDialog.Builder(getContext()).setTitle(item.label())
                .setItems(labels, (d, i) -> {
                    if (sameProfile(epoch, account)) open(item.id(), ranges.get(i)[0]);
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void open(String id, long position) {
        try {
            Context context = getContext();
            String host = AppCheckPatch.IS_YOUTUBE_MUSIC ? "music.youtube.com" : "www.youtube.com";
            context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://" + host + "/watch?v=" + Uri.encode(id) + "&t=" + position / 1000 + "s"))
                    .setPackage(context.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ex) {
            ListeningArchive.notifyUser(false);
        }
    }
}
