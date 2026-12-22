-- 先停止旧后端并结算待写，保留已有明细原值。
ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND speed_mpm IS NOT NULL AND speed_mpm>=0
    AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version='METER_FORCE_V2' AND speed_mpm>0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        OR (detail_rule_version<>'METER_FORCE_V2' AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm=0)
    )
  ));

CREATE TABLE run_force_representative (
  run_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  component_id BIGINT NOT NULL,
  representative_height_m DECIMAL(12,6) NOT NULL,
  source_sample_id BIGINT NOT NULL,
  actual_height_m DECIMAL(12,6) NULL,
  display_kg DECIMAL(20,6) NOT NULL,
  speed_mpm DECIMAL(12,6) NULL,
  sampled_at DATETIME(3) NOT NULL,
  PRIMARY KEY (run_id,device_id,component_id,representative_height_m),
  UNIQUE KEY uk_force_representative_sample (source_sample_id),
  CONSTRAINT fk_force_representative_run FOREIGN KEY (run_id) REFERENCES run_record(id) ON DELETE CASCADE,
  CONSTRAINT fk_force_representative_sample FOREIGN KEY (source_sample_id) REFERENCES component_sample(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='自动运行半米代表点及源明细';

-- 可追溯旧代表仅补登记子表。实测优先于历史参考，同口径重复使用最早落库的行。
INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,source_sample_id,
                                      actual_height_m,display_kg,speed_mpm,sampled_at)
SELECT run_id,device_id,component_id,selected_height_m,id,
       IF(sample_origin='REFERENCE',NULL,context_height_m),display_value,speed_mpm,sampled_at
FROM (
  SELECT p.run_id,p.device_id,p.component_id,p.selected_height_m,p.id,p.sample_origin,p.context_height_m,
         p.display_value,p.speed_mpm,p.sampled_at,
         ROW_NUMBER() OVER (PARTITION BY p.run_id,p.device_id,p.component_id,p.selected_height_m
                            ORDER BY (p.sample_origin='MEASURED') DESC,p.id) AS candidate
  FROM component_sample p JOIN run_record r ON r.id=p.run_id
  WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.voided_at IS NULL
    AND COALESCE(r.operation_mode,1)=1 AND p.selection_reason='HEIGHT_REPRESENTATIVE'
    AND p.selected_height_m IS NOT NULL AND p.direction='UP' AND p.quality='GOOD'
    AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.unit='kg' AND p.display_value IS NOT NULL
    AND p.sample_origin IN ('MEASURED','REFERENCE')
) eligible
WHERE candidate=1
ON DUPLICATE KEY UPDATE source_sample_id=run_force_representative.source_sample_id;
