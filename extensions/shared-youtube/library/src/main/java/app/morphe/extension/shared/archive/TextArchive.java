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
    private record Job(String video,int attempts,boolean captions,int metadataAttempts,boolean metadata,
                       boolean advertised) {}
    private static long wakeAt=Long.MAX_VALUE;
    private static long lastToast=-60000;

    static void advertised(ArchiveStore store,String account,String video) {
        store.textDatabase().execSQL("UPDATE text_jobs SET advertised=1,state='pending',retry=0,attempts=0 "+
                "WHERE account=? AND video=? AND (state='unavailable' OR (state='failed' AND advertised=0))",
                new Object[]{account,video});
        schedule(store,account);
    }

    static void reconnected() {
        if (ListeningArchive.enabled()) ListeningArchive.execute(false,store->schedule(store,ListeningArchive.historyAccount()));
    }

    public static void selected(String video,String id) {
        if (ListeningArchive.enabled() && id!=null && id.matches("[a-zA-Z0-9_.:-]{1,128}"))
            manual=new Choice(video,id,AuthUtils.getAccountEpoch(),ListeningArchive.profileEpoch());
    }

    static void clearPending() {
        PlayerObservation.clear();
        early.clear();
        manual=null;
        next=0;
        wakeAt=Long.MAX_VALUE;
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
        db.execSQL("CREATE INDEX IF NOT EXISTS cues_recent ON cues(account,ts DESC,start)");
    }

    static void observed(ArchiveStore store,String account,String video,long time,String title,String artist,long duration) {
        if (account.isEmpty()) return;
        SQLiteDatabase db=store.textDatabase();
        db.execSQL("INSERT OR IGNORE INTO text_jobs(account,video,observed) VALUES(?,?,?)",new Object[]{account,video,time});
        db.execSQL("UPDATE text_jobs SET observed=max(observed,?) WHERE account=? AND video=?",new Object[]{time,account,video});
        db.execSQL("UPDATE text_jobs SET metadata_state='pending',metadata_attempts=0,metadata_retry=0 "+
                "WHERE account=? AND video=? AND metadata_state!='pending' AND metadata_retry<=?",
                new Object[]{account,video,time});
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

    // A single delayed wakeup, independent of subsequent plays. No polling when offline.
    private static void wake(long delay) {
        long due=SystemClock.elapsedRealtime()+Math.max(1000,delay);
        if (due>=wakeAt) return;
        wakeAt=due;
        Utils.runOnMainThreadDelayed(()->ListeningArchive.execute(false,store->{
            if (wakeAt!=due) return;
            wakeAt=Long.MAX_VALUE;
            if (ListeningArchive.enabled()) schedule(store,ListeningArchive.historyAccount());
        }),Math.max(1000,delay));
    }

    static void schedule(ArchiveStore store,String account) {
        long now=SystemClock.elapsedRealtime();
        if (busy.get() || account.isEmpty() || !ListeningArchive.enabled()) return;
        if (now<next) { wake(next-now); return; }
        Scope scope=new Scope(account,AuthUtils.getAccountEpoch(),ListeningArchive.profileEpoch(),ListeningArchive.currentGeneration());
        if (!scope.valid() || !account.equals(ListeningArchive.historyAccount())) return;
        long time=System.currentTimeMillis();
        Job job;
        try (Cursor c=store.textDatabase().rawQuery("SELECT video,attempts,state,retry,metadata_attempts,metadata_state,"+
                "metadata_retry,advertised FROM text_jobs WHERE account=? AND ((state='pending' AND retry<=?) "+
                "OR (metadata_state='pending' AND metadata_retry<=?)) ORDER BY observed DESC LIMIT 1",
                new String[]{account,Long.toString(time),Long.toString(time)})) {
            if (!c.moveToFirst()) {
                try (Cursor future=store.textDatabase().rawQuery("SELECT min(due) FROM ("+
                        "SELECT min(retry) due FROM text_jobs WHERE account=? AND state='pending' UNION ALL "+
                        "SELECT min(metadata_retry) FROM text_jobs WHERE account=? AND metadata_state='pending')",
                        new String[]{account,account})) {
                    if (future.moveToFirst() && !future.isNull(0)) wake(future.getLong(0)-time);
                }
                return;
            }
            job=new Job(c.getString(0),c.getInt(1),"pending".equals(c.getString(2)) && c.getLong(3)<=time,
                    c.getInt(4),"pending".equals(c.getString(5)) && c.getLong(6)<=time,c.getInt(7)!=0);
        }
        if (!Artwork.assetReady()) {
            // Register independently of the audio archive: CC may be the only enabled asset.
            StreamNetwork.register();
            return;
        }
        if (!busy.compareAndSet(false,true)) return;
        next=now+15000;
        Utils.runOnBackgroundThread(()->{
            try { fetch(scope,job); }
            catch (Exception ignored) {
                // Local failure (e.g. DB timeout). A queued successful transaction must win.
                if (scope.valid()) ListeningArchive.execute(false,db->{
                    if (!exists(db,scope,job.video)) return;
                    if (job.metadata) outcome(db,scope,job,false,"pending","local",0);
                    if (job.captions) outcome(db,scope,job,true,"pending","local",0);
                });
            } finally {
                busy.set(false);
                ListeningArchive.execute(false,db->wake(16000));
            }
        });
    }

    private static void outcome(ArchiveStore store,Scope scope,Job job,boolean captions,
                                String state,String reason,int step) throws Exception {
        if (!exists(store,scope,job.video)) return;
        int tries=captions?job.attempts:job.metadataAttempts;
        if ("pending".equals(state) && step==0 && ++tries>=(captions?3:5)) state="failed";
        long now=System.currentTimeMillis();
        long delay="pending".equals(state)?(step>0?16000L:60000L<<Math.min(tries-1,6)):86400000L;
        SQLiteDatabase db=store.textDatabase();
        String col=captions?"":"metadata_";
        try (var update=db.compileStatement("UPDATE text_jobs SET "+col+"state=?,"+col+"attempts=?,"+col+
                "retry=? WHERE account=? AND video=? AND "+col+"state='pending'")) {
            update.bindString(1,state);
            update.bindLong(2,tries);
            update.bindLong(3,now+delay);
            update.bindString(4,scope.account);
            update.bindString(5,job.video);
            if (update.executeUpdateDelete()==0) return;
        }
        if (captions) db.execSQL("INSERT OR REPLACE INTO caption_retry VALUES(?,?,?)",
                new Object[]{scope.account,job.video,step});
        status(store,scope,job.video,captions,state,reason,now);
        if (captions && "failed".equals(state) && (job.advertised || reason.startsWith("track_"))
                && SystemClock.elapsedRealtime()-lastToast>=60000) {
            lastToast=SystemClock.elapsedRealtime();
            Utils.runOnMainThread(()->{
                if (scope.valid()) Utils.showToastShort(app.morphe.extension.shared.StringRef.str("morphe_archive_caption_failed"));
            });
        }
    }

    private static void status(ArchiveStore store,Scope scope,String video,boolean captions,
                               String state,String reason,long now) throws Exception {
        store.recordEvent(now,"text_status",video,new JSONObject().put("asset",captions?"subtitles":"metadata")
                .put("state",state).put("reason",reason).toString(),scope.account);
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
            if (!source.equals("lyrics")) {
                db.execSQL("UPDATE text_jobs SET state='saved',attempts=0,retry=? WHERE account=? AND video=?",
                        new Object[]{time+86400000L,scope.account,video});
                if (rows.length()>0) status(store,scope,video,true,"saved",source,time);
            }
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

    static List<ArchiveText.Track> prioritize(List<ArchiveText.Track> nativeTracks,
                                               List<ArchiveText.Track> fallback,String manual) {
        var merged=new java.util.LinkedHashMap<String,ArchiveText.Track>();
        for (var t:nativeTracks) merged.putIfAbsent(t.id(),t);
        for (var t:fallback) {
            var existing=merged.putIfAbsent(t.id(),t);
            if (existing!=null && t.selected() && !existing.selected())
                merged.put(t.id(),new ArchiveText.Track(existing.id(),existing.language(),existing.automatic(),existing.url(),true));
        }
        var ordered=new java.util.ArrayList<>(merged.values());
        ordered.sort(java.util.Comparator.comparingInt(t->ArchiveText.rank(t,manual)));
        return ordered;
    }

    private static void fetch(Scope scope,Job job) throws Exception {
        if (!scope.valid() || !Artwork.assetReady()) return;
        String video=job.video;
        List<ArchiveText.Track> fallback=List.of();
        boolean catalogKnown=false;
        String reason="catalog_unavailable";
        if (job.metadata || (job.captions && PlayerObservation.get(video).isEmpty())) {
            try {
                JSONObject body=new JSONObject().put("videoId",video).put("context",new JSONObject()
                        .put("client",new JSONObject().put("clientName","ANDROID").put("clientVersion","20.10.38")));
                JSONObject player=request("https://www.youtube.com/youtubei/v1/player?prettyPrint=false"+
                        "&fields=videoDetails,microformat.playerMicroformatRenderer,captions,playabilityStatus(status,reason),playerConfig.audioConfig",body);
                JSONObject metadata=ArchiveText.metadata(player,video);
                if (player.optJSONObject("videoDetails")==null && metadata.has("availability")
                        && !"available".equals(metadata.getString("availability"))) {
                    String restricted=metadata.put("source","player").toString();
                    ListeningArchive.execute(false,store->{
                        if (exists(store,scope,video)) store.recordEvent(System.currentTimeMillis(),
                                "video_metadata",video,restricted,scope.account);
                    });
                }
                if (metadata.length()==0 || player.optJSONObject("videoDetails")==null) throw new Failure(missingDetails(player));
                metadata.put("source","player");
                long observed=System.currentTimeMillis();
                if (!ListeningArchive.queryBlocking(store->{
                    if (!exists(store,scope,video)) return false;
                    store.recordEvent(observed,"video_metadata",video,metadata.toString(),scope.account);
                    if (job.metadata) outcome(store,scope,job,false,"saved","player",0);
                    return true;
                })) return;
                fallback=ArchiveText.tracks(player,video,"");
                catalogKnown=true;
            } catch (Exception ex) {
                reason=diagnostic(ex);
                String failure=reason;
                if (job.metadata && scope.valid() && Artwork.assetReady()) {
                    // Anonymous enrichment cannot solve sign-in or confirmation gates.
                    // Keep native snapshots and handle advertised captions independently.
                    String state=switch (failure) {
                        case "login_required","confirmation_required","unplayable" -> "unavailable";
                        default -> "pending";
                    };
                    ListeningArchive.execute(false,store->outcome(store,scope,job,false,state,failure,0));
                }
            }
        }
        if (!job.captions || !scope.valid() || !Artwork.assetReady()) return;
        Choice chosen=manual;
        String pick=chosen!=null && video.equals(chosen.video) && scope.owner==chosen.owner && scope.profile==chosen.profile?chosen.id:"";
        var tracks=prioritize(PlayerObservation.get(video),fallback,pick);
        if (tracks.isEmpty()) {
            boolean unavailable=catalogKnown && !job.advertised;
            String failure=unavailable?"no_tracks":reason;
            ListeningArchive.execute(false,store->outcome(store,scope,job,true,unavailable?"unavailable":"pending",failure,0));
            return;
        }
        int round=ListeningArchive.queryBlocking(store->{
            if (!exists(store,scope,video)) return -1;
            store.textDatabase().execSQL("UPDATE text_jobs SET advertised=1 WHERE account=? AND video=?",
                    new Object[]{scope.account,video});
            try (Cursor c=store.textDatabase().rawQuery("SELECT step FROM caption_retry WHERE account=? AND video=?",
                    new String[]{scope.account,video})) { return c.moveToFirst()?c.getInt(0):0; }
        });
        if (round<0) return;
        String failed="track_empty";
        int end=Math.min(tracks.size(),(round+1)*4);
        for (int i=round*4;i<end;i++) {
            var track=tracks.get(i);
            if (!scope.valid() || !Artwork.assetReady()) return;
            if (!ListeningArchive.queryBlocking(store->{
                if (!exists(store,scope,video)) return false;
                try (Cursor c=store.textDatabase().rawQuery("SELECT 1 FROM text_jobs WHERE account=? AND video=? AND state='pending'",
                        new String[]{scope.account,video})) { return c.moveToFirst(); }
            })) return;
            List<ArchiveText.Cue> cues;
            try { cues=ArchiveText.cues(request(track.url(),null)); }
            catch (Exception ex) { failed="track_"+diagnostic(ex); continue; }
            if (cues.isEmpty()) continue;
            ListeningArchive.queryBlocking(store->saveCues(store,scope,video,track,cues,"background"));
            return;
        }
        if (!scope.valid() || !Artwork.assetReady()) return;
        String failure=failed;
        int step=end<tracks.size()?round+1:0;
        ListeningArchive.execute(false,store->outcome(store,scope,job,true,"pending",failure,step));
    }

    private static final class Failure extends IOException {
        Failure(String code) { super(code); }
    }

    static String missingDetails(JSONObject player) {
        JSONObject status=player.optJSONObject("playabilityStatus");
        if (status==null) return "no_details";
        return switch(status.optString("status")) {
            case "LOGIN_REQUIRED" -> "login_required";
            case "UNPLAYABLE" -> "unplayable";
            case "AGE_CHECK_REQUIRED","CONTENT_CHECK_REQUIRED" -> "confirmation_required";
            case "ERROR" -> "player_error";
            default -> "no_details";
        };
    }

    private static String diagnostic(Exception ex) {
        if (ex instanceof Failure) return ex.getMessage();
        if (ex instanceof java.net.SocketTimeoutException) return "timeout";
        if (ex instanceof IOException) return "network";
        return "invalid_response";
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
            int code=connection.getResponseCode();
            if (code!=200) throw new Failure("http_"+code);
            if (connection.getContentLengthLong()>1024*1024) throw new Failure("oversize");
            try (var raw=connection.getInputStream();
                 var in="gzip".equalsIgnoreCase(connection.getContentEncoding())?new GZIPInputStream(raw):raw;
                 var out=new ByteArrayOutputStream()) {
                byte[] buffer=new byte[8192];
                for (int n;(n=in.read(buffer))!=-1;) {
                    if (out.size()+n>1024*1024) throw new Failure("oversize");
                    out.write(buffer,0,n);
                }
                return new JSONObject(out.toString("UTF-8"));
            }
        } finally { connection.disconnect(); }
    }
}
