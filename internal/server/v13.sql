CREATE TABLE IF NOT EXISTS calendar_activity (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE,
 actor TEXT NOT NULL, kind TEXT NOT NULL, event_id TEXT NOT NULL, title TEXT NOT NULL,
 previous TEXT, current TEXT, at INTEGER NOT NULL DEFAULT (unixepoch())
);
CREATE INDEX IF NOT EXISTS activity_calendar_seq ON calendar_activity(calendar_id,seq DESC);
CREATE INDEX IF NOT EXISTS activity_at ON calendar_activity(at);
CREATE TRIGGER IF NOT EXISTS activity_expiry AFTER INSERT ON calendar_activity WHEN NEW.seq % 256 = 0 BEGIN
 DELETE FROM calendar_activity WHERE at<unixepoch()-1209600;
END;
CREATE TABLE IF NOT EXISTS calendar_labels (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE, id TEXT NOT NULL, name TEXT NOT NULL,
 color TEXT NOT NULL, version INTEGER NOT NULL, UNIQUE(calendar_id,id)
);
CREATE TABLE IF NOT EXISTS calendar_memos (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE, id TEXT NOT NULL,
 creator_id TEXT NOT NULL, title TEXT NOT NULL, notes TEXT NOT NULL, version INTEGER NOT NULL, UNIQUE(calendar_id,id)
);
CREATE INDEX IF NOT EXISTS memo_list ON calendar_memos(calendar_id,seq DESC);
CREATE INDEX IF NOT EXISTS label_page ON calendar_labels(calendar_id,seq DESC);
CREATE TABLE IF NOT EXISTS event_posts (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL, event_id TEXT NOT NULL, id TEXT NOT NULL,
 actor TEXT NOT NULL, text TEXT NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, bytes INTEGER NOT NULL, data BLOB,
 at INTEGER NOT NULL DEFAULT (unixepoch()), UNIQUE(calendar_id,event_id,id),
 FOREIGN KEY(calendar_id,event_id) REFERENCES events(calendar_id,event_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS thread_list ON event_posts(calendar_id,event_id,seq DESC);
CREATE TABLE IF NOT EXISTS notification_preferences (
 user_id TEXT PRIMARY KEY REFERENCES users ON DELETE CASCADE, participants_only INTEGER NOT NULL, digest_time TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS workspace_receipts (
 actor TEXT NOT NULL REFERENCES users ON DELETE CASCADE, op_id TEXT NOT NULL, hash BLOB NOT NULL, result BLOB NOT NULL,
 calendar_id TEXT REFERENCES calendars ON DELETE CASCADE, required_rank INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(actor,op_id)
);
-- A compact projection keeps full record JSON and attachment payloads off the search path.
CREATE TABLE IF NOT EXISTS workspace_search (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, calendar_id TEXT NOT NULL, event_id TEXT NOT NULL,
 live INTEGER NOT NULL, terms TEXT NOT NULL, label TEXT NOT NULL, people TEXT NOT NULL,
 UNIQUE(calendar_id,event_id),
 FOREIGN KEY(calendar_id,event_id) REFERENCES events(calendar_id,event_id) ON DELETE CASCADE
);
CREATE INDEX IF NOT EXISTS workspace_search_cal ON workspace_search(calendar_id,seq DESC) WHERE live=1;
CREATE INDEX IF NOT EXISTS workspace_search_label ON workspace_search(calendar_id,label,seq DESC) WHERE live=1;
CREATE VIEW IF NOT EXISTS workspace_search_source AS
 SELECT calendar_id,event_id,live,
 lower(coalesce(json_extract(CAST(record AS TEXT),'$.event.title'),'') || char(0) ||
       coalesce(json_extract(CAST(record AS TEXT),'$.event.location'),'') || char(0) ||
       coalesce(json_extract(CAST(record AS TEXT),'$.event.notes'),'') || char(0) ||
       coalesce(json_extract(CAST(record AS TEXT),'$.event.url'),'')) terms,
 coalesce(json_extract(CAST(record AS TEXT),'$.event.labelId'),'') label,
 coalesce(json_extract(CAST(record AS TEXT),'$.event.participants'),'[]') people
 FROM events;
INSERT OR IGNORE INTO workspace_search(calendar_id,event_id,live,terms,label,people)
 SELECT s.* FROM workspace_search_source s JOIN events e USING(calendar_id,event_id)
 ORDER BY coalesce(json_extract(CAST(e.record AS TEXT),'$.addedAt'),0),e.calendar_id,e.event_id;
CREATE TRIGGER IF NOT EXISTS workspace_search_insert AFTER INSERT ON events BEGIN
 INSERT INTO workspace_search(calendar_id,event_id,live,terms,label,people)
 SELECT * FROM workspace_search_source WHERE calendar_id=NEW.calendar_id AND event_id=NEW.event_id;
END;
CREATE TRIGGER IF NOT EXISTS workspace_search_update AFTER UPDATE OF record ON events WHEN NEW.record<>OLD.record BEGIN
 UPDATE workspace_search SET (live,terms,label,people)=
 (SELECT live,terms,label,people FROM workspace_search_source WHERE calendar_id=NEW.calendar_id AND event_id=NEW.event_id)
 WHERE calendar_id=NEW.calendar_id AND event_id=NEW.event_id;
END;
PRAGMA user_version=13;
