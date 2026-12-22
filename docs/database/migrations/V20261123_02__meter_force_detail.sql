-- 为新留样规则增加元数据，已有记录继续使用原规则。
ALTER TABLE component_sample
  ADD COLUMN detail_rule_version VARCHAR(32) NULL COMMENT '正式拉力明细留样规则',
  ADD COLUMN detail_height_m DECIMAL(12,6) NULL COMMENT '逐米留样的十厘米格高',
  ADD COLUMN motion_event VARCHAR(16) NULL COMMENT 'UP、DOWN、BOTTOM_STOP 或 TOP_STOP',
  ADD COLUMN speed_basis VARCHAR(24) NULL COMMENT 'MEASURED、HEIGHT_DELTA 或 CONFIRMED_STOP',
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND speed_mpm IS NOT NULL AND speed_mpm>=0
    AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND ((motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL
          AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm=0))
  ));
