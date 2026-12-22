-- MySQL 8.0. Run after the work-timing settlement migration and with writers stopped.
CREATE TABLE IF NOT EXISTS system_work_period (
  system_id BIGINT NOT NULL,
  period_type VARCHAR(16) NOT NULL,
  period_start DATE NOT NULL,
  period_end DATE NOT NULL,
  work_ms BIGINT NULL,
  requested_version BIGINT NOT NULL DEFAULT 1,
  computed_version BIGINT NOT NULL DEFAULT 0,
  computed_at DATETIME(3) NULL,
  PRIMARY KEY (system_id,period_type,period_start),
  CONSTRAINT ck_system_work_period_range CHECK (period_start < period_end),
  CONSTRAINT ck_system_work_period_type CHECK (period_type IN ('DAY','MONTH','QUARTER','HALF_YEAR','YEAR'))
) ENGINE=InnoDB;

-- Queue periods represented by the existing settled day totals. No runtime history is rewritten.
INSERT INTO system_work_period(system_id,period_type,period_start,period_end)
SELECT DISTINCT system_id,period_type,period_start,
    CASE period_type
        WHEN 'DAY' THEN DATE_ADD(period_start,INTERVAL 1 DAY)
        WHEN 'MONTH' THEN DATE_ADD(period_start,INTERVAL 1 MONTH)
        WHEN 'QUARTER' THEN DATE_ADD(period_start,INTERVAL 3 MONTH)
        WHEN 'HALF_YEAR' THEN DATE_ADD(period_start,INTERVAL 6 MONTH)
        ELSE DATE_ADD(period_start,INTERVAL 1 YEAR)
    END
FROM (
    SELECT system_id,'DAY' period_type,business_date period_start FROM system_work_day
    UNION ALL
    SELECT system_id,'MONTH',DATE_SUB(business_date,INTERVAL (DAYOFMONTH(business_date)-1) DAY) FROM system_work_day
    UNION ALL
    SELECT system_id,'QUARTER',DATE_ADD(MAKEDATE(YEAR(business_date),1),INTERVAL ((QUARTER(business_date)-1)*3) MONTH) FROM system_work_day
    UNION ALL
    SELECT system_id,'HALF_YEAR',DATE_ADD(MAKEDATE(YEAR(business_date),1),INTERVAL (IF(MONTH(business_date)<7,0,6)) MONTH) FROM system_work_day
    UNION ALL
    SELECT system_id,'YEAR',MAKEDATE(YEAR(business_date),1) FROM system_work_day
) AS periods
ON DUPLICATE KEY UPDATE requested_version=system_work_period.requested_version+1;
