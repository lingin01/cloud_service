-- MySQL 8.0.16+。在已选中的本项目业务库执行；先保留数据库备份。
-- 现有库不能靠重复执行CREATE TABLE IF NOT EXISTS更新CHECK，需运行本增量。
-- 仅扩充导出类型约束，不删除业务数据，不修改时间或PLC点位，不启动导出任务。
-- 旧版V2升级脚本执行完成后再执行本文件；新建库的最新schema.sql已包含本项。
DELIMITER $$
DROP PROCEDURE IF EXISTS smartwash_allow_run_archive_20261029$$
CREATE PROCEDURE smartwash_allow_run_archive_20261029()
BEGIN
    DECLARE v_count INT DEFAULT 0;
    IF DATABASE() IS NULL THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Select the SmartWashCloud business database first';
    END IF;
    SELECT COUNT(*) INTO v_count FROM information_schema.tables
      WHERE table_schema=DATABASE() AND table_name='cleaning_export_task' AND table_type='BASE TABLE';
    IF v_count<>1 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Missing cleaning_export_task; complete the V2 schema upgrade first';
    END IF;
    SELECT COUNT(*) INTO v_count FROM information_schema.table_constraints
      WHERE constraint_schema=DATABASE() AND table_name='cleaning_export_task'
        AND constraint_name='ck_export_type' AND constraint_type='CHECK';
    IF v_count=1 THEN
        ALTER TABLE cleaning_export_task
          DROP CHECK ck_export_type,
          ADD CONSTRAINT ck_export_type CHECK
            (export_type IN ('RUN_LIST','RUN_SAMPLES','RUN_ARCHIVE','EXCEPTIONS','PERIOD_STATISTICS'));
    ELSE
        ALTER TABLE cleaning_export_task
          ADD CONSTRAINT ck_export_type CHECK
            (export_type IN ('RUN_LIST','RUN_SAMPLES','RUN_ARCHIVE','EXCEPTIONS','PERIOD_STATISTICS'));
    END IF;
END$$
CALL smartwash_allow_run_archive_20261029()$$
DROP PROCEDURE smartwash_allow_run_archive_20261029$$
DELIMITER ;
