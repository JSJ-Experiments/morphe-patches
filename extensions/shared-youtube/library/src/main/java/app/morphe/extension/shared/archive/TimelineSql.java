package app.morphe.extension.shared.archive;

/** SQLite 3.18 compatible (Android 8). Sequence, not wall time, orders offline plays. */
final class TimelineSql {
    static final String[] MIGRATE = {
            "ALTER TABLE spans RENAME TO legacy_spans",
            """
            CREATE TABLE spans(seq INTEGER PRIMARY KEY, span_id TEXT NOT NULL UNIQUE,
                play_id TEXT NOT NULL, revision INTEGER NOT NULL, anchor INTEGER NOT NULL,
                offset_min INTEGER, video TEXT, started INTEGER, from_ms INTEGER,
                to_ms INTEGER, elapsed INTEGER, account_id TEXT NOT NULL DEFAULT '',
                synced INTEGER NOT NULL DEFAULT 0)
            """,
            // No reliable boundaries in v1. Show each old span separately, never infer a merge.
            """
            INSERT INTO spans(span_id,play_id,revision,anchor,video,started,from_ms,to_ms,elapsed,account_id,synced)
            SELECT 'legacy:' || rowid,'legacy:' || rowid,1,1,video,started,from_ms,to_ms,elapsed,account_id,synced
            FROM legacy_spans ORDER BY started,rowid
            """,
            "DROP TABLE legacy_spans",
            "CREATE INDEX by_time ON spans(started DESC)",
            "CREATE INDEX by_play ON spans(play_id,seq)",
            "CREATE INDEX by_lane ON spans(account_id,anchor,seq)"
    };

    static final String INSERT = """
            INSERT OR IGNORE INTO spans(span_id,play_id,revision,anchor,offset_min,
                video,started,from_ms,to_ms,elapsed,account_id)
            VALUES(?,?,?,NOT EXISTS(SELECT 1 FROM spans WHERE play_id=?),?,?,?,?,?,?,?)
            """;
    static final String REVISE = """
            UPDATE spans SET to_ms=?,elapsed=?,revision=?,synced=0 WHERE span_id=? AND revision<?
            """;
    static final String ACK = "UPDATE spans SET synced=1 WHERE span_id=? AND revision=?";

    private static final String ROW = """
            SELECT s.seq,s.video,m.title,m.artist,s.started,s.offset_min,s.play_id,
                   (SELECT SUM(elapsed) FROM spans WHERE play_id=s.play_id) AS listened,
            """;
    // Keep the hundred-result search metadata-only. Load artwork for at most eleven neighbors.
    static final String SEARCH = ROW + """
            NULL FROM spans s JOIN media m ON m.id=s.video
            WHERE s.account_id=? AND s.anchor=1
            AND (m.title LIKE ? OR m.artist LIKE ? OR s.video LIKE ?)
            ORDER BY s.seq DESC LIMIT 100
            """;
    static final String AROUND = ROW + """
            a.jpeg FROM spans s JOIN media m ON m.id=s.video LEFT JOIN art a ON a.id=s.video
            WHERE s.account_id=? AND s.anchor=1 AND s.seq IN (
                SELECT seq FROM (SELECT seq FROM spans WHERE account_id=? AND anchor=1 AND seq<?
                                 ORDER BY seq DESC LIMIT 5)
                UNION ALL
                SELECT seq FROM (SELECT seq FROM spans WHERE account_id=? AND anchor=1 AND seq>=?
                                 ORDER BY seq LIMIT 6)
            ) ORDER BY s.seq
            """;
    static final String RANGES = "SELECT from_ms,to_ms FROM spans WHERE play_id=? ORDER BY seq LIMIT 13";
}
