ALTER TABLE site_system ADD COLUMN force_confirmation_password_hash VARCHAR(255) NULL
    COMMENT '独立拉力保存确认密码哈希';
