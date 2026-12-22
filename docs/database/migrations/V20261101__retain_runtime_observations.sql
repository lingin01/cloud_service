-- 自动运行原始/换算观测批次允许selection_mask=0，不把观测冒充上行曲线节点。
-- 仅扩宽已存在的检查约束，不改动任何采样值、运行结果或PLC点位。
-- MySQL 8.0.16+；在完成V2升级的业务库执行。执行前保留表定义和数据备份。
ALTER TABLE cleaning_up_sample
    DROP CHECK ck_sample_selection,
    ADD CONSTRAINT ck_sample_selection CHECK (selection_mask BETWEEN 0 AND 15);
