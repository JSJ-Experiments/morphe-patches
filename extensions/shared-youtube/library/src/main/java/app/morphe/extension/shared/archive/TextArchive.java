package app.morphe.extension.shared.archive;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

import app.morphe.extension.shared.Utils;
import app.morphe.extension.shared.innertube.utils.AuthUtils;
import app.morphe.extension.shared.requests.Requester;

/** Played items only. SQLite access is serialized on the archive executor, HTTP is not. */
public final class TextArchive {
    private static final AtomicBoolean busy = new AtomicBoolean();
    private static long next;
    private static volatile Choice manual;
    // A player response often precedes the first confirmed range. Hold only
    // allowlisted fields in memory until that play is actually observed.
    private record Early(Scope scope,String video,long time,String metadata,
                         ArchiveText.Track track,List<ArchiveText.Cue> cues) {}
    private static final java.util.ArrayDeque<Early> early=new java.util.ArrayDeque<>();

    static void passive(ArchiveStore store,Scope scope,String video,String metadata,
                        ArchiveText.Track track,List<ArchiveText.Cue> cues) throws Exception {
        if (!scope.valid()) return;
        Early item=new Early(scope,video,System.currentTimeMillis(),metadata,track,cues);
        if (exists(store,scope,video)) {
            storeEarly(store,item);
        } else {
            if (early.size()>=6) early.removeFirst();
            early.addLast(item);
        }
    }

    private static void storeEarly(ArchiveStore store,Early e) throws Exception {
        if (e.track!=null) saveCues(store,e.scope,e.video,e.track,e.cues,e.track.id().startsWith("lyrics:")?"lyrics":"player");
        else store.recordEvent(e.time,"video_metadata",e.video,e.metadata,e.scope.account);
    }

    static void drain(ArchiveStore store,String account,String video) throws Exception {
        var it=early.iterator();
        while (it.hasNext()) {
            var e=it.next();
            if (!e.scope.valid() || System.currentTimeMillis()-e.time>120000) it.remove();
            else if (e.video.equals(video) && e.scope.account.equals(account) && exists(store,e.scope,video)) {
                it.remove();
                storeEarly(store,e);
            }
        }
    }

    public interface TimedLines {
        int count();
        long start(int i);
        long end(int i);
        String text(int i);
    }

    /** Passively collect already-displayed synchronized text; never fetch lyrics. */
    public static void lyrics(String video,String provider,TimedLines lines) {
        if (!ListeningArchive.enabled() || !AudioSegmentStore.isSafeVideoId(video)
                || lines.count()==0 || lines.count()>5000) return;
        Object owner=AuthUtils.getAccountEpoch(), profile=ListeningArchive.profileEpoch();
        long version=ListeningArchive.currentGeneration();
        ListeningArchive.execute(false,store->{
            Scope scope=new Scope(ListeningArchive.historyAccount(),owner,profile,version);
            if (!scope.valid()) return;
            var cues=new java.util.ArrayList<ArchiveText.Cue>();
            for (int i=0;i<lines.count();i++) {
                long a=lines.start(i),b=lines.end(i);
                if (a>=0 && !lines.text(i).isEmpty())
                    cues.add(new ArchiveText.Cue(a,b>a?b-a:-1,ArchiveText.clean(lines.text(i),1500)));
            }
            String source=provider!=null && provider.matches("[a-zA-Z0-9 _-]{1,40}")?provider:"unknown";
            passive(store,scope,video,null,new ArchiveText.Track("lyrics:"+source,"und",false,"",false),cues);
        });
    }

    private record Choice(String video,String id,Object owner,Object profile) {}
    record Scope(String account,Object owner,Object profile,long generation) {
        boolean valid() {
            return ListeningArchive.enabled() && owner==AuthUtils.getAccountEpoch()
                    && profile!=null && profile==ListeningArchive.profileEpoch()
                    && generation==ListeningArchive.currentGeneration();
        }
    }
    private record Job(String video,int attempts,String state,long observed) {}

    public static void selected(String video,String id) {
        if (ListeningArchive.enabled() && id!=null && id.matches("[a-zA-Z0-9_.:-]{1,128}"))
            manual=new Choice(video,id,AuthUtils.getAccountEpoch(),ListeningArchive.profileEpoch());
    }

    static void clearPending() {
        early.clear();
        manual=null;
        next=0;
    }

    static void init(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS text_jobs(account TEXT,video TEXT,observed INTEGER,"+
                "attempts INTEGER DEFAULT 0,retry INTEGER DEFAULT 0,state TEXT DEFAULT 'pending',"+
                "last_metadata TEXT DEFAULT '',PRIMARY KEY(account,video))");
        db.execSQL("CREATE TABLE IF NOT EXISTS caption_retry(account TEXT,video TEXT,step INTEGER,"+
                "PRIMARY KEY(account,video))");
        db.execSQL("CREATE INDEX IF NOT EXISTS text_pending ON text_jobs(account,retry,observed)");
        db.execSQL("CREATE TABLE IF NOT EXISTS cues(account TEXT,video TEXT,track TEXT,lang TEXT,"+
                "start INTEGER,duration INTEGER,body TEXT,ts INTEGER,PRIMARY KEY(account,video,track,start,body))");
    }

    static void observed(ArchiveStore store,String account,String video,long time,String title,String artist,long duration) {
        if (account.isEmpty()) return;
        SQLiteDatabase db=store.textDatabase();
        db.execSQL("INSERT OR IGNORE INTO text_jobs(account,video,observed) VALUES(?,?,?)",new Object[]{account,video,time});
        db.execSQL("UPDATE text_jobs SET observed=max(observed,?) WHERE account=? AND video=?",new Object[]{time,account,video});
        try {
            JSONObject metadata=new JSONObject().put("source","playback");
            if (!title.isEmpty()) metadata.put("title",title);
            if (!artist.isEmpty()) metadata.put("author",artist);
            if (duration>0) metadata.put("duration_ms",duration);
            String body=metadata.toString();
            try (Cursor c=db.rawQuery("SELECT last_metadata FROM text_jobs WHERE account=? AND video=?",new String[]{account,video})) {
                if (c.moveToFirst() && !body.equals(c.getString(0))) {
                    store.recordEvent(time,"video_metadata",video,body,account);
                    db.execSQL("UPDATE text_jobs SET last_metadata=? WHERE account=? AND video=?",new Object[]{body,account,video});
                }
            }
        } catch (Exception ignored) {}
    }

    static void schedule(ArchiveStore store,String account) {
        long now=SystemClock.elapsedRealtime();
        if (busy.get() || now<next || account.isEmpty() || !ListeningArchive.enabled()) return;
        next=now+15000;
        Scope scope=new Scope(account,AuthUtils.getAccountEpoch(),ListeningArchive.profileEpoch(),ListeningArchive.currentGeneration());
        if (!scope.valid() || !account.equals(ListeningArchive.historyAccount()) || !Artwork.assetReady()) return;
        Job job;
        try (Cursor c=store.textDatabase().rawQuery("SELECT video,attempts,state,observed FROM text_jobs WHERE account=? AND retry<=? "+
                "AND state!='failed' AND (state='pending' OR observed>retry-86400000) ORDER BY observed DESC LIMIT 1",new String[]{account,Long.toString(System.currentTimeMillis())})) {
            if (!c.moveToFirst()) return;
            job=new Job(c.getString(0),c.getInt(1),c.getString(2),c.getLong(3));
        }
        store.textDatabase().execSQL("UPDATE text_jobs SET retry=? WHERE account=? AND video=?",
                new Object[]{System.currentTimeMillis()+120000,account,job.video});
        if (!busy.compareAndSet(false,true)) return;
        Utils.runOnBackgroundThread(()->{
            try { fetch(scope,job); }
            catch (Exception ignored) {
                if (scope.valid()) ListeningArchive.execute(false,db->{
                    if (scope.valid()) update(db,scope,job,job.state,Math.min(8,job.attempts+1),
                            Math.min(86400000L,60000L<<Math.min(10,job.attempts)));
                });
            } finally {
                busy.set(false);
                if (scope.valid()) Utils.runOnMainThreadDelayed(()->{
                    if (scope.valid()) ListeningArchive.execute(false,db->schedule(db,account));
                },16000);
            }
        });
    }

    private static void update(ArchiveStore store,Scope scope,Job job,String state,int tries,long delay) {
        store.textDatabase().execSQL("UPDATE text_jobs SET state=?,attempts=?,retry=? WHERE account=? AND video=?",
                new Object[]{state,tries,System.currentTimeMillis()+delay,scope.account,job.video});
    }

    static boolean exists(ArchiveStore store,Scope scope,String video) {
        if (!scope.valid()) return false;
        try (Cursor c=store.textDatabase().rawQuery("SELECT 1 FROM text_jobs WHERE account=? AND video=?",
                new String[]{scope.account,video})) { return c.moveToFirst(); }
    }

    static boolean saveCues(ArchiveStore store,Scope scope,String video,ArchiveText.Track track,
                            List<ArchiveText.Cue> cues,String source) throws Exception {
        if (cues.isEmpty() || !exists(store,scope,video)) return false;
        SQLiteDatabase db=store.textDatabase();
        long time=System.currentTimeMillis();
        db.beginTransaction();
        try {
            JSONArray rows=new JSONArray();
            int chars=0;
            try (var insert=db.compileStatement("INSERT OR IGNORE INTO cues VALUES(?,?,?,?,?,?,?,?)")) {
                for (ArchiveText.Cue cue:cues) {
                    insert.bindString(1,scope.account);
                    insert.bindString(2,video);
                    insert.bindString(3,track.id());
                    insert.bindString(4,track.language());
                    insert.bindLong(5,cue.start());
                    insert.bindLong(6,cue.duration());
                    insert.bindString(7,cue.text());
                    insert.bindLong(8,time);
                    if (insert.executeInsert()==-1) continue;
                    JSONArray line=new JSONArray().put(cue.start()).put(cue.duration()).put(cue.text());
                    int n=line.toString().length()+1;
                if (chars+n>3500 && rows.length()>0) {
                    emit(store,scope,video,track,rows,source,time);
                    rows=new JSONArray();
                    chars=0;
                }
                chars+=n;
                rows.put(line);
                }
            }
            if (rows.length()>0) emit(store,scope,video,track,rows,source,time);
            if (!scope.valid()) return false;
            if ("background".equals(source)) db.execSQL("UPDATE text_jobs SET state='saved',attempts=0,retry=? WHERE account=? AND video=?",
                    new Object[]{time+86400000L,scope.account,video});
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
            if (scope.valid()) ArchiveOffloadClient.scheduleAutoOffload();
        }
    }

    private static void emit(ArchiveStore store,Scope scope,String video,ArchiveText.Track track,JSONArray rows,
                             String source,long time) throws Exception {
        store.recordEvent(time,"caption_cues",video,new JSONObject().put("track",track.id())
                .put("language",track.language()).put("automatic",track.automatic())
                .put("source",source).put("cues",rows).toString(),scope.account);
    }

    private static void fetch(Scope scope,Job job) throws Exception {
        if (!scope.valid() || !Artwork.assetReady()) return;
        String video=job.video;
        JSONObject body=new JSONObject().put("videoId",video).put("context",new JSONObject()
                .put("client",new JSONObject().put("clientName","ANDROID").put("clientVersion","20.10.38")));
        JSONObject player=request("https://www.youtube.com/youtubei/v1/player?prettyPrint=false",body);
        JSONObject metadata=ArchiveText.metadata(player,video);
        if (metadata.length()==0 || player.optJSONObject("videoDetails")==null) throw new IOException();
        metadata.put("source","player");
        long observed=System.currentTimeMillis();
        if (!ListeningArchive.queryBlocking(store->{
            if (!exists(store,scope,video)) return false;
            store.recordEvent(observed,"video_metadata",video,metadata.toString(),scope.account);
            return true;
        })) return;
        Choice chosen=manual;
        String pick=chosen!=null && video.equals(chosen.video) && scope.owner==chosen.owner && scope.profile==chosen.profile?chosen.id:"";
        var tracks=ArchiveText.tracks(player,video,pick);
        if ("saved".equals(job.state) || tracks.isEmpty()) {
            ListeningArchive.execute(false,store->{
                if (scope.valid()) update(store,scope,job,"saved".equals(job.state)?"saved":"unavailable",0,86400000L);
            });
            return;
        }
        int round=ListeningArchive.queryBlocking(store->{
            try (Cursor c=store.textDatabase().rawQuery("SELECT step FROM caption_retry WHERE account=? AND video=?",
                    new String[]{scope.account,video})) { return c.moveToFirst()?c.getInt(0):0; }
        });
        int tried=0;
        boolean remaining=false;
        for (int i=round*4; i<tracks.size(); i++) {
            var track=tracks.get(i);
            if (!scope.valid()) return;
            if (i>=(round+1)*4) { remaining=true; break; }
            boolean saved=ListeningArchive.queryBlocking(store->{
                try (Cursor c=store.textDatabase().rawQuery("SELECT 1 FROM cues WHERE account=? AND video=? AND track=? LIMIT 1",
                        new String[]{scope.account,video,track.id()})) { return c.moveToFirst(); }
            });
            if (saved) continue;
            tried++;
            if (!scope.valid() || !Artwork.assetReady()) return;
            List<ArchiveText.Cue> cues;
            try { cues=ArchiveText.cues(request(track.url(),null)); }
            catch (Exception ignored) { continue; }
            if (cues.isEmpty()) continue;
            ListeningArchive.queryBlocking(store->saveCues(store,scope,video,track,cues,"background"));
            return;
        }
        if (!scope.valid() || !Artwork.assetReady()) return;
        boolean more=remaining;
        boolean covered=tried==0 && round==0 && !remaining;
        boolean exhausted=!remaining && job.attempts>=2;
        ListeningArchive.execute(false,store->{
            if (!exists(store,scope,video)) return;
            store.textDatabase().execSQL("INSERT OR REPLACE INTO caption_retry VALUES(?,?,?)",
                    new Object[]{scope.account,video,more?round+1:0});
            update(store,scope,job,covered?"saved":exhausted?"failed":"pending",more?job.attempts:job.attempts+1,
                    covered?86400000L:60000L<<Math.min(job.attempts,6));
            if (!covered && exhausted) Utils.runOnMainThread(()->{
                if (scope.valid()) Utils.showToastShort("Archive: subtitles could not be saved.");
            });
        });
    }

    private static JSONObject request(String url,JSONObject body) throws Exception {
        HttpURLConnection connection=Requester.openConnection(url);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(8000);
            connection.setRequestProperty("User-Agent","com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip");
            if (body!=null) {
                connection.setRequestMethod("POST");
                connection.setRequestProperty("Content-Type","application/json");
                connection.setRequestProperty("X-YouTube-Client-Name","3");
                connection.setRequestProperty("X-YouTube-Client-Version","20.10.38");
                connection.setDoOutput(true);
                Requester.writeBody(connection,body.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (connection.getResponseCode()!=200 || connection.getContentLengthLong()>1024*1024) throw new IOException();
            try (var raw=connection.getInputStream();
                 var in="gzip".equalsIgnoreCase(connection.getContentEncoding())?new GZIPInputStream(raw):raw;
                 var out=new ByteArrayOutputStream()) {
                byte[] buffer=new byte[8192];
                for (int n;(n=in.read(buffer))!=-1;) {
                    if (out.size()+n>1024*1024) throw new IOException();
                    out.write(buffer,0,n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally { connection.disconnect(); }
    }
}
