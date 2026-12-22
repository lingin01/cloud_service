ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' 
    AND context_height_m IS NOT NULL AND ((quality='GOOD' AND actual_value IS NOT NULL AND display_value IS NOT NULL)
      OR (metric_code='ROPE_FORCE' AND quality='INVALID' AND quality_reason IS NOT NULL AND actual_value IS NULL AND display_value=0 AND display_value IS NOT NULL)) AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (detail_rule_version<>'METER_FORCE_V3' OR operation_mode=1)
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version IN ('METER_FORCE_V2','METER_FORCE_V3') AND (
          (speed_mpm IS NULL AND speed_basis='UNAVAILABLE')
          OR (speed_mpm IS NOT NULL AND speed_mpm>0 AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        ))
        OR (detail_rule_version NOT IN ('METER_FORCE_V2','METER_FORCE_V3') AND speed_mpm IS NOT NULL AND speed_mpm>=0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP','MOTION_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm IS NOT NULL AND speed_mpm=0)
    )
  ));


ALTER TABLE device_force_total DROP CHECK ck_device_force_value,
  ADD CONSTRAINT ck_device_force_value CHECK (
    (quality='GOOD' AND display_kg IS NOT NULL)
    OR (total_source='SENSOR_TOTAL' AND quality='PARTIAL' AND actual_kg IS NOT NULL AND display_kg IS NOT NULL)
    OR (quality='MISSING' AND display_kg IS NULL AND actual_kg IS NULL));
