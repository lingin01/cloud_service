-- 在部署使用 deleted 过滤的后端前执行。保留现有作废触发器和所有历史关联。
SET @run_visibility_ddl = IF(
    EXISTS(SELECT 1 FROM information_schema.columns
           WHERE table_schema=DATABASE() AND table_name='run_record' AND column_name='deleted'),
    'SELECT 1',
    'ALTER TABLE run_record ADD COLUMN deleted TINYINT NOT NULL DEFAULT 0 COMMENT ''逻辑隐藏，1 隐藏，0 正常'', ADD CONSTRAINT ck_run_deleted_flag CHECK (deleted IN (0,1))'
);
PREPARE run_visibility_ddl FROM @run_visibility_ddl;
EXECUTE run_visibility_ddl;
DEALLOCATE PREPARE run_visibility_ddl;

DROP TRIGGER IF EXISTS trg_run_visibility_rollup;
CREATE TRIGGER trg_run_visibility_rollup AFTER UPDATE ON run_record FOR EACH ROW
UPDATE period_run_summary p SET p.requested_version=GREATEST(p.requested_version,p.computed_version)+1,
    p.actual_height_rebuild_pending=1
WHERE OLD.deleted<>NEW.deleted AND OLD.runtime_pending_owner IS NULL
  AND p.system_id=OLD.system_id
  AND p.period_start<=DATE(DATE_ADD(OLD.observed_through,INTERVAL 8 HOUR))
  AND p.period_end>DATE(DATE_ADD(OLD.started_at,INTERVAL 8 HOUR))
  AND (p.period_type='DAY' OR p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR)));

DROP TRIGGER IF EXISTS trg_run_visibility_revision;
CREATE TRIGGER trg_run_visibility_revision AFTER UPDATE ON run_record FOR EACH ROW
UPDATE site_system SET trend_history_revision=trend_history_revision+1
WHERE id=OLD.system_id AND OLD.runtime_pending_owner IS NULL AND OLD.deleted<>NEW.deleted;
