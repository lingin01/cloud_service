-- 在已完成 V20261116_02 的新表结构上执行。历史未知模式及冻结展示值保持原样。
ALTER TABLE component_sample
    ADD COLUMN operation_mode TINYINT NULL COMMENT '已验证的同批现场模式，0手动，1自动，NULL历史未知或证据不足',
    ADD COLUMN force_rule_version BIGINT NULL COMMENT '采集时生效的展示规则版本',
    ADD CONSTRAINT ck_sample_operation_mode CHECK (operation_mode IS NULL OR operation_mode IN (0,1)),
    ADD CONSTRAINT ck_sample_manual_run CHECK (operation_mode IS NULL OR operation_mode<>0 OR run_id IS NULL),
    ADD CONSTRAINT ck_sample_force_rule_version CHECK (force_rule_version IS NULL OR force_rule_version>=0);

ALTER TABLE run_record
    ADD COLUMN operation_mode TINYINT NULL COMMENT '只为确认自动运行写入1，过去模式不明的旧数据保持NULL',
    ADD CONSTRAINT ck_run_operation_mode CHECK (operation_mode IS NULL OR operation_mode=1);

ALTER TABLE run_metric_summary
    DROP INDEX uk_run_metric,
    ADD UNIQUE INDEX uk_run_metric (run_id,scope,scope_id,metric_code,value_basis,aggregation_key);
