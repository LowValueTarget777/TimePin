CREATE TABLE IF NOT EXISTS shift_templates (
 seq INTEGER PRIMARY KEY AUTOINCREMENT,
 calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE,
 id TEXT NOT NULL, version INTEGER NOT NULL, payload BLOB NOT NULL,
 UNIQUE(calendar_id,id)
);
CREATE INDEX IF NOT EXISTS shift_calendar ON shift_templates(calendar_id,seq DESC) WHERE version>0;
CREATE INDEX IF NOT EXISTS shift_days ON events(calendar_id,last_day,first_day)
 WHERE live=1 AND json_type(CAST(record AS TEXT),'$.event.shift')='object';
PRAGMA user_version=15;
