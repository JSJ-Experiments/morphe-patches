package app.morphe.extension.shared.archive;

/** Preserve old default tracks and keep cache references separate from staged streams. */
final class AudioTrackSql {
    static final String[] MIGRATE = {
            "ALTER TABLE audio_tracks RENAME TO old_audio_tracks",
            "CREATE TABLE audio_tracks(video TEXT,itag INTEGER,container TEXT,source TEXT," +
                            "updated_ms INTEGER,account_id TEXT NOT NULL DEFAULT '',synced INTEGER NOT NULL DEFAULT 0," +
                            "bytes INTEGER NOT NULL DEFAULT 0,track_key TEXT NOT NULL DEFAULT ''," +
                            "PRIMARY KEY(video,track_key,itag,source))",
            "INSERT INTO audio_tracks SELECT video,itag,container,source,updated_ms," +
                            "account_id,synced,bytes,'' FROM old_audio_tracks",
            "DROP TABLE old_audio_tracks",
            "CREATE INDEX by_audio_updated ON audio_tracks(updated_ms DESC)"
    };
}
