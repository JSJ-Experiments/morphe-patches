package app.morphe.extension.shared.archive;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class TimelineSqlTest {
    private Connection db;

    @Before public void migrate() throws SQLException {
        db = DriverManager.getConnection("jdbc:sqlite::memory:");
        try (var s = db.createStatement()) {
            s.execute("CREATE TABLE media(id TEXT PRIMARY KEY,title TEXT,artist TEXT)");
            s.execute("CREATE TABLE art(id TEXT PRIMARY KEY,jpeg BLOB)");
            s.execute("CREATE TABLE spans(video TEXT,started INTEGER,from_ms INTEGER,to_ms INTEGER," +
                    "elapsed INTEGER,account_id TEXT,synced INTEGER,PRIMARY KEY(video,started,from_ms))");
            s.execute("CREATE INDEX by_time ON spans(started DESC)");
            s.execute("INSERT INTO spans VALUES('old',100,0,1000,1000,'legacy',1),('old',200,0,500,500,'legacy',0)");
            s.execute("INSERT INTO spans VALUES('orphan',300,0,1,1,NULL,NULL)");
            for (String sql : TimelineSql.MIGRATE) s.execute(sql);
            s.execute("ALTER TABLE spans ADD COLUMN session_id TEXT");
            s.execute("ALTER TABLE spans ADD COLUMN speed_milli INTEGER");
            s.execute(TimelineSql.PENDING_INDEX);
        }
    }

    @After public void close() throws SQLException {
        db.close();
    }

    private void execute(String sql, Object... args) throws SQLException {
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.executeUpdate();
        }
    }

    private List<String> rows(String sql, String... args) throws SQLException {
        List<String> result = new ArrayList<>();
        try (var statement = db.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setString(i + 1, args[i]);
            try (var c = statement.executeQuery()) {
                while (c.next()) result.add(c.getString(1));
            }
        }
        return result;
    }

    private void save(PlaybackRanges.Range r) throws SQLException {
        execute("INSERT OR IGNORE INTO media(id) VALUES(?)", r.video());
        execute(TimelineSql.INSERT, r.span(), r.play(), r.revision(), r.play(), 60, r.video(),
                r.started(), r.from(), r.to(), r.elapsed(), "me", r.session(), r.speedMilli());
        execute(TimelineSql.REVISE, r.to(), r.elapsed(), r.revision(), r.span(), r.revision());
    }

    @Test public void legacyRowsKeepSyncStateAndUnknownOffset() throws SQLException {
        assertEquals(List.of("1", "0", "0"), rows("SELECT synced FROM spans WHERE offset_min IS NULL ORDER BY seq"));
        assertEquals(List.of("3"), rows("SELECT COUNT(DISTINCT play_id) FROM spans"));
    }

    @Test public void literalSearchAndBoundedRanges() throws SQLException {
        for (int i = 1; i <= 20; i++) save(new PlaybackRanges.Range("x_%!", i, 0, 1, 1, 1, i, 1, 1, 0));
        save(new PlaybackRanges.Range("xtra!", 21, 0, 1, 1, 2, 21, 1, 1, 0));
        String p = TimelineSql.pattern("_%!");
        assertEquals(List.of("4"), rows(TimelineSql.SEARCH, "me", p, p, p));
        assertEquals(List.of("24", "4"), rows(TimelineSql.RECENT, "me"));
        assertEquals(13, rows(TimelineSql.RANGES, "1").size());
        assertEquals(List.of("0"), rows("SELECT synced FROM spans WHERE account_id=''"));
    }

    @Test public void rediscoverAfterSeekRetryAndClockRollback() throws SQLException {
        var sampler = new PlaybackRanges();
        sampler.sample("A", 0, 0, 100);
        save(sampler.sample("A", 500, 500, 600));
        sampler.sample("B", 0, 1000, 1100);
        var first = sampler.sample("B", 1000, 2000, 2100);
        save(first);
        sampler.sample("B", 2000, 3000, 3100);
        var revised = sampler.sample("B", 90000, 4000, 4100);
        save(revised);
        save(revised);
        save(first);
        execute(TimelineSql.ACK, first.span(), first.revision());
        assertEquals(List.of("2000"), rows("SELECT to_ms FROM spans WHERE video='B' AND synced=0"));
        save(sampler.sample("B", 91000, 5000, 5100));
        sampler.sample("C", 0, 6000, 100);
        save(sampler.sample("C", 1000, 7000, 1100));
        sampler.sample("B", 0, 8000, 1100);
        save(sampler.sample("B", 1000, 9000, 2100));

        String anchor = rows(TimelineSql.SEARCH, "me", "%C%", "%C%", "%C%").get(0);
        var window = rows(TimelineSql.AROUND, "me", "me", anchor, "me", anchor);
        assertEquals(List.of("4", "5", "7", "8"), window);
        assertEquals(List.of("0", "90000"), rows(TimelineSql.RANGES, "2"));
    }

    @Test public void boundsWindowAndSeparatesProfiles() throws SQLException {
        for (int i = 1; i <= 20; i++) {
            save(new PlaybackRanges.Range("track", 0, 0, 100, 100, i, i, 1, 1, 0));
        }
        execute("UPDATE spans SET account_id='other' WHERE seq=9");
        assertEquals(List.of("5","6","7","8","10","11","12","13","14","15","16"),
                rows(TimelineSql.AROUND, "me", "me", "11", "me", "11"));
    }

    @Test public void migratesAudioWithoutMergingTracksOrCacheSources() throws SQLException {
        execute("CREATE TABLE audio_tracks(video TEXT,itag INTEGER,container TEXT,source TEXT,updated_ms INTEGER," +
                "account_id TEXT,synced INTEGER,bytes INTEGER,PRIMARY KEY(video,itag))");
        execute("CREATE INDEX by_audio_updated ON audio_tracks(updated_ms DESC)");
        execute("INSERT INTO audio_tracks VALUES('a',251,'webm','offline_cache',0,'me',1,100)");
        for (String sql : AudioTrackSql.MIGRATE) execute(sql);
        for (String variant : List.of("", "en", "ja")) {
            execute("INSERT INTO audio_tracks(video,itag,source,track_key) VALUES('a',251,'stream',?)", variant);
        }
        assertEquals(List.of("4"), rows("SELECT count(*) FROM audio_tracks"));
        assertEquals(List.of("100"), rows("SELECT bytes FROM audio_tracks WHERE synced=1"));
    }
}
