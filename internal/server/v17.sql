CREATE TABLE IF NOT EXISTS event_reads (
 calendar_id TEXT NOT NULL,event_id TEXT NOT NULL,user_id TEXT NOT NULL REFERENCES users,
 version INTEGER NOT NULL,PRIMARY KEY(calendar_id,event_id,user_id),
 FOREIGN KEY(calendar_id,event_id) REFERENCES events ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS shift_swaps (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL UNIQUE,
 calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE,
 requester TEXT NOT NULL REFERENCES users, participant TEXT NOT NULL REFERENCES users,
 event_id TEXT NOT NULL, other_event TEXT NOT NULL, first_version INTEGER NOT NULL, other_version INTEGER NOT NULL,
 title TEXT NOT NULL, other_title TEXT NOT NULL, day TEXT NOT NULL, other_day TEXT NOT NULL,
 status TEXT NOT NULL DEFAULT 'pending'
);
CREATE INDEX IF NOT EXISTS swaps_by_date ON shift_swaps(calendar_id,seq DESC);
CREATE UNIQUE INDEX IF NOT EXISTS pending_swaps ON shift_swaps(calendar_id,requester,participant,event_id,other_event,first_version,other_version) WHERE status='pending';
CREATE TRIGGER IF NOT EXISTS swap_on_revoke AFTER DELETE ON grants BEGIN
 UPDATE shift_swaps SET status='canceled' WHERE calendar_id=OLD.calendar_id AND status='pending'
 AND (requester NOT IN (SELECT user_id FROM access_paths WHERE calendar_id=OLD.calendar_id)
   OR participant NOT IN (SELECT user_id FROM access_paths WHERE calendar_id=OLD.calendar_id));
END;
CREATE TRIGGER IF NOT EXISTS swap_on_leave AFTER DELETE ON members BEGIN
 UPDATE shift_swaps SET status='canceled' WHERE OLD.user_id IN (requester,participant) AND status='pending'
 AND calendar_id NOT IN (SELECT calendar_id FROM access_paths WHERE user_id=OLD.user_id);
END;
CREATE TRIGGER IF NOT EXISTS swap_disable AFTER INSERT ON disabled_users BEGIN
 UPDATE shift_swaps SET status='canceled' WHERE NEW.user_id IN (requester,participant) AND status='pending';
END;
PRAGMA user_version=17;
