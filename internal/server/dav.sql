-- DAV clients control the URL segment and VEVENT UID independently. Native
-- records use event_id.ics and event_id@timepin without a mapping.
CREATE TABLE IF NOT EXISTS dav_objects (
    calendar_id TEXT NOT NULL REFERENCES calendars(id) ON DELETE CASCADE,
    event_id TEXT NOT NULL,
    resource TEXT NOT NULL,
    uid TEXT NOT NULL,
    PRIMARY KEY(calendar_id,event_id),
    UNIQUE(calendar_id,resource),
    UNIQUE(calendar_id,uid)
);
