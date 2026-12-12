-- The room's calendar is the consent boundary. Removing it deletes settings and polls.
CREATE TABLE IF NOT EXISTS availability_preferences (
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    version INTEGER NOT NULL,
    PRIMARY KEY(calendar_id,user_id)
);
CREATE TABLE IF NOT EXISTS availability_sources (
    calendar_id TEXT NOT NULL,
    user_id TEXT NOT NULL,
    source_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    PRIMARY KEY(calendar_id,user_id,source_id),
    FOREIGN KEY(calendar_id,user_id) REFERENCES availability_preferences(calendar_id,user_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS availability_by_source ON availability_sources(source_id);
CREATE INDEX IF NOT EXISTS availability_by_member ON availability_sources(user_id);

-- Require a currently active member with both current grants. Never persist busy slots.
CREATE VIEW IF NOT EXISTS active_availability AS
SELECT s.calendar_id,s.user_id,s.source_id FROM availability_sources s
WHERE NOT EXISTS(SELECT 1 FROM disabled_users d WHERE d.user_id=s.user_id)
  AND EXISTS(SELECT 1 FROM access_paths a WHERE a.user_id=s.user_id AND a.calendar_id=s.calendar_id)
  AND EXISTS(SELECT 1 FROM access_paths a WHERE a.user_id=s.user_id AND a.calendar_id=s.source_id);

-- Removing the last access path must also withdraw consent. Otherwise rejoining
-- a team or regaining a source could silently turn an old preference back on.
CREATE VIEW IF NOT EXISTS expired_availability AS
SELECT s.rowid AS row_id,s.calendar_id,s.user_id,s.source_id FROM availability_sources s
WHERE NOT EXISTS(SELECT 1 FROM access_paths a WHERE a.user_id=s.user_id AND a.calendar_id=s.calendar_id)
   OR NOT EXISTS(SELECT 1 FROM access_paths a WHERE a.user_id=s.user_id AND a.calendar_id=s.source_id);
CREATE TRIGGER IF NOT EXISTS availability_leave AFTER DELETE ON members BEGIN
    UPDATE availability_preferences SET version=version+1 WHERE user_id=OLD.user_id
        AND calendar_id IN (SELECT calendar_id FROM expired_availability WHERE user_id=OLD.user_id);
    DELETE FROM availability_sources WHERE rowid IN (SELECT row_id FROM expired_availability WHERE user_id=OLD.user_id);
END;
CREATE TRIGGER IF NOT EXISTS availability_revoke AFTER DELETE ON grants BEGIN
    UPDATE availability_preferences SET version=version+1 WHERE (calendar_id,user_id) IN
        (SELECT calendar_id,user_id FROM expired_availability WHERE OLD.calendar_id IN (calendar_id,source_id));
    DELETE FROM availability_sources WHERE rowid IN
        (SELECT row_id FROM expired_availability WHERE OLD.calendar_id IN (calendar_id,source_id));
END;
CREATE TRIGGER IF NOT EXISTS availability_disable AFTER INSERT ON disabled_users BEGIN
    UPDATE availability_preferences SET version=version+1 WHERE user_id=NEW.user_id;
    DELETE FROM availability_sources WHERE user_id=NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS availability_remove_source BEFORE DELETE ON calendars BEGIN
    UPDATE availability_preferences SET version=version+1 WHERE (calendar_id,user_id) IN
        (SELECT calendar_id,user_id FROM availability_sources WHERE source_id=OLD.id);
END;

CREATE TABLE IF NOT EXISTS calendar_polls (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    id TEXT NOT NULL UNIQUE,
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    creator_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    title TEXT NOT NULL,
    dates TEXT NOT NULL,
    closed INTEGER NOT NULL DEFAULT 0,
    version INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS calendar_poll_page ON calendar_polls(calendar_id, seq DESC);
CREATE TABLE IF NOT EXISTS calendar_votes (
    poll_id TEXT NOT NULL REFERENCES calendar_polls(id) ON DELETE CASCADE,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    dates TEXT NOT NULL,
    PRIMARY KEY(poll_id,user_id)
);
