CREATE TABLE IF NOT EXISTS event_versions (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL, event_id TEXT NOT NULL,
 actor TEXT NOT NULL, at INTEGER NOT NULL DEFAULT (unixepoch()), record BLOB NOT NULL,
 removal INTEGER NOT NULL, replaced_version INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS versions_event ON event_versions(calendar_id,event_id,seq DESC);
CREATE INDEX IF NOT EXISTS versions_removed ON event_versions(calendar_id,seq DESC) WHERE removal=1;
CREATE INDEX IF NOT EXISTS versions_age ON event_versions(at);
CREATE TRIGGER IF NOT EXISTS versions_expiry AFTER INSERT ON event_versions WHEN NEW.seq % 128=0 BEGIN
 DELETE FROM event_versions WHERE at<=unixepoch()-2592000;
END;
CREATE TABLE IF NOT EXISTS calendar_bin (
 id TEXT PRIMARY KEY, name TEXT NOT NULL, color TEXT NOT NULL, person TEXT, team TEXT,
 revision TEXT NOT NULL, deleted_at INTEGER NOT NULL DEFAULT (unixepoch()), events INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS bin_age ON calendar_bin(deleted_at DESC,id);
PRAGMA user_version=14;
