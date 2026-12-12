-- One policy per instance. Existing snapshots stay manual. Slot survives a crash
-- between a verified file rename and its registration in console_backups.
CREATE TABLE IF NOT EXISTS backup_schedule (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    enabled INTEGER NOT NULL DEFAULT 0 CHECK (enabled IN (0,1)),
    clock TEXT NOT NULL DEFAULT '02:30',
    zone TEXT NOT NULL DEFAULT 'Asia/Shanghai',
    retention INTEGER NOT NULL DEFAULT 7 CHECK (retention BETWEEN 1 AND 365),
    slot TEXT NOT NULL DEFAULT '',
    next_at INTEGER NOT NULL DEFAULT 0,
    last_at INTEGER NOT NULL DEFAULT 0,
    last_file TEXT NOT NULL DEFAULT '',
    last_error TEXT NOT NULL DEFAULT ''
);
INSERT OR IGNORE INTO backup_schedule(singleton) VALUES(1);
