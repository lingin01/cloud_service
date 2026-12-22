-- MySQL 8. Before running, drain the automatic rounds and manual work segments, stop legacy
-- writers, and reconcile system_work_total with the already recorded day and interval amounts.
ALTER TABLE site_system
  ADD COLUMN work_timing_cutover_ms BIGINT NOT NULL DEFAULT 0 COMMENT 'Unix milliseconds at which the new timing rule begins',
  ADD COLUMN legacy_work_baseline_ms BIGINT NOT NULL DEFAULT 0 COMMENT 'Previously credited system work at the timing cutover';

-- Capture the same UTC instant for every existing system. New system rows default to the new rule.
SET @work_timing_cutover_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED);
UPDATE site_system s LEFT JOIN system_work_total t ON t.system_id=s.id
SET s.work_timing_cutover_ms=@work_timing_cutover_ms,s.legacy_work_baseline_ms=COALESCE(t.work_ms,0);

-- Existing runs keep their timing basis unset until reliable evidence supports a separate backfill.
ALTER TABLE run_record
  ADD COLUMN motion_timing_basis VARCHAR(24) NULL COMMENT 'CONFIRMED_MOTION only for settled runs with verified up and down movements';

CREATE TABLE system_work_settlement (
  system_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  settlement_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  segment_key VARCHAR(180) NOT NULL,
  run_id BIGINT NULL,
  motion_ms BIGINT NULL,
  interval_snapshot JSON NOT NULL,
  settled_at DATETIME(3) NOT NULL,
  PRIMARY KEY (system_id,source_id,settlement_type,segment_key),
  UNIQUE KEY uk_work_settlement_run (run_id),
  CONSTRAINT ck_work_settlement_type CHECK (
    (settlement_type='AUTOMATIC' AND run_id IS NOT NULL AND motion_ms IS NOT NULL)
    OR (settlement_type='MANUAL' AND run_id IS NULL AND motion_ms IS NULL)),
  CONSTRAINT ck_work_settlement_motion CHECK (motion_ms IS NULL OR motion_ms>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
