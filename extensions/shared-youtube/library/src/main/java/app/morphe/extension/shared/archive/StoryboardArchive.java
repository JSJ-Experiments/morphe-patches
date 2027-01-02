package app.morphe.extension.shared.archive;

import android.database.sqlite.SQLiteDatabase;
import android.os.StatFs;

import org.json.JSONObject;
import java.security.MessageDigest;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.settings.SharedYouTubeSettings;

/** Receives only immutable, already fetched JPEGs. No URL or network capability. */
public final class StoryboardArchive {
    private static final int MAX_BYTES=768*1024; // Keep each row below Android's CursorWindow limit.
    private static final int QUOTA=12*1024*1024;

    static void init(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS storyboards(account TEXT,video TEXT,ts INTEGER,"+
                "digest TEXT,layout TEXT,jpeg BLOB,PRIMARY KEY(account,video,digest,layout))");
    }

    public static ListeningArchive.Guard begin() {
        try {
            var guard=ListeningArchive.guard();
            return guard.valid() && SharedYouTubeSettings.ARCHIVE_ART.get()?guard:null;
        } catch (RuntimeException | LinkageError ignored) { return null; }
    }

    static boolean valid(int level,int sheet,int width,int height,int frames,int columns,int rows,
                         int interval,long duration,byte[] jpeg) {
        return level>=0 && level<32 && sheet>=0 && width>0 && width<=4096 && height>0 && height<=4096
                && frames>0 && frames<=1000000 && columns>0 && columns<=100 && rows>0 && rows<=100
                && (long)sheet*columns*rows<frames && interval>=0 && duration>=0 && (interval>0 || duration>0)
                && jpeg!=null && jpeg.length>=4 && jpeg.length<=MAX_BYTES && jpeg[0]==-1 && jpeg[1]==-40
                && jpeg[jpeg.length-2]==-1 && jpeg[jpeg.length-1]==-39;
    }

    /** Called on the scrub worker. Bound both outstanding sheets and staging bytes. */
    public static void loaded(ListeningArchive.Guard guard,String video,int level,int sheet,int width,int height,
                              int frames,int columns,int rows,int interval,long duration,byte[] jpeg) {
        try {
            if (guard==null || !guard.valid() || !AudioSegmentStore.isSafeVideoId(video)
                    || !SharedYouTubeSettings.ARCHIVE_ART.get()
                    || !valid(level,sheet,width,height,frames,columns,rows,interval,duration,jpeg)
                    || new StatFs(Utils.getContext().getFilesDir().getPath()).getAvailableBytes()<500L*1024*1024) return;
            long stamp=System.currentTimeMillis();
            String digest=AudioSegmentStore.hex(MessageDigest.getInstance("SHA-256").digest(jpeg));
            String layout=new org.json.JSONArray().put(level).put(sheet).put(width).put(height).put(frames)
                    .put(columns).put(rows).put(interval).put(duration).toString();
            // The existing scrub worker may wait, never the UI or playback thread.
            ListeningArchive.queryBlocking(store->{
                String account=ListeningArchive.historyAccount();
                if (!guard.valid() || account.isEmpty() || !SharedYouTubeSettings.ARCHIVE_ART.get()
                        || store.forgotten(stamp,1)) return false;
                SQLiteDatabase db=store.textDatabase();
                try (var c=db.rawQuery("SELECT COALESCE(sum(length(jpeg)),0),count(*) FROM storyboards",null)) {
                    if (!c.moveToFirst() || c.getLong(0)+jpeg.length>QUOTA || c.getLong(1)>=128) {
                        ListeningArchive.dropped.incrementAndGet();
                        return false;
                    }
                }
                db.execSQL("INSERT OR IGNORE INTO storyboards VALUES(?,?,?,?,?,?)",
                        new Object[]{account,video,stamp,digest,layout,jpeg});
                ArchiveOffloadClient.scheduleAutoOffload();
                return true;
            });
        } catch (Exception | LinkageError ignored) { ListeningArchive.dropped.incrementAndGet(); }
    }

    record Pending(long row,String digest,JSONObject header,byte[] jpeg) {}

    static Pending next(ArchiveStore store) throws Exception {
        try (var c=store.textDatabase().rawQuery("SELECT rowid,account,video,ts,digest,layout,jpeg FROM storyboards ORDER BY rowid LIMIT 1",null)) {
            if (!c.moveToFirst()) return null;
            JSONObject header=new JSONObject().put("account",c.getString(1)).put("video",c.getString(2))
                    .put("ts",c.getLong(3)).put("digest",c.getString(4)).put("layout",new org.json.JSONArray(c.getString(5)));
            return new Pending(c.getLong(0),c.getString(4),header,c.getBlob(6));
        }
    }
}
