-- No URL or signing key is stored in a rule or a delivery.
CREATE TABLE IF NOT EXISTS automation_rules (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, user_id TEXT NOT NULL REFERENCES users ON DELETE CASCADE,
 calendar_id TEXT NOT NULL REFERENCES calendars ON DELETE CASCADE, id TEXT NOT NULL,
 version INTEGER NOT NULL, payload TEXT NOT NULL, enabled INTEGER NOT NULL, kind TEXT NOT NULL,
 next_at INTEGER NOT NULL, UNIQUE(user_id,calendar_id,id)
);
CREATE INDEX IF NOT EXISTS rules_due ON automation_rules(next_at) WHERE enabled=1 AND next_at>0;
CREATE INDEX IF NOT EXISTS rules_change ON automation_rules(calendar_id) WHERE enabled=1 AND kind='change';
CREATE TABLE IF NOT EXISTS automation_log (
 seq INTEGER PRIMARY KEY AUTOINCREMENT, rule_seq INTEGER NOT NULL REFERENCES automation_rules ON DELETE CASCADE,
 version INTEGER NOT NULL, batch TEXT NOT NULL, delivery TEXT NOT NULL,
 at INTEGER NOT NULL, summary TEXT NOT NULL, total INTEGER NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
 due INTEGER NOT NULL DEFAULT 0, status TEXT NOT NULL DEFAULT 'pending',
 UNIQUE(rule_seq,batch)
);
CREATE UNIQUE INDEX IF NOT EXISTS delivery_key ON automation_log(delivery);
CREATE INDEX IF NOT EXISTS deliveries_due ON automation_log(due) WHERE status='pending';
CREATE INDEX IF NOT EXISTS deliveries_owner ON automation_log(rule_seq,seq DESC);

-- A batch receipt is inserted immediately before its event writes in the same transaction.
-- Participant/keyword filters apply to each event before grouping. Non-events have no snapshots.
CREATE TRIGGER IF NOT EXISTS queue_change AFTER INSERT ON calendar_activity
 WHEN (NEW.previous IS NOT NULL OR NEW.current IS NOT NULL) AND EXISTS(
 SELECT 1 FROM automation_rules WHERE calendar_id=NEW.calendar_id AND enabled=1 AND kind='change')
BEGIN
 INSERT INTO automation_log(rule_seq,version,batch,delivery,at,summary,total,due)
 SELECT r.seq,r.version,
 CASE WHEN NEW.kind IN ('import.commit','import.undo') THEN json_array(NEW.actor,NEW.kind,
  (SELECT operation_id FROM receipts WHERE calendar_id=NEW.calendar_id AND actor=NEW.actor ORDER BY rowid DESC LIMIT 1))
 ELSE 'change-'||NEW.seq END,lower(hex(randomblob(16))),NEW.at,
 (CASE WHEN NEW.current IS NULL THEN '删除' WHEN NEW.previous IS NULL THEN '新增' ELSE '修改' END)
 ||' · '||substr(json_extract(coalesce(NEW.current,NEW.previous),'$.span.start'),1,16)||' · '||substr(NEW.title,1,100),1,NEW.at
 FROM automation_rules r WHERE r.calendar_id=NEW.calendar_id AND r.enabled=1 AND r.kind='change'
 AND instr(lower(NEW.title),lower(json_extract(r.payload,'$.keyword')))>0
 AND (NOT json_extract(r.payload,'$.participantOnly') OR EXISTS(
  SELECT 1 FROM events e,json_each(CAST(e.record AS TEXT),'$.event.participants') p
  WHERE e.calendar_id=NEW.calendar_id AND e.event_id=NEW.event_id AND p.value=r.user_id))
 ON CONFLICT(rule_seq,batch) DO UPDATE SET total=total+1,summary=
  CASE WHEN total<3 THEN summary||char(10)||excluded.summary ELSE summary END;
END;
CREATE TRIGGER IF NOT EXISTS automation_retention AFTER INSERT ON automation_log
 WHEN NEW.seq%128=0 BEGIN
 DELETE FROM automation_log WHERE status!='pending' AND seq<NEW.seq-10000;
END;
CREATE TRIGGER IF NOT EXISTS automation_disable AFTER INSERT ON disabled_users BEGIN
 DELETE FROM automation_rules WHERE user_id=NEW.user_id;
END;
CREATE TRIGGER IF NOT EXISTS automation_revoke AFTER DELETE ON grants BEGIN
 DELETE FROM automation_rules WHERE calendar_id=OLD.calendar_id AND NOT EXISTS(
 SELECT 1 FROM access_paths a WHERE a.user_id=automation_rules.user_id AND a.calendar_id=OLD.calendar_id);
END;
CREATE TRIGGER IF NOT EXISTS automation_leave AFTER DELETE ON members BEGIN
 DELETE FROM automation_rules WHERE user_id=OLD.user_id AND NOT EXISTS(
 SELECT 1 FROM access_paths a WHERE a.calendar_id=automation_rules.calendar_id AND a.user_id=OLD.user_id);
END;
PRAGMA user_version=16;
