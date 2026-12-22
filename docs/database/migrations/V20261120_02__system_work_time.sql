-- 已确认的整机工作区间及其并集。区间端点为 UTC epoch 毫秒，业务日期为北京时间。
CREATE TABLE IF NOT EXISTS system_work_total (
  system_id BIGINT NOT NULL,
  work_ms BIGINT NOT NULL DEFAULT 0,
  first_evidence_ms BIGINT NULL,
  last_evidence_ms BIGINT NULL,
  PRIMARY KEY (system_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_cursor (
  system_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  session_key VARCHAR(180) NOT NULL,
  last_sequence BIGINT NOT NULL,
  observed_ms BIGINT NOT NULL,
  work_state VARCHAR(16) NOT NULL,
  PRIMARY KEY (system_id,source_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_day (
  system_id BIGINT NOT NULL,
  business_date DATE NOT NULL,
  work_ms BIGINT NOT NULL,
  PRIMARY KEY (system_id,business_date)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_interval (
  system_id BIGINT NOT NULL,
  business_date DATE NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  PRIMARY KEY (system_id,business_date,start_ms),
  KEY ix_system_work_interval_end (system_id,business_date,end_ms,start_ms),
  CONSTRAINT ck_system_work_interval CHECK (start_ms<end_ms)
) ENGINE=InnoDB;
