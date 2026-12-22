-- 兼容旧 t_user 的服务器发布前变更。可重跑，数据库账号需具有 ALTER 权限。
-- 现有 ADMIN / OPERATOR 映射为 ADVANCED。发布前由维护者按账号显式授予 SUPER。
SET @has_last_login = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 't_user' AND column_name = 'last_login_at'
);
SET @ddl = IF(@has_last_login = 0,
    'ALTER TABLE t_user ADD COLUMN last_login_at DATETIME(3) NULL COMMENT ''最近成功登录，北京时间''',
    'SELECT 1');
PREPARE account_ddl FROM @ddl;
EXECUTE account_ddl;
DEALLOCATE PREPARE account_ddl;

SET @has_log_switch = (
    SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'cleaning_system' AND column_name = 'ordinary_log_enabled'
);
SET @ddl = IF(@has_log_switch = 0,
    'ALTER TABLE cleaning_system ADD COLUMN ordinary_log_enabled TINYINT NOT NULL DEFAULT 0 COMMENT ''普通现场日志开关''',
    'SELECT 1');
PREPARE log_ddl FROM @ddl;
EXECUTE log_ddl;
DEALLOCATE PREPARE log_ddl;
