-- MySQL 8. Apply after _02 and _03 with the old cycle writer stopped.
-- A migration alone must never attest that the history was reconciled.
ALTER TABLE site_system
  ADD COLUMN trend_backfill_verified_at DATETIME(3) NULL COMMENT 'UTC reconciliation time for the first public trend backfill',
  ADD COLUMN trend_history_revision BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT 'Fence for concurrent historical reconciliation',
  ADD COLUMN trend_history_importing TINYINT NOT NULL DEFAULT 0 COMMENT 'An operator has opened an old-history import',
  ADD CONSTRAINT ck_trend_history_importing CHECK (trend_history_importing IN (0,1));

-- _03 still owns requeuing the affected periods. This trigger only advances the evidence fence.
CREATE TRIGGER trg_run_trend_revision AFTER UPDATE ON run_record FOR EACH ROW
UPDATE site_system SET trend_history_revision=trend_history_revision+1
WHERE id=OLD.system_id AND OLD.state='ENDED' AND OLD.runtime_pending_owner IS NULL
  AND NOT (OLD.voided_at <=> NEW.voided_at);
