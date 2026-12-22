-- 已有数据库执行一次。既有数据继续按 MEASURED 读取。
ALTER TABLE component_sample
  ADD COLUMN object_name_snapshot JSON NULL COMMENT '留样时动力和部件名称',
  ADD COLUMN sample_origin VARCHAR(16) NOT NULL DEFAULT 'MEASURED' COMMENT 'MEASURED本轮观测，REFERENCE历史参考',
  ADD COLUMN origin_snapshot JSON NULL COMMENT '来源采样ID、轮次、原时间和原因',
  ADD COLUMN business_observed_at DATETIME(3) NULL COMMENT '参考点归属目标轮的业务时间';

ALTER TABLE alarm_event MODIFY rule_id BIGINT NULL COMMENT '旧规则行ID；版本化告警由guidance_snapshot保存触发时解释';
