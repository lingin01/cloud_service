-- 新表实际接入补充。由迁移工具按字段存在性幂等应用；不修改或删除旧表。
-- 新表时间统一 UTC。runtime_key 是不可编辑的接入身份，展示编号独立可改。
ALTER TABLE site_system ADD COLUMN runtime_key VARCHAR(64) NULL COMMENT '不可编辑的运行身份；迁移保留旧system_id';
ALTER TABLE site_system ADD COLUMN archive_snapshot JSON NULL COMMENT '储罐与清洁环等尚未独立建模的档案属性';
ALTER TABLE site_system ADD COLUMN parameter_password_hash VARCHAR(255) NULL COMMENT '参数页现有二次验证密码哈希，不向普通接口返回';
ALTER TABLE site_system ADD UNIQUE KEY uk_site_runtime (runtime_key);
ALTER TABLE power_device ADD COLUMN runtime_key VARCHAR(64) NULL COMMENT '不可编辑的现场绑定身份；不同于可修改设备编号';
ALTER TABLE power_device ADD COLUMN slot_no INT NOT NULL DEFAULT 1 COMMENT '现场映射顺序，正整数且不限定四台';
ALTER TABLE power_device ADD COLUMN last_maintenance_at DATETIME(3) NULL COMMENT '最近维护时间UTC';
ALTER TABLE power_device ADD COLUMN threshold_snapshot JSON NULL COMMENT '本设备阈值草稿与现场确认版本';
ALTER TABLE power_device ADD UNIQUE KEY uk_device_runtime (system_id,runtime_key);
ALTER TABLE device_component ADD COLUMN runtime_key VARCHAR(64) NULL COMMENT '不可编辑的测点绑定身份';
ALTER TABLE device_component ADD COLUMN rope_key VARCHAR(64) NULL COMMENT '不可编辑的钢绳绑定身份，非传感器为空';
ALTER TABLE device_component ADD COLUMN attributes_json JSON NULL COMMENT '部件安装属性、原阈值与迁移证据';
ALTER TABLE device_component ADD UNIQUE KEY uk_component_runtime (device_id,runtime_key);
ALTER TABLE data_source ADD UNIQUE KEY uk_source_runtime (source_code);
ALTER TABLE run_record ADD COLUMN record_key VARCHAR(64) NULL COMMENT '不可编辑的运行幂等身份；不作为用户展示编号';
ALTER TABLE run_record ADD COLUMN runtime_snapshot JSON NULL COMMENT '运行状态机与有效累计恢复快照；只从新表读写';
ALTER TABLE run_record ADD COLUMN height_snapshot JSON NULL COMMENT '该轮已计算高度曲线缓存，不含另一套原始事实';
ALTER TABLE run_record ADD COLUMN summary_version BIGINT NOT NULL DEFAULT 0 COMMENT '运行累计版本，防止旧缓存覆盖';
ALTER TABLE run_record ADD COLUMN force_display_policy VARCHAR(16) NOT NULL DEFAULT 'STANDARD' COMMENT 'STANDARD按40至1300kg展示，ACTUAL按真实幅值展示';
ALTER TABLE run_record ADD UNIQUE KEY uk_run_record_key (record_key);
ALTER TABLE component_sample ADD COLUMN display_value DECIMAL(20,6) NULL COMMENT '按该轮展示规则冻结的工程值，单位同unit';
ALTER TABLE component_sample ADD COLUMN sample_key VARCHAR(128) NULL COMMENT '同一来源批次的稳定键；多个测点共享';
ALTER TABLE component_sample ADD COLUMN batch_snapshot JSON NULL COMMENT '每批仅首条测点存同步批次及选点证据，其他测点为空';
ALTER TABLE component_sample ADD COLUMN batch_anchor TINYINT NOT NULL DEFAULT 0 COMMENT '一批仅一行作为批次查询入口';
ALTER TABLE component_sample ADD COLUMN selection_mask BIGINT NOT NULL DEFAULT 0 COMMENT '兼容页面组筛选的选点掩码，采集与关系不依赖其数量';
ALTER TABLE component_sample ADD KEY ix_sample_batch (run_id,batch_anchor,sample_seq,id);
ALTER TABLE alarm_event ADD COLUMN event_snapshot JSON NULL COMMENT '事件完整业务快照，不向普通用户直接返回';
ALTER TABLE alarm_event ADD COLUMN linked_run_keys JSON NULL COMMENT '持续告警涉及的运行稳定身份，不依赖旧关联表';
ALTER TABLE field_behavior_log ADD COLUMN event_snapshot JSON NULL COMMENT '行为和连接变化的标准事件快照';
ALTER TABLE field_behavior_log ADD COLUMN retention_class VARCHAR(16) NOT NULL DEFAULT 'ORDINARY' COMMENT 'ORDINARY普通30天，EVIDENCE必要连接与审计证据';
ALTER TABLE period_run_summary ADD COLUMN requested_version BIGINT NOT NULL DEFAULT 1 COMMENT '统计更新请求版本';
ALTER TABLE period_run_summary ADD COLUMN computed_version BIGINT NOT NULL DEFAULT 0 COMMENT '已完成版本';
ALTER TABLE period_run_summary ADD COLUMN scope_snapshots JSON NULL COMMENT '该周期系统及各设备统计视图，恢复同一套查询契约';
ALTER TABLE period_height_summary ADD COLUMN height_snapshot JSON NULL COMMENT '该行高度指标的读取视图，含速度及观测覆盖';
ALTER TABLE run_height_summary ADD COLUMN height_snapshot JSON NULL COMMENT '该轮该行高度指标的读取视图';
ALTER TABLE user_account ADD COLUMN profile_json JSON NULL COMMENT '旧账号电话邮箱头像等非权限资料，可空';

-- 原21表遗漏的异步导出任务。任务生命周期不能混入告警或运行记录。
CREATE TABLE export_task (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '导出任务主键',
  task_code VARCHAR(64) NOT NULL COMMENT '任务公开编号',
  request_id VARCHAR(128) NOT NULL COMMENT '同账号同系统幂等请求号',
  request_hash CHAR(64) NOT NULL COMMENT '导出条件指纹',
  creator_user_id BIGINT NOT NULL COMMENT '逻辑关联user_account.id',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  export_type VARCHAR(32) NOT NULL COMMENT '按页面区分的导出模板类型',
  status VARCHAR(24) NOT NULL COMMENT 'QUEUED RUNNING SUCCEEDED FAILED CANCELLED',
  phase VARCHAR(32) NOT NULL COMMENT '任务当前阶段',
  store_id VARCHAR(128) NULL COMMENT '文件存储实例',
  runtime_snapshot JSON NOT NULL COMMENT '条件、版本、进度及文件清单；不含账户密码',
  created_at DATETIME(3) NOT NULL COMMENT '登记时间UTC',
  updated_at DATETIME(3) NOT NULL COMMENT '更新时间UTC',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  PRIMARY KEY(id),
  UNIQUE KEY uk_export_code(task_code),
  UNIQUE KEY uk_export_request(system_id,creator_user_id,request_id),
  KEY ix_export_queue(status,created_at,id),
  KEY ix_export_owner(creator_user_id,deleted,created_at,id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='异步导出任务与文件清单';
