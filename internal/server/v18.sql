CREATE TABLE IF NOT EXISTS ical_feeds(
 id TEXT PRIMARY KEY,calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
 user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,name TEXT NOT NULL,
 url TEXT NOT NULL,host TEXT NOT NULL,zone TEXT NOT NULL,
 version INTEGER NOT NULL DEFAULT 1,last_at INTEGER NOT NULL DEFAULT 0,next_at INTEGER NOT NULL,
 error TEXT NOT NULL DEFAULT '',attempt INTEGER NOT NULL DEFAULT 0,body_hash BLOB,
 UNIQUE(calendar_id,user_id,url));
CREATE INDEX IF NOT EXISTS ical_due ON ical_feeds(next_at);
CREATE VIEW IF NOT EXISTS expired_ical AS SELECT id FROM ical_feeds f WHERE NOT EXISTS(
 SELECT 1 FROM access_paths a WHERE a.calendar_id=f.calendar_id AND a.user_id=f.user_id AND a.rank>=2);
CREATE TRIGGER IF NOT EXISTS ical_disable AFTER INSERT ON disabled_users BEGIN
 DELETE FROM ical_feeds WHERE user_id=NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS ical_revoke_0 AFTER DELETE ON grants BEGIN
 DELETE FROM ical_feeds WHERE id IN (SELECT id FROM expired_ical);
END;
CREATE TRIGGER IF NOT EXISTS ical_revoke_1 AFTER UPDATE ON grants BEGIN
 DELETE FROM ical_feeds WHERE id IN (SELECT id FROM expired_ical);
END;
CREATE TRIGGER IF NOT EXISTS ical_revoke_2 AFTER DELETE ON members BEGIN
 DELETE FROM ical_feeds WHERE id IN (SELECT id FROM expired_ical);
END;
CREATE TRIGGER IF NOT EXISTS ical_revoke_3 AFTER UPDATE ON members BEGIN
 DELETE FROM ical_feeds WHERE id IN (SELECT id FROM expired_ical);
END;
CREATE TRIGGER IF NOT EXISTS ical_revoke_4 AFTER UPDATE OF team,person ON calendars BEGIN
 DELETE FROM ical_feeds WHERE id IN (SELECT id FROM expired_ical);
END;
PRAGMA user_version=18;
