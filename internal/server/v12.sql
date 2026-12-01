-- UPSERT preserved the original event rowid. Old batch inserts iterated a Go map;
-- anchor the batch at its first event and recover input order from the receipt.
CREATE TEMP TABLE legacy_additions (cal TEXT, id TEXT, ord INTEGER, PRIMARY KEY(cal,id));
WITH created AS (
 SELECT r.rowid receipt, e.calendar_id cal, e.event_id id, e.rowid original,
        json_extract(j.value,'$.index') idx
 FROM receipts r, json_each(CAST(r.body AS TEXT),'$.rows') j
 JOIN events e ON e.calendar_id=r.calendar_id AND e.event_id=json_extract(j.value,'$.eventId')
 WHERE json_extract(j.value,'$.outcome')='created' AND json_extract(j.value,'$.baseVersion')=0
)
INSERT INTO legacy_additions
 SELECT cal,id,8192*min(original) OVER (PARTITION BY receipt)+idx FROM created;
UPDATE events SET record=CAST(json_set(CAST(record AS TEXT),'$.addedAt',
 coalesce((SELECT ord FROM legacy_additions WHERE cal=events.calendar_id AND id=events.event_id),rowid*8192)) AS BLOB)
 WHERE json_extract(CAST(record AS TEXT),'$.addedAt') IS NULL;
DROP TABLE legacy_additions;
PRAGMA user_version=12;
