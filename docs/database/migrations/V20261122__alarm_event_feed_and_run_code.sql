-- MySQL 8. Apply once to the target history schema while runtime writers are stopped.
-- Keep the existing association columns so a deployment can roll back the application.
ALTER TABLE site_system
  ADD COLUMN alarm_change_sequence BIGINT NOT NULL DEFAULT 0 COMMENT 'Committed alarm cursor for this system';

ALTER TABLE alarm_event
  ADD COLUMN run_code VARCHAR(64) NULL COMMENT 'Public code of the confirmed automatic run that first triggered the alarm',
  ADD COLUMN opened_change_sequence BIGINT NULL COMMENT 'Committed OPENED cursor; null for pre-cutover rows',
  ADD COLUMN ended_change_sequence BIGINT NULL COMMENT 'Committed ENDED cursor; null for pre-cutover endings',
  ADD KEY ix_alarm_public_run (system_id,run_code),
  ADD UNIQUE KEY uk_alarm_open_sequence (system_id,opened_change_sequence),
  ADD UNIQUE KEY uk_alarm_end_sequence (system_id,ended_change_sequence);

-- Only a proved trigger identity in the same system qualifies. Legacy participation arrays are unused.
UPDATE alarm_event e
LEFT JOIN run_record by_id ON by_id.id=e.run_id_at_trigger AND by_id.system_id=e.system_id
LEFT JOIN run_record by_key ON by_key.system_id=e.system_id
  AND by_key.record_key=JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.recordCode'))
JOIN run_record confirmed ON confirmed.id=COALESCE(by_id.id,by_key.id) AND confirmed.system_id=e.system_id
SET e.run_code=confirmed.run_code
WHERE e.run_code IS NULL
  AND (e.run_id_at_trigger IS NULL OR by_id.id IS NOT NULL)
  AND (by_id.id IS NULL
    OR JSON_EXTRACT(e.event_snapshot,'$.recordCode') IS NULL
    OR JSON_TYPE(JSON_EXTRACT(e.event_snapshot,'$.recordCode'))='NULL'
    OR by_id.record_key=JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.recordCode')))
  AND confirmed.state='ENDED' AND confirmed.runtime_pending_owner IS NULL
  AND confirmed.voided_at IS NULL AND COALESCE(confirmed.operation_mode,1)=1;

-- External archival SQL can void a run. Its alarms and lifecycle cursors are retained.
CREATE TRIGGER trg_run_void_alarm_association AFTER UPDATE ON run_record FOR EACH ROW
UPDATE alarm_event e SET e.run_code=NULL
WHERE OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL
  AND e.system_id=OLD.system_id AND e.run_code=OLD.run_code;
