-- MySQL 8。手工评估项，应用启动和常规迁移均不执行。先在独立副本验证，勿在采集中直接试建。
-- SHOW INDEX FROM component_sample;  如已有等效覆盖索引，不必重复建。
-- 对照下方查询的 EXPLAIN ANALYZE，替换为副本中已结束且有代表点的 run_id。
-- EXPLAIN ANALYZE SELECT 1 FROM component_sample bad
--   WHERE bad.run_id=177 AND bad.metric_code IN ('ROPE_FORCE','MOTOR_FORCE')
--     AND bad.direction='UP' AND bad.selection_reason='HEIGHT_REPRESENTATIVE'
--     AND bad.quality<>'GOOD' LIMIT 1;
-- 同时核对 RunDataStore.comparisonPoints 完整查询的 bad 访问路径、实际行数与循环数。
-- 比较普通轮和异常轮的曲线、回退与计时。冷热缓存分别测，不在现场清缓存。
-- 建索引需扫描明细表，占用磁盘和 I/O，开始与结束时仍需元数据锁。
-- 新增、删除明细和更新索引列会额外维护一棵 B 树。复验采集入库耗时与积压后再决定是否采用。
ALTER TABLE component_sample
    ADD INDEX ix_sample_run_quality (run_id, selection_reason, direction, metric_code, quality),
    ALGORITHM=INPLACE, LOCK=NONE;

-- 仅撤销本次新增的索引：
-- ALTER TABLE component_sample DROP INDEX ix_sample_run_quality, ALGORITHM=INPLACE, LOCK=NONE;
