-- Existing installations, once per database during low activity.
-- Keep the old indexes. Abort quickly if metadata locks are busy.
SET SESSION lock_wait_timeout=3;
ALTER TABLE component_sample
  ADD INDEX ix_force_management (system_id,sampled_at,source_id,device_id,component_id,run_id,metric_code,unit,sample_origin,source_session,sample_seq),
  ALGORITHM=INPLACE, LOCK=NONE;
ALTER TABLE device_force_total
  ADD INDEX ix_total_management (system_id,sampled_at,source_id,device_id,run_id,total_source,quality,source_session,sample_seq),
  ALGORITHM=INPLACE, LOCK=NONE;
