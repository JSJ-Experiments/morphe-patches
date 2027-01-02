package app.morphe.extension.shared.archive;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.StatFs;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import app.morphe.extension.shared.Logger;
import app.morphe.extension.shared.patches.OfflineVideoExporter;
import app.morphe.extension.shared.utils.DocumentTree;

/** Confined to one background thread. No history in Android cloud backups. */
final class ArchiveStore {
    static final String SOURCE_STREAM = "stream";
    static final String SOURCE_OFFLINE_CACHE = "offline_cache";
    private static final String DB_NAME = "listening-v1.db";
    private static final String META_LAST_SYNC_UTC_MS = "last_sync_utc_ms";
    private static final String META_LAST_SYNC_STATUS = "last_sync_status";

    private String installationId;
    private final String processPrefix = java.util.UUID.randomUUID() + ":";
    private final SQLiteDatabase db;
    private final File dbFile;
    private long lastSampledDayEpoch = -1;

    ArchiveStore(Context context) {
        dbFile = new File(context.getNoBackupFilesDir(), DB_NAME);
        db = SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        db.enableWriteAheadLogging();
        TextArchive.init(db);
        StoryboardArchive.init(db);
        ensureColumn("text_jobs","metadata_attempts","INTEGER DEFAULT 0");
        ensureColumn("text_jobs","metadata_retry","INTEGER DEFAULT 0");
        ensureColumn("text_jobs","metadata_state","TEXT DEFAULT 'pending'");
        ensureColumn("text_jobs","advertised","INTEGER DEFAULT 0");
        db.execSQL("CREATE TABLE IF NOT EXISTS media(id TEXT PRIMARY KEY,title TEXT,artist TEXT," +
                "duration INTEGER,last_seen INTEGER,retry INTEGER DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS spans(video TEXT,started INTEGER,from_ms INTEGER," +
                "to_ms INTEGER,elapsed INTEGER,account_id TEXT NOT NULL DEFAULT '',synced INTEGER NOT NULL DEFAULT 0," +
                "PRIMARY KEY(video,started,from_ms))");
        db.execSQL("CREATE INDEX IF NOT EXISTS by_time ON spans(started DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS by_recent ON media(last_seen DESC)");
        db.execSQL("CREATE TABLE IF NOT EXISTS art(id TEXT PRIMARY KEY,jpeg BLOB,synced INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE IF NOT EXISTS audio_tracks(video TEXT,itag INTEGER,container TEXT," +
                "source TEXT,updated_ms INTEGER,account_id TEXT NOT NULL DEFAULT ''," +
                "synced INTEGER NOT NULL DEFAULT 0,bytes INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(video,itag))");
        db.execSQL("CREATE INDEX IF NOT EXISTS by_audio_updated ON audio_tracks(updated_ms DESC)");
        db.execSQL("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "ts INTEGER,kind TEXT,video TEXT,payload TEXT,account_id TEXT NOT NULL DEFAULT ''," +
                "synced INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX IF NOT EXISTS by_event_ts ON events(ts DESC)");
        db.execSQL("CREATE TABLE IF NOT EXISTS storage_samples(day_epoch INTEGER PRIMARY KEY," +
                "total_bytes INTEGER,db_bytes INTEGER,audio_bytes INTEGER,art_bytes INTEGER,recorded_ms INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS forgotten(lo INTEGER,hi INTEGER,PRIMARY KEY(lo,hi))");
        db.execSQL("CREATE TABLE IF NOT EXISTS sync_meta(key TEXT PRIMARY KEY,value TEXT)");

        // Kept in the no-backup DB, independent of account, server enrollment and settings sync.
        db.execSQL("INSERT OR IGNORE INTO sync_meta(key,value) VALUES('installation_id',lower(hex(randomblob(16))))");
        installationId = readMetaString("installation_id");

        // Seamless forward migrations for pre-existing databases.
        ensureColumn("spans", "account_id", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("spans", "synced", "INTEGER NOT NULL DEFAULT 0");
        if (db.getVersion() < 2) {
            db.beginTransaction();
            try {
                // Another process may have finished migrating while we waited for the writer.
                if (db.getVersion() < 2) {
                    for (String sql : TimelineSql.MIGRATE) db.execSQL(sql);
                    db.setVersion(2);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        ensureColumn("spans", "session_id", "TEXT");
        ensureColumn("spans", "speed_milli", "INTEGER");
        db.execSQL(TimelineSql.PENDING_INDEX);
        ensureColumn("art", "synced", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("audio_tracks", "account_id", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("audio_tracks", "synced", "INTEGER NOT NULL DEFAULT 0");
        ensureColumn("audio_tracks", "bytes", "INTEGER NOT NULL DEFAULT 0");
        if (db.getVersion() < 3) {
            db.beginTransaction();
            try {
                if (db.getVersion() < 3) {
                    for (String sql : AudioTrackSql.MIGRATE) db.execSQL(sql);
                    db.setVersion(3);
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        }
        ensureColumn("events", "account_id", "TEXT NOT NULL DEFAULT ''");
        ensureColumn("events", "synced", "INTEGER NOT NULL DEFAULT 0");
        if (db.getVersion()<4) {
            db.beginTransaction();
            try {
                for (String table:new String[]{"spans","events","audio_tracks","cues","text_jobs","caption_retry"}) {
                    String column=switch(table) {
                        case "spans","events","audio_tracks" -> "account_id";
                        default -> "account";
                    };
                    List<String> old=new ArrayList<>();
                    try (Cursor cursor=db.rawQuery("SELECT DISTINCT "+column+" FROM "+table+
                            " WHERE "+column+"!=''",null)) {
                        while (cursor.moveToNext()) old.add(cursor.getString(0));
                    }
                    for (String account:old) {
                        String alias=ListeningArchive.profileId(account);
                        if (!account.equals(alias)) db.execSQL("UPDATE "+table+" SET "+column+"=? WHERE "+column+"=?",
                                new Object[]{alias,account});
                    }
                }
                db.setVersion(4);
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
        }
    }

    private void ensureColumn(String table, String column, String definition) {
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) {
                if (column.equalsIgnoreCase(c.getString(1))) {
                    return;
                }
            }
        }
        db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    SQLiteDatabase textDatabase() { return db; }

    boolean forgotten(long start, long elapsed) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM forgotten WHERE lo<? AND hi>? LIMIT 1",
                new String[]{Long.toString(start + Math.max(1, elapsed)), Long.toString(start)})) {
            return c.moveToFirst();
        }
    }

    void applyForgotten(JSONArray windows) throws Exception {
        if (windows == null || windows.length() == 0) return;
        db.beginTransaction();
        try {
            for (int i = 0; i < windows.length(); i++) {
                JSONArray pair = windows.getJSONArray(i);
                long lo = pair.getLong(0), hi = pair.getLong(1);
                if (lo <= 0 || hi <= lo || hi > System.currentTimeMillis() + 86400000L)
                    throw new IOException("Invalid history window");
                db.execSQL("INSERT OR IGNORE INTO forgotten VALUES(?,?)", new Object[]{lo, hi});
                String[] args = {Long.toString(hi), Long.toString(lo)};
                String spans = "started<? AND started+max(1,elapsed)>CAST(? AS INTEGER)";
                String events = "ts<? AND ts>=?";
                db.execSQL("CREATE TEMP TABLE IF NOT EXISTS forgotten_videos(id TEXT PRIMARY KEY)");
                db.execSQL("INSERT OR IGNORE INTO forgotten_videos SELECT video FROM spans WHERE " + spans, args);
                db.execSQL("INSERT OR IGNORE INTO forgotten_videos SELECT video FROM events WHERE " + events, args);
                db.delete("spans", spans, args);
                db.delete("events", events, args);
                db.delete("cues", events, args);
                db.delete("storyboards", events, args);
            }
            db.execSQL("DELETE FROM cues WHERE video IN forgotten_videos AND NOT EXISTS " +
                    "(SELECT 1 FROM spans WHERE spans.video=cues.video AND spans.account_id=cues.account)");
            db.execSQL("DELETE FROM events WHERE kind IN ('caption_cues','video_metadata','text_status') AND video IN forgotten_videos " +
                    "AND NOT EXISTS (SELECT 1 FROM spans WHERE spans.video=events.video AND spans.account_id=events.account_id)");
            db.execSQL("DELETE FROM media WHERE id IN forgotten_videos AND id NOT IN " +
                    "(SELECT video FROM spans UNION SELECT video FROM events WHERE video IS NOT NULL)");
            db.execSQL("DELETE FROM text_jobs WHERE video IN forgotten_videos AND NOT EXISTS " +
                    "(SELECT 1 FROM spans WHERE spans.video=text_jobs.video AND spans.account_id=text_jobs.account)");
            db.execSQL("DELETE FROM caption_retry WHERE video IN forgotten_videos");
            db.execSQL("DROP TABLE forgotten_videos");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    JSONObject syncHealth() throws Exception {
        return new JSONObject().put("installation", installationId)
                .put("pending", queryLong("SELECT (SELECT COUNT(*) FROM spans WHERE synced=0)+" +
                        "(SELECT COUNT(*) FROM events WHERE synced=0)+(SELECT COUNT(*) FROM storyboards)"))
                .put("oldest", queryLong("SELECT COALESCE(MIN(t),0) FROM (SELECT MIN(started) t FROM spans " +
                        "WHERE synced=0 UNION ALL SELECT MIN(ts) FROM events WHERE synced=0 UNION ALL SELECT MIN(ts) FROM storyboards)"))
                .put("dropped", ListeningArchive.dropped.get());
    }

    void save(PlaybackRanges.Range r, String title, String artist, long duration, String accountId) {
        if (forgotten(r.started(), r.elapsed())) return;
        String safeAccount = accountId == null ? "" : accountId;
        db.beginTransaction();
        try {
            db.execSQL("INSERT OR IGNORE INTO media(id) VALUES(?)", new Object[]{r.video()});
            db.execSQL("UPDATE media SET title=coalesce(nullif(?,''),title)," +
                    "artist=coalesce(nullif(?,''),artist)," +
                    "duration=CASE WHEN ?>0 AND ?>coalesce(duration,0) THEN ? ELSE duration END," +
                    "last_seen=? WHERE id=?", new Object[]{title, artist, duration, duration, duration, r.started(), r.video()});
            String play = processPrefix + r.play(), span = processPrefix + r.span();
            int offset = java.util.TimeZone.getDefault().getOffset(r.started()) / 60000;
            db.execSQL(TimelineSql.INSERT, new Object[]{span, play, r.revision(), play, offset,
                    r.video(), r.started(), r.from(), r.to(), r.elapsed(), safeAccount,
                    processPrefix + r.session(), r.speedMilli() == 0 ? null : r.speedMilli()});
            TextArchive.observed(this,safeAccount,r.video(),r.started(),title,artist,duration);
            if (r.revision() > 1) {
                db.execSQL(TimelineSql.REVISE, new Object[]{r.to(), r.elapsed(), r.revision(), span, r.revision()});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    void recordAudioTrack(String videoId, int itag, String container, String source, String accountId, long bytes, String variant) {
        String safeAccount = accountId == null ? "" : accountId;
        db.execSQL("INSERT OR REPLACE INTO audio_tracks(video,itag,container,source,updated_ms,account_id,synced,bytes,track_key) " +
                        "VALUES(?,?,?,?,?,?,0,?,?)",
                new Object[]{videoId, itag, container, source, System.currentTimeMillis(), safeAccount, bytes, variant});
    }

    void recordEvent(long ts, String kind, String videoId, String payload, String accountId) {
        String safeAccount = accountId == null ? "" : accountId;
        if (forgotten(ts, 1)) return;
        db.execSQL("INSERT INTO events(ts,kind,video,payload,account_id,synced) VALUES(?,?,?,?,?,0)",
                new Object[]{ts, kind, videoId, payload, safeAccount});
    }

    record SpanKey(String id, int revision) {}

    record PendingBatch(
            String installationId,
            List<String> media,
            List<SpanKey> spans,
            List<Long> events,
            JSONArray mediaJson,
            JSONArray spansJson,
            JSONArray eventsJson,
            boolean more
    ) {}

    record PendingBlob(String videoId, int itag, String container, String accountId, long length) {}

    record PendingThumbnail(String videoId, byte[] jpeg) {}

    void writeMeta(String key, String value) {
        db.execSQL("INSERT OR REPLACE INTO sync_meta(key,value) VALUES(?,?)", new Object[]{key, value});
    }

    String readMetaString(String key) {
        try (Cursor c = db.rawQuery("SELECT value FROM sync_meta WHERE key=?", new String[]{key})) {
            return c.moveToFirst() && !c.isNull(0) ? c.getString(0) : "";
        }
    }

    void recordSyncStatus(long utcMs, String status) {
        if (utcMs > 0) {
            writeMeta(META_LAST_SYNC_UTC_MS, Long.toString(utcMs));
        }
        if (status != null) {
            writeMeta(META_LAST_SYNC_STATUS, status);
        }
    }

    String getLastSyncStatus() {
        String s = readMetaString(META_LAST_SYNC_STATUS);
        if (!s.isEmpty()) return s;
        return SyncPolicy.isServerConfigured() ? "Ready to offload" : "Local staging only";
    }

    PendingBatch readPendingBatch(int limit) throws Exception {
        List<SpanKey> spanKeys = new ArrayList<>();
        JSONArray spansJson = new JSONArray();
        Set<String> referencedVideos = new LinkedHashSet<>();

        try (Cursor c = db.rawQuery(
                "SELECT video,started,from_ms,to_ms,elapsed,account_id,span_id,revision,play_id,offset_min,seq,session_id,speed_milli FROM spans WHERE synced=0 ORDER BY seq LIMIT ?",
                new String[]{Integer.toString(limit)})) {
            while (c.moveToNext()) {
                String vid = c.getString(0);
                long started = c.getLong(1);
                long fromMs = c.getLong(2);
                spanKeys.add(new SpanKey(c.getString(6), c.getInt(7)));
                referencedVideos.add(vid);
                spansJson.put(new JSONObject()
                        .put("span_id", c.getString(6))
                        .put("revision", c.getInt(7))
                        .put("play_id", c.getString(8))
                        .put("seq", c.getLong(10))
                        .put("session_id", c.getString(11))
                        .put("speed_milli", c.isNull(12) ? null : c.getInt(12))
                        .put("offset_min", c.isNull(9) ? null : c.getInt(9))
                        .put("video_id", vid)
                        .put("started_ms", started)
                        .put("from_ms", fromMs)
                        .put("to_ms", c.getLong(3))
                        .put("elapsed_ms", c.getLong(4))
                        .put("account_id", c.getString(5)));
            }
        }

        List<Long> eventIds = new ArrayList<>();
        JSONArray eventsJson = new JSONArray();
        int chars=0;
        boolean capped=false;
        try (Cursor c = db.rawQuery(
                "SELECT id,ts,kind,video,payload,account_id FROM events WHERE synced=0 ORDER BY id ASC LIMIT ?",
                new String[]{Integer.toString(limit)})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                String vid = c.getString(3);
                String payload=c.getString(4);
                // Bound JSON expansion, including the second layer of string escaping.
                // Fetching only a few large observations must still schedule the next page.
                int length=payload==null?0:payload.length();
                if (chars>0 && chars+length>384*1024) { capped=true; break; }
                chars+=length;
                eventIds.add(id);
                if (vid != null && !vid.isEmpty()) referencedVideos.add(vid);
                eventsJson.put(new JSONObject()
                        .put("id", id)
                        .put("ts_ms", c.getLong(1))
                        .put("kind", c.getString(2))
                        .put("video_id", vid)
                        .put("payload", payload)
                        .put("account_id", c.getString(5)));
            }
        }

        List<String> mediaIds = new ArrayList<>();
        JSONArray mediaJson = new JSONArray();
        for (String vid : referencedVideos) {
            try (Cursor c = db.rawQuery(
                    "SELECT id,title,artist,duration,last_seen FROM media WHERE id=?", new String[]{vid})) {
                if (c.moveToFirst()) {
                    mediaIds.add(vid);
                    mediaJson.put(new JSONObject()
                            .put("video_id", c.getString(0))
                            .put("title", c.isNull(1) ? "" : c.getString(1))
                            .put("artist", c.isNull(2) ? "" : c.getString(2))
                            .put("duration_ms", c.getLong(3))
                            .put("last_seen_ms", c.getLong(4)));
                }
            }
        }
        return new PendingBatch(installationId, mediaIds, spanKeys, eventIds, mediaJson, spansJson, eventsJson,
                capped || eventIds.size()==limit || spanKeys.size()==limit);
    }

    void markBatchSynced(PendingBatch batch) {
        if (!installationId.equals(batch.installationId())) return;
        db.beginTransaction();
        try {
            for (SpanKey k : batch.spans()) {
                db.execSQL(TimelineSql.ACK, new Object[]{k.id(), k.revision()});
            }
            for (Long id : batch.events()) {
                db.execSQL("UPDATE events SET synced=1 WHERE id=?", new Object[]{id});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    List<PendingBlob> readUnsyncedOfflineAudioRefs(int limit) {
        List<PendingBlob> result = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT video,itag,container,account_id,bytes FROM audio_tracks WHERE source=? AND synced=0 ORDER BY updated_ms DESC LIMIT ?",
                new String[]{SOURCE_OFFLINE_CACHE, Integer.toString(limit)})) {
            while (c.moveToNext()) {
                result.add(new PendingBlob(c.getString(0), c.getInt(1), c.getString(2), c.getString(3), c.getLong(4)));
            }
        }
        return result;
    }

    List<PendingThumbnail> readUnsyncedThumbnails(int limit) {
        List<PendingThumbnail> result = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT id,jpeg FROM art WHERE synced=0 LIMIT ?", new String[]{Integer.toString(limit)})) {
            while (c.moveToNext()) {
                byte[] jpeg = c.getBlob(1);
                if (jpeg != null && jpeg.length > 0) {
                    result.add(new PendingThumbnail(c.getString(0), jpeg));
                }
            }
        }
        return result;
    }

    void markAudioSynced(String videoId, String variant, int itag, String source) {
        db.execSQL("UPDATE audio_tracks SET synced=1 WHERE video=? AND track_key=? AND itag=? AND source=?",
                new Object[]{videoId, variant, itag, source});
    }

    void markThumbnailSynced(String videoId) {
        db.execSQL("UPDATE art SET synced=1 WHERE id=?", new Object[]{videoId});
    }

    void checkpointWal() {
        try (Cursor ignored = db.rawQuery("PRAGMA wal_checkpoint(PASSIVE)", null)) {
            // Drain WAL frames cleanly on background / session end.
        } catch (RuntimeException ex) {
            Logger.printDebug(() -> "Archive WAL checkpoint skipped: " + ex.getMessage());
        }
    }

    void recordDailySampleIfNeeded(@Nullable Context context, @Nullable AudioSegmentStore audioStore) {
        long now = System.currentTimeMillis();
        long dayEpoch = now / StorageMetrics.MS_PER_DAY;
        if (dayEpoch == lastSampledDayEpoch) {
            return;
        }
        lastSampledDayEpoch = dayEpoch;
        long dbBytes = computeDbDiskBytes();
        long artBytes = queryLong("SELECT COALESCE(SUM(LENGTH(jpeg)), 0) FROM art");
        long audioBytes = audioStore == null ? 0L : audioStore.getStats().totalBytes();
        long totalBytes = dbBytes + audioBytes;
        db.execSQL("INSERT OR REPLACE INTO storage_samples(day_epoch,total_bytes,db_bytes,audio_bytes,art_bytes,recorded_ms) " +
                        "VALUES(?,?,?,?,?,?)",
                new Object[]{dayEpoch, totalBytes, dbBytes, audioBytes, artBytes, now});
        // Keep up to 90 days of daily growth samples.
        db.execSQL("DELETE FROM storage_samples WHERE day_epoch < ?", new Object[]{dayEpoch - 90});
    }

    StorageMetrics.Snapshot collectStorageSnapshot(Context context, @Nullable AudioSegmentStore audioStore) {
        long now = System.currentTimeMillis();
        long dbBytes = computeDbDiskBytes();
        long thumbnailBytes = queryLong("SELECT COALESCE(SUM(LENGTH(jpeg)), 0) FROM art");
        int thumbnailCount = (int) queryLong("SELECT COUNT(*) FROM art");
        long syncedThumbBytes = queryLong("SELECT COALESCE(SUM(LENGTH(jpeg)), 0) FROM art WHERE synced=1");

        int mediaCount = (int) queryLong("SELECT COUNT(*) FROM media");
        int spanCount = (int) queryLong("SELECT COUNT(*) FROM spans");
        int syncedSpanCount = (int) queryLong("SELECT COUNT(*) FROM spans WHERE synced=1");
        int unsyncedSpanCount = Math.max(0, spanCount - syncedSpanCount);
        int eventCount = (int) queryLong("SELECT COUNT(*) FROM events");
        int offlineRefCount = (int) queryLong("SELECT COUNT(DISTINCT video) FROM audio_tracks WHERE source=?",
                SOURCE_OFFLINE_CACHE);
        int accountCount = (int) queryLong(
                "SELECT COUNT(DISTINCT account_id) FROM spans WHERE account_id != ''");

        AudioSegmentStore.StoreStats audioStats = audioStore == null
                ? new AudioSegmentStore.StoreStats(0, 0L, 0, 0L, 0L)
                : audioStore.getStats();
        long audioStagingBytes = audioStats.totalBytes();
        int audioTrackCount = audioStats.trackCount();
        int syncedTrackCount = audioStats.ackedTrackCount();
        int unsyncedTrackCount = Math.max(0, audioTrackCount - syncedTrackCount);
        long syncedAudioBytes = audioStats.ackedBytes();

        long metaDbBytes = Math.max(0L, dbBytes - thumbnailBytes);
        long syncedMetaBytes = spanCount > 0 ? (metaDbBytes * syncedSpanCount) / spanCount : 0L;
        long syncedBytes = syncedAudioBytes + syncedThumbBytes + syncedMetaBytes;
        long totalBytes = dbBytes + audioStagingBytes;
        long unsyncedBytes = Math.max(0L, totalBytes - syncedBytes);

        long earliestSpanMs = queryLong("SELECT COALESCE(MIN(started), 0) FROM spans");
        long firstActivityMs = earliestSpanMs;
        if (audioStats.oldestTrackMs() > 0 && (firstActivityMs == 0L || audioStats.oldestTrackMs() < firstActivityMs)) {
            firstActivityMs = audioStats.oldestTrackMs();
        }

        long lastSyncUtcMs = readMetaLong(META_LAST_SYNC_UTC_MS);
        long deviceAvailBytes = 0L;
        try {
            deviceAvailBytes = new StatFs(context.getNoBackupFilesDir().getPath()).getAvailableBytes();
        } catch (RuntimeException ignored) {
        }

        List<StorageMetrics.DailySample> samples = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT day_epoch,total_bytes,audio_bytes,recorded_ms FROM storage_samples ORDER BY day_epoch ASC",
                null)) {
            while (c.moveToNext()) {
                samples.add(new StorageMetrics.DailySample(c.getLong(0), c.getLong(1), c.getLong(2), c.getLong(3)));
            }
        }

        return new StorageMetrics.Snapshot(
                dbBytes,
                thumbnailBytes,
                thumbnailCount,
                audioStagingBytes,
                audioTrackCount,
                offlineRefCount,
                mediaCount,
                spanCount,
                eventCount,
                accountCount,
                syncedBytes,
                unsyncedBytes,
                syncedTrackCount,
                unsyncedTrackCount,
                syncedSpanCount,
                unsyncedSpanCount,
                StreamAudioCapture.getMaxQuotaBytes(),
                deviceAvailBytes,
                firstActivityMs,
                lastSyncUtcMs,
                now,
                samples
        );
    }

    private long computeDbDiskBytes() {
        long size = fileLength(dbFile);
        size += fileLength(new File(dbFile.getPath() + "-wal"));
        size += fileLength(new File(dbFile.getPath() + "-shm"));
        return size;
    }

    private static long fileLength(File f) {
        return f.isFile() ? f.length() : 0L;
    }

    private long queryLong(String sql, String... args) {
        try (Cursor c = db.rawQuery(sql, args.length == 0 ? null : args)) {
            return c.moveToFirst() ? c.getLong(0) : 0L;
        }
    }

    long readMetaLong(String key) {
        try (Cursor c = db.rawQuery("SELECT value FROM sync_meta WHERE key=?", new String[]{key})) {
            if (c.moveToFirst() && !c.isNull(0)) {
                return Long.parseLong(c.getString(0));
            }
        } catch (NumberFormatException ignored) {
        }
        return 0L;
    }

    @Nullable
    byte[] cover(String video) {
        try (Cursor c = db.rawQuery("SELECT jpeg FROM art WHERE id=?", new String[]{video})) {
            return c.moveToFirst() ? c.getBlob(0) : null;
        }
    }

    record Item(long seq, String id, String label, long started, Integer offset, long listened,
                List<long[]> ranges) {}

    ArrayList<Item> timeline(String account, String query, long anchor) {
        ArrayList<Item> result = new ArrayList<>();
        if (account.isEmpty()) return result;
        String sql;
        String[] args;
        if (anchor != 0) {
            String seq = Long.toString(anchor);
            sql = TimelineSql.AROUND;
            args = new String[]{account, account, seq, account, seq};
        } else if (query.isEmpty()) {
            sql = TimelineSql.RECENT;
            args = new String[]{account};
        } else {
            String pattern = TimelineSql.pattern(query);
            sql = TimelineSql.SEARCH;
            args = new String[]{account, pattern, pattern, pattern};
        }
        try (Cursor c = db.rawQuery(sql, args)) {
            while (c.moveToNext()) {
                String label = c.isNull(2) ? c.getString(1) : c.getString(2);
                if (!c.isNull(3)) label += " — " + c.getString(3);
                List<long[]> ranges = java.util.Collections.emptyList();
                if (anchor != 0) {
                    ranges = new ArrayList<>();
                    try (Cursor r = db.rawQuery(TimelineSql.RANGES, new String[]{c.getString(6)})) {
                        while (r.moveToNext()) ranges.add(new long[]{r.getLong(0), r.getLong(1)});
                    }
                }
                result.add(new Item(c.getLong(0), c.getString(1), label, c.getLong(4),
                        c.isNull(5) ? null : c.getInt(5), c.getLong(7), ranges));
            }
        }
        if (anchor==0 && !query.isEmpty()) {
            try (Cursor c=db.rawQuery("SELECT c.video,m.title,c.start,c.duration,c.body,c.lang,c.ts FROM cues c " +
                    "LEFT JOIN media m ON m.id=c.video WHERE c.account=? AND c.body LIKE ? ESCAPE '!' ORDER BY c.ts DESC,c.start LIMIT 50",
                    new String[]{account,TimelineSql.pattern(query)})) {
                while (c.moveToNext()) {
                    long start=c.getLong(2), duration=Math.max(0,c.getLong(3));
                    String name=(c.isNull(1)?c.getString(0):c.getString(1))+" · "+c.getString(5)+"\n"+c.getString(4);
                    result.add(new Item(-1,c.getString(0),name,c.getLong(6),java.util.TimeZone.getDefault().getOffset(c.getLong(6))/60000,duration,
                            java.util.Collections.singletonList(new long[]{start,start+duration})));
                }
            }
        }
        return result;
    }

    // The newest 200 items are eligible. No repeated downloads of evicted artwork.
    String nextArtwork(long maxDuration, long now) {
        try (Cursor c = db.rawQuery("SELECT id FROM (SELECT id,duration,retry,last_seen FROM media ORDER BY last_seen DESC LIMIT 200) " +
                "WHERE duration>0 AND duration<=CAST(? AS INTEGER) AND retry<=CAST(? AS INTEGER) AND id NOT IN (SELECT id FROM art) ORDER BY last_seen DESC LIMIT 1",
                new String[]{Long.toString(maxDuration), Long.toString(now)})) {
            return c.moveToFirst() ? c.getString(0) : null;
        }
    }

    void defer(String id) {
        db.execSQL("UPDATE media SET retry=? WHERE id=?", new Object[]{System.currentTimeMillis() + 3600000, id});
    }

    boolean hasArtwork(String id) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM art WHERE id=? LIMIT 1", new String[]{id})) {
            return c.moveToFirst();
        }
    }

    boolean hasMedia(String id) {
        try (Cursor c = db.rawQuery("SELECT 1 FROM media WHERE id=? LIMIT 1", new String[]{id})) {
            return c.moveToFirst();
        }
    }

    boolean artworkIfMissing(String id, byte[] image) {
        if (hasArtwork(id)) return true;
        if (image == null || image.length < 4 || !hasMedia(id)) return false;
        artwork(id, image);
        return true;
    }

    void artwork(String id, byte[] image) {
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("jpeg", image);
        values.put("synced", 0);
        db.insertWithOnConflict("art", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        db.execSQL("DELETE FROM art WHERE id NOT IN (SELECT id FROM media ORDER BY last_seen DESC LIMIT 200)");
    }

    void clear() {
        TextArchive.clearPending();
        lastSampledDayEpoch = -1;
        // seq is local to this history. A clear starts a new lane rather than reusing server positions.
        String nextId = java.util.UUID.randomUUID().toString();
        db.beginTransaction();
        try {
            for (String table : new String[]{"spans", "media", "art", "audio_tracks", "events", "storage_samples", "cues", "text_jobs", "caption_retry", "storyboards"}) {
                db.delete(table, null, null);
            }
            writeMeta("installation_id", nextId);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        installationId = nextId;
        checkpointWal();
    }

    void export(Context context, Uri tree) throws Exception {
        String app = context.getPackageName();
        Uri file = DocumentTree.createFile(tree.toString(), null,
                app + "-" + System.currentTimeMillis() + ".zip", "application/zip");
        OutputStream stream = context.getContentResolver().openOutputStream(file);
        if (stream == null) throw new IOException("Cannot open archive");
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(stream))) {
            zip.putNextEntry(new ZipEntry("history.jsonl"));
            try (Cursor c = db.rawQuery("SELECT video,started,from_ms,to_ms,elapsed,title,artist,duration,account_id,span_id,play_id,revision,offset_min,seq,session_id,speed_milli " +
                    "FROM spans JOIN media ON video=id ORDER BY started", null)) {
                while (c.moveToNext()) {
                    JSONObject row = new JSONObject().put("app", app).put("video", c.getString(0))
                            .put("schemaVersion", 2).put("installationId", installationId)
                            .put("startedUtcMs", c.getLong(1)).put("fromMs", c.getLong(2))
                            .put("toMs", c.getLong(3)).put("elapsedMs", c.getLong(4))
                            .put("title", c.getString(5)).put("artist", c.getString(6))
                            .put("durationMs", c.getLong(7)).put("account", c.getString(8))
                            .put("spanId", c.getString(9)).put("playId", c.getString(10))
                            .put("seq", c.getLong(13)).put("sessionId", c.getString(14))
                            .put("speedMilli", c.isNull(15) ? null : c.getInt(15))
                            .put("revision", c.getInt(11)).put("offsetMin", c.isNull(12) ? null : c.getInt(12));
                    zip.write((row + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
            zip.closeEntry();

            zip.putNextEntry(new ZipEntry("events.jsonl"));
            try (Cursor c = db.rawQuery("SELECT ts,kind,video,payload,account_id,id FROM events ORDER BY ts", null)) {
                while (c.moveToNext()) {
                    JSONObject row = new JSONObject().put("app", app).put("tsUtcMs", c.getLong(0))
                            .put("schemaVersion", 2).put("installationId", installationId).put("eventId", c.getLong(5))
                            .put("kind", c.getString(1)).put("video", c.getString(2))
                            .put("payload", c.getString(3)).put("account", c.getString(4));
                    zip.write((row + "\n").getBytes(StandardCharsets.UTF_8));
                }
            }
            zip.closeEntry();

            // Store already-compressed artwork & audio uncompressed (level 0).
            zip.setLevel(0);
            try (Cursor c = db.rawQuery("SELECT id,jpeg FROM art", null)) {
                while (c.moveToNext()) {
                    zip.putNextEntry(new ZipEntry("art/" + c.getString(0) + ".jpg"));
                    zip.write(c.getBlob(1));
                    zip.closeEntry();
                }
            }

            exportAudioEntries(zip);
        }
    }

    private void exportAudioEntries(ZipOutputStream zip) {
        Set<String> exportedVideos = new LinkedHashSet<>();

        // Consult the offline database only for tracks already observed in Smart Downloads.
        Set<String> offlineIds = new LinkedHashSet<>();
        try (Cursor c = db.rawQuery("SELECT DISTINCT video FROM audio_tracks WHERE source=?",
                new String[]{SOURCE_OFFLINE_CACHE})) {
            while (c.moveToNext()) offlineIds.add(c.getString(0));
        }
        AudioSegmentStore audioStore = StreamAudioCapture.getStore();
        if (audioStore != null) {
            for (AudioSegmentStore.TrackSummary track : audioStore.listBestTracksFast()) {
                String name = track.videoId() + (track.trackKey().isEmpty() ? "" : "." + track.trackKey());
                if (exportedVideos.contains(name)) continue;
                if (track.trackKey().isEmpty() && offlineIds.contains(track.videoId())) {
                    var offline = OfflineVideoExporter.getOfflineAudioInfo(track.videoId());
                    if (offline != null && (!track.complete() || AudioItags.rank(offline.itag()) > AudioItags.rank(track.itag()))) {
                        try {
                            if (exportOffline(zip, offline)) {
                                exportedVideos.add(name);
                                continue;
                            }
                        } catch (IOException ignored) { /* Fall back to the staged copy. */ }
                    }
                }
                try {
                    boolean exported = audioStore.exportTrack(track, (container, writer) -> {
                        zip.putNextEntry(new ZipEntry("audio/" + name + "." + container));
                        try {
                            writer.writeTo(zip);
                        } finally {
                            zip.closeEntry();
                        }
                    });
                    if (exported) {
                        exportedVideos.add(name);
                    }
                } catch (IOException ex) {
                    Logger.printDebug(() -> "Skipping staged audio export for " + track.videoId() + ": " + ex.getMessage());
                }
            }
        }

        for (String videoId : offlineIds) {
            if (exportedVideos.contains(videoId)) continue;
            OfflineVideoExporter.OfflineAudioInfo info = OfflineVideoExporter.getOfflineAudioInfo(videoId);
            if (info == null) continue;
            try {
                boolean exported = exportOffline(zip, info);
                if (exported) {
                    exportedVideos.add(videoId);
                }
            } catch (IOException ex) {
                Logger.printDebug(() -> "Skipping offline audio export for " + videoId + ": " + ex.getMessage());
            }
        }
    }

    private static boolean exportOffline(ZipOutputStream zip, OfflineVideoExporter.OfflineAudioInfo info) throws IOException {
        return OfflineVideoExporter.exportOfflineAudio(info.videoId(), info.itag(), (container, writer) -> {
            zip.putNextEntry(new ZipEntry("audio/" + info.videoId() + "." + container));
            try {
                writer.writeTo(zip);
            } finally {
                zip.closeEntry();
            }
        });
    }
}
