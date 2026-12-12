-- Candidate IDs only. Existing workspace_search remains authoritative for
-- calendar membership, exact substrings, separators, live state and ordering.
CREATE VIRTUAL TABLE IF NOT EXISTS workspace_tri USING fts5(
 terms, content='', contentless_delete=1, tokenize='trigram case_sensitive 1', detail=none
);
INSERT OR REPLACE INTO workspace_tri(rowid,terms) SELECT seq,terms FROM workspace_search WHERE live=1;
CREATE TRIGGER IF NOT EXISTS search_tri_insert AFTER INSERT ON workspace_search WHEN NEW.live=1 BEGIN
 INSERT INTO workspace_tri(rowid,terms) VALUES(NEW.seq,NEW.terms);
END;
CREATE TRIGGER IF NOT EXISTS search_tri_update AFTER UPDATE OF terms,live ON workspace_search
 WHEN NEW.live<>OLD.live OR NEW.terms<>OLD.terms BEGIN
 DELETE FROM workspace_tri WHERE rowid=OLD.seq;
 INSERT INTO workspace_tri(rowid,terms) SELECT NEW.seq,NEW.terms WHERE NEW.live=1;
END;
CREATE TRIGGER IF NOT EXISTS search_tri_drop AFTER DELETE ON workspace_search WHEN OLD.live=1 BEGIN
 DELETE FROM workspace_tri WHERE rowid=OLD.seq;
END;
PRAGMA user_version=20;
