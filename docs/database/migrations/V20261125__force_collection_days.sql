-- MySQL 8. Install write hooks before the first backfill, then verify and switch readers.
CREATE TABLE IF NOT EXISTS force_collection_day (
  system_id BIGINT NOT NULL,
  list_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  collection_day DATE NOT NULL,
  PRIMARY KEY (system_id,list_kind,collection_day),
  CONSTRAINT ck_force_collection_kind CHECK (list_kind IN ('FORCE_READINGS','DEVICE_FORCE_TOTALS'))
) ENGINE=InnoDB COMMENT='管理页可见采集日，和业务行同事务维护';

-- Direct SQL maintenance must lock site_system BEFORE modifying business rows, call this
-- within the SAME transaction, then COMMIT. This procedure never commits its caller's work.
DROP PROCEDURE IF EXISTS rebuild_force_collection_days;
DELIMITER $$
CREATE PROCEDURE rebuild_force_collection_days(IN target_system BIGINT,IN expected_server VARCHAR(64))
BEGIN
  DECLARE locked_system BIGINT;
  IF expected_server IS NULL OR expected_server<>@@server_uuid THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Database server identity changed';
  END IF;
  SELECT id INTO locked_system FROM site_system WHERE id=target_system FOR UPDATE;
  IF locked_system IS NULL THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Unknown system'; END IF;
  DELETE FROM force_collection_day WHERE system_id=target_system;
  INSERT INTO force_collection_day(system_id,list_kind,collection_day)
  SELECT DISTINCT p.system_id,'FORCE_READINGS',CAST(p.sampled_at + INTERVAL '8' HOUR AS DATE)
  FROM component_sample p
  JOIN data_source d ON d.id=p.source_id AND d.system_id=p.system_id AND d.deleted=0
  JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
  JOIN device_component c ON c.id=p.component_id AND c.device_id=p.device_id
  LEFT JOIN run_record r ON r.id=p.run_id AND r.system_id=p.system_id
  WHERE p.system_id=target_system AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
    AND p.unit='kg' AND p.sample_origin='MEASURED'
    AND (p.run_id IS NULL OR (r.id IS NOT NULL AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL));
  INSERT INTO force_collection_day(system_id,list_kind,collection_day)
  SELECT DISTINCT p.system_id,'DEVICE_FORCE_TOTALS',CAST(p.sampled_at + INTERVAL '8' HOUR AS DATE)
  FROM device_force_total p
  JOIN data_source d ON d.id=p.source_id AND d.system_id=p.system_id AND d.deleted=0
  JOIN power_device w ON w.id=p.device_id AND w.system_id=p.system_id
  LEFT JOIN run_record r ON r.id=p.run_id AND r.system_id=p.system_id
  WHERE p.system_id=target_system AND p.quality='GOOD'
    AND (p.run_id IS NULL OR (r.id IS NOT NULL AND r.voided_at IS NULL AND r.runtime_pending_owner IS NULL));
END$$
DELIMITER ;
