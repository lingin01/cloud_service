-- Preserve the two force bases for new complete device totals. Existing measurements are left intact.
ALTER TABLE device_force_total
  ADD COLUMN actual_kg DECIMAL(26,6) NULL COMMENT '同批完整实测合力，既有未核实记录为空' AFTER speed_mpm,
  DROP CHECK ck_device_force_value,
  ADD CONSTRAINT ck_device_force_value CHECK ((quality='GOOD' AND display_kg IS NOT NULL)
    OR (quality='MISSING' AND display_kg IS NULL AND actual_kg IS NULL)),
  ADD CONSTRAINT ck_device_force_actual CHECK (actual_kg IS NULL OR actual_kg>=0);
