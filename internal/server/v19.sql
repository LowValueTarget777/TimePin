CREATE TABLE IF NOT EXISTS assistant_preferences(
 user_id TEXT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
 enabled INTEGER NOT NULL CHECK(enabled IN(0,1)),
 text TEXT NOT NULL CHECK(length(text)<=1000 AND (enabled OR text='')),
 version INTEGER NOT NULL CHECK(version>0)
);
PRAGMA user_version=19;
