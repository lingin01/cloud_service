-- 按设备与采集帧保存展示总力。既有数据由单独的回补命令使用同一算法计算。
CREATE TABLE IF NOT EXISTS device_force_total (
  id BIGINT NOT NULL AUTO_INCREMENT,
  system_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  source_session VARCHAR(64) NOT NULL,
  sample_seq BIGINT NOT NULL,
  config_version_id BIGINT NOT NULL,
  mapping_version BIGINT NULL,
  read_group_key VARCHAR(100) NOT NULL,
  run_id BIGINT NULL,
  total_source VARCHAR(16) NOT NULL,
  sampled_at DATETIME(3) NOT NULL,
  direction VARCHAR(16) NOT NULL,
  segment_id VARCHAR(64) NULL,
  height_m DECIMAL(12,2) NULL,
  speed_mpm DECIMAL(12,1) NULL,
  display_kg DECIMAL(26,6) NULL,
  quality VARCHAR(16) NOT NULL,
  device_name VARCHAR(100) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_device_force_frame (system_id,device_id,source_id,source_session,sample_seq,total_source),
  KEY ix_device_force_time (system_id,sampled_at,id),
  KEY ix_device_force_run (run_id,sampled_at,id),
  CONSTRAINT ck_device_force_source CHECK (total_source IN ('SENSOR_TOTAL','SERVO_TOTAL')),
  CONSTRAINT ck_device_force_value CHECK ((quality='GOOD' AND display_kg IS NOT NULL)
    OR (quality='MISSING' AND display_kg IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
