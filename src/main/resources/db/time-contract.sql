-- 新建库时间契约。只在无业务事实的空库设置北京时间；已有数据使用专用迁移。
CREATE TABLE IF NOT EXISTS cleaning_time_contract (
    id TINYINT NOT NULL PRIMARY KEY,
    zone_id VARCHAR(32) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
INSERT INTO cleaning_time_contract(id,zone_id)
SELECT 1,'Asia/Shanghai'
WHERE NOT EXISTS (SELECT 1 FROM cleaning_run_record)
  AND NOT EXISTS (SELECT 1 FROM cleaning_up_sample)
  AND NOT EXISTS (SELECT 1 FROM cleaning_exception_event)
  AND NOT EXISTS (SELECT 1 FROM cleaning_export_task)
  AND NOT EXISTS (SELECT 1 FROM cleaning_operation_audit)
  AND NOT EXISTS (SELECT 1 FROM cleaning_runtime_checkpoint)
  AND NOT EXISTS (SELECT 1 FROM cleaning_run_winch_day)
  AND NOT EXISTS (SELECT 1 FROM cleaning_run_system_day)
  AND NOT EXISTS (SELECT 1 FROM cleaning_period_summary)
  AND NOT EXISTS (SELECT 1 FROM cleaning_height_bucket)
  AND NOT EXISTS (SELECT 1 FROM cleaning_system WHERE COALESCE(settings_saved_version,0)>0)
  AND NOT EXISTS (SELECT 1 FROM cleaning_winch WHERE COALESCE(threshold_saved_version,0)>0)
ON DUPLICATE KEY UPDATE id=cleaning_time_contract.id;
