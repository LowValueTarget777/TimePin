-- Never use the bearer secret (or its digest) as the public device identifier.
CREATE TABLE IF NOT EXISTS session_devices (
 digest BLOB PRIMARY KEY NOT NULL REFERENCES sessions(digest) ON DELETE CASCADE,
 id TEXT NOT NULL UNIQUE, name TEXT NOT NULL,
 created INTEGER NOT NULL, last_used INTEGER NOT NULL
);
DELETE FROM sessions WHERE expires <= unixepoch();
-- v20 stored only a fixed 30-day deadline. Do not grant another 90 days
-- from migration or resurrect an expired login. Replaying the DDL is safe.
UPDATE sessions SET expires=expires+60*86400
 WHERE NOT EXISTS (SELECT 1 FROM session_devices d WHERE d.digest=sessions.digest);
INSERT INTO session_devices
 SELECT digest,lower(hex(randomblob(16))),'旧版客户端',expires-90*86400,expires-90*86400
 FROM sessions s WHERE NOT EXISTS (SELECT 1 FROM session_devices d WHERE d.digest=s.digest);
PRAGMA user_version=21;
