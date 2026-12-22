-- MySQL 8. Apply once after V20261118_02__run_commit_recovery.sql.
-- Register the dates of confirmed automatic runs and their measured representative rows.
INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,requested_version,computed_version)
SELECT date_set.system_id,'DAY',date_set.business_date,DATE_ADD(date_set.business_date,INTERVAL 1 DAY),
       UTC_TIMESTAMP(3),'DAILY_TREND_ROLLUP',1,0
FROM (
    SELECT r.system_id,DATE(DATE_ADD(r.started_at,INTERVAL 8 HOUR)) business_date
    FROM run_record r
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
    UNION DISTINCT
    SELECT r.system_id,DATE(DATE_ADD(r.observed_through,INTERVAL 8 HOUR))
    FROM run_record r
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
    UNION DISTINCT
    SELECT f.system_id,DATE(DATE_ADD(f.sampled_at,INTERVAL 8 HOUR))
    FROM component_sample f JOIN run_record r ON r.id=f.run_id AND r.system_id=f.system_id
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
      AND f.batch_anchor=1 AND f.selection_mask<>0 AND f.sample_origin='MEASURED'
) AS date_set
ON DUPLICATE KEY UPDATE requested_version=GREATEST(requested_version,computed_version+1);

-- During backfill the dependent periods also advertise that a committed version is pending.
INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,requested_version,computed_version)
SELECT bucket.system_id,bucket.kind,bucket.start_day,
       CASE bucket.kind WHEN 'MONTH' THEN DATE_ADD(bucket.start_day,INTERVAL 1 MONTH)
                        WHEN 'QUARTER' THEN DATE_ADD(bucket.start_day,INTERVAL 3 MONTH)
                        WHEN 'HALF_YEAR' THEN DATE_ADD(bucket.start_day,INTERVAL 6 MONTH)
                        ELSE DATE_ADD(bucket.start_day,INTERVAL 1 YEAR) END,
       UTC_TIMESTAMP(3),'DAILY_TREND_ROLLUP',1,0
FROM (
    SELECT DISTINCT p.system_id,k.kind,CASE k.kind
        WHEN 'MONTH' THEN DATE_SUB(p.period_start,INTERVAL (DAYOFMONTH(p.period_start)-1) DAY)
        WHEN 'QUARTER' THEN DATE_ADD(MAKEDATE(YEAR(p.period_start),1),INTERVAL ((QUARTER(p.period_start)-1)*3) MONTH)
        WHEN 'HALF_YEAR' THEN DATE_ADD(MAKEDATE(YEAR(p.period_start),1),INTERVAL (IF(MONTH(p.period_start)>6,6,0)) MONTH)
        ELSE MAKEDATE(YEAR(p.period_start),1) END AS start_day
    FROM period_run_summary p CROSS JOIN (
        SELECT 'MONTH' kind UNION ALL SELECT 'QUARTER' UNION ALL SELECT 'HALF_YEAR' UNION ALL SELECT 'YEAR'
    ) k
    WHERE p.period_type='DAY' AND p.requested_version>p.computed_version
      AND p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR))
) bucket
ON DUPLICATE KEY UPDATE requested_version=GREATEST(requested_version,computed_version+1);

-- Archival SQL may void or restore a confirmed run outside the application.
CREATE TRIGGER trg_run_void_rollup AFTER UPDATE ON run_record FOR EACH ROW
UPDATE period_run_summary p SET p.requested_version=p.requested_version+1
WHERE NOT (OLD.voided_at <=> NEW.voided_at) AND OLD.state='ENDED' AND OLD.runtime_pending_owner IS NULL
  AND p.system_id=OLD.system_id
  AND p.period_start<=DATE(DATE_ADD(OLD.observed_through,INTERVAL 8 HOUR))
  AND p.period_end>DATE(DATE_ADD(OLD.started_at,INTERVAL 8 HOUR))
  AND (p.period_type='DAY' OR p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR)));

ALTER TABLE component_sample ADD INDEX ix_component_period_range (system_id,batch_anchor,sampled_at,run_id);
