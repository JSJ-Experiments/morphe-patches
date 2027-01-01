package app.morphe.extension.shared.archive;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.preference.Preference;
import android.text.format.DateUtils;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.DateFormat;
import java.util.Date;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.patches.AppCheckPatch;
import app.morphe.extension.shared.settings.preference.AbstractPreferenceFragment;

import static app.morphe.extension.shared.StringRef.str;

@SuppressWarnings({"deprecation", "unused"})
public final class ArchivePreference extends Preference {
    public ArchivePreference(Context context, AttributeSet attrs) {
        super(context, attrs);
        setPersistent(false);
    }

    @Override
    protected void onClick() {
        switch (getKey()) {
            case "morphe_archive_dashboard" -> showDashboard();
            case "morphe_archive_export" -> {
                AbstractPreferenceFragment fragment = AbstractPreferenceFragment.instance.get();
                if (fragment != null && fragment.isAdded()) {
                    fragment.pickFolderActivity(tree -> ListeningArchive.execute(true, db -> {
                        db.export(Utils.getContext(), tree);
                        ListeningArchive.notifyUser(true);
                    }));
                }
            }
            case "morphe_archive_clear" -> new AlertDialog.Builder(getContext())
                    .setTitle(getTitle()).setMessage(getSummary())
                    .setPositiveButton(android.R.string.ok, (d, i) -> ListeningArchive.clear())
                    .setNegativeButton(android.R.string.cancel, null).show();
            case "morphe_archive_recent" -> search();
        }
    }

    private void showDashboard() {
        ListeningArchive.execute(true, db -> {
            Context appCtx = Utils.getContext();
            AudioSegmentStore audioStore = StreamAudioCapture.getStore();
            db.recordDailySampleIfNeeded(appCtx, audioStore);
            StorageMetrics.Snapshot snapshot = db.collectStorageSnapshot(appCtx, audioStore);
            String report = StorageMetrics.formatDashboard(snapshot);
            Utils.runOnMainThread(() -> {
                if (getPreferenceManager() == null) return;
                try {
                    Context uiCtx = getContext();
                    int pad = (int) (16 * uiCtx.getResources().getDisplayMetrics().density);
                    TextView text = new TextView(uiCtx);
                    text.setTypeface(Typeface.MONOSPACE);
                    text.setTextSize(12.5f);
                    text.setText(report);
                    text.setTextIsSelectable(true);
                    text.setPadding(pad, pad, pad, pad);

                    ScrollView scroll = new ScrollView(uiCtx);
                    scroll.addView(text);

                    new AlertDialog.Builder(uiCtx)
                            .setTitle(getTitle())
                            .setView(scroll)
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton(str("morphe_archive_refresh"), (d, i) -> showDashboard())
                            .show();
                } catch (RuntimeException ex) {
                    ListeningArchive.notifyUser(false);
                }
            });
        });
    }

    private void search() {
        EditText query = new EditText(getContext());
        query.setSingleLine(true);
        query.setHint(getSummary());
        new AlertDialog.Builder(getContext()).setTitle(getTitle()).setView(query)
                .setPositiveButton(android.R.string.search_go, (d, i) -> results(query.getText().toString().trim()))
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    private void results(String query) {
        ListeningArchive.execute(true, db -> {
            var items = db.recent(query);
            String[] labels = new String[items.size()];
            BitmapDrawable[] covers = new BitmapDrawable[items.size()];
            DateFormat date = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 4;
            for (int i = 0; i < items.size(); i++) {
                var item = items.get(i);
                labels[i] = item.label() + "\n" + date.format(new Date(item.lastSeen()))
                        + "  ·  " + DateUtils.formatElapsedTime(item.playedMs() / 1000);
                byte[] jpeg = item.thumbnail();
                if (jpeg != null) {
                    var bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, options);
                    if (bitmap != null) covers[i] = new BitmapDrawable(getContext().getResources(), bitmap);
                }
            }
            Utils.runOnMainThread(() -> {
                if (getPreferenceManager() == null) return;
                try {
                    AlertDialog.Builder dialog = new AlertDialog.Builder(getContext()).setTitle(getTitle());
                    if (items.isEmpty()) dialog.setMessage(str("morphe_archive_empty"));
                    else dialog.setAdapter(new ArrayAdapter<String>(getContext(), android.R.layout.simple_list_item_1, labels) {
                        @Override public View getView(int index, View view, ViewGroup parent) {
                            TextView row = (TextView) super.getView(index, view, parent);
                            row.setSingleLine(false);
                            row.setMaxLines(3);
                            row.setCompoundDrawablesRelativeWithIntrinsicBounds(covers[index], null, null, null);
                            row.setCompoundDrawablePadding(16);
                            return row;
                        }
                    }, (d, i) -> open(items.get(i).id()));
                    dialog.setNegativeButton(android.R.string.cancel, null).show();
                } catch (RuntimeException ex) {
                    ListeningArchive.notifyUser(false);
                }
            });
        });
    }

    private void open(String id) {
        try {
            Context context = getContext();
            String host = AppCheckPatch.IS_YOUTUBE_MUSIC ? "music.youtube.com" : "www.youtube.com";
            context.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://" + host + "/watch?v=" + id))
                    .setPackage(context.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException ex) {
            ListeningArchive.notifyUser(false);
        }
    }
}
