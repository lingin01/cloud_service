-- 正式新结构，供独立空库首次安装。已有库使用cutover_refactor_20261116.py显式迁移。
-- 应用不自动执行DDL、不自动删除旧表、不自动回退旧表。
-- 仅用于显式选择的独立空库。MySQL 8.0.37 / 8.4，时间字段以 UTC 保存。
-- 与仍使用旧结构的运行应用分开部署。该文件不自动应用或清理旧库。
SET NAMES utf8mb4;
SET time_zone = '+00:00';

-- 01 用户：只用 role 区分权限；三个角色可查询，SUPER 才可新增/修改/删除。
CREATE TABLE user_account (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '用户稳定主键',
  username VARCHAR(64) COLLATE utf8mb4_0900_ai_ci NOT NULL COMMENT '用户账号，含已删除记录全局唯一',
  display_name VARCHAR(100) NOT NULL COMMENT '用户名称',
  role VARCHAR(16) NOT NULL DEFAULT 'NORMAL' COMMENT '角色：NORMAL正常用户、ADVANCED高级管理员、SUPER超级管理员',
  password_hash VARCHAR(255) NOT NULL COMMENT '密码哈希；任何列表和审计均不得返回',
  last_login_at DATETIME(3) NULL COMMENT '最近成功登录时间，UTC；从未登录为空',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '资料、角色或密码修改时间；登录不自动刷新',
  enabled TINYINT NOT NULL DEFAULT 1 COMMENT '账号是否可登录',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常、1删除',
  CONSTRAINT ck_user_enabled CHECK (enabled IN (0,1)),
  PRIMARY KEY (id),
  UNIQUE KEY uk_user_username (username) COMMENT '账号唯一，删除后也保留占用',
  KEY ix_user_list (deleted, created_at, id) COMMENT '未删除账号分页',
  KEY ix_user_name (deleted, display_name, id) COMMENT '名称等值或前缀查询',
  CONSTRAINT ck_user_role CHECK (role IN ('NORMAL','ADVANCED','SUPER')),
  CONSTRAINT ck_user_deleted CHECK (deleted IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='用户账号与单字段角色';

-- 02 系统档案：system_code 可修改，所有关联均使用 id。
CREATE TABLE site_system (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '系统稳定主键',
  system_code VARCHAR(64) NOT NULL COMMENT '系统展示编号，全局唯一且可修改',
  system_name VARCHAR(100) NOT NULL COMMENT '系统名称',
  ordinary_log_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '普通现场日志开关',
  CONSTRAINT ck_ordinary_log_enabled CHECK (ordinary_log_enabled IN (0,1)),
  tank_name VARCHAR(100) NULL COMMENT '所属储罐名称，首期作为档案属性',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '启用采集与处理：0否、1是，发布配置后启用',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '档案修改时间，UTC',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常、1删除',
  PRIMARY KEY (id),
  UNIQUE KEY uk_system_code (system_code) COMMENT '系统编号唯一，历史不以编号关联',
  KEY ix_system_list (deleted, enabled, id) COMMENT '系统列表筛选',
  CONSTRAINT ck_system_flags CHECK (enabled IN (0,1) AND deleted IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='自清洁系统档案';

-- 03 系统 1:N 动力设备；数量动态配置。
CREATE TABLE power_device (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '动力设备稳定主键',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  device_code VARCHAR(64) NOT NULL COMMENT '设备编号，同系统唯一，可修改',
  device_name VARCHAR(100) NOT NULL COMMENT '动力设备名称',
  installation_position VARCHAR(150) NULL COMMENT '安装位置',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '档案是否启用；运行参与由配置声明',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '修改时间，UTC',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  PRIMARY KEY (id),
  UNIQUE KEY uk_device_code (system_id, device_code) COMMENT '同系统编号唯一，含逻辑删除设备',
  KEY ix_device_list (system_id, deleted, enabled, id) COMMENT '系统下设备列表',
  CONSTRAINT fk_device_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_device_flags CHECK (enabled IN (0,1) AND deleted IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='动力设备档案';

-- 04 设备 1:N 部件；不限定2+1+1，1+1+1等实际组合均可登记。
CREATE TABLE device_component (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '部件稳定主键；更换实物生成新ID',
  device_id BIGINT NOT NULL COMMENT '所属动力设备，物理关联power_device.id',
  component_type VARCHAR(24) NOT NULL COMMENT 'TENSION_SENSOR拉力传感器、HEIGHT_ENCODER高度编码器、DRIVE_MOTOR电机',
  slot_no SMALLINT NOT NULL COMMENT '设备内同类部件槽位，正整数，不固定传感器数量',
  component_code VARCHAR(64) NOT NULL COMMENT '部件编号，本设备内唯一',
  component_name VARCHAR(100) NOT NULL COMMENT '部件名称',
  rope_code VARCHAR(64) NULL COMMENT '传感器对应钢绳编号，非传感器为空',
  rope_name VARCHAR(100) NULL COMMENT '钢绳展示名称，如钢绳1-1',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用部件',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  active_slot SMALLINT GENERATED ALWAYS AS (CASE WHEN enabled=1 AND deleted=0 THEN slot_no ELSE NULL END) STORED COMMENT '技术列：仅启用且未删除时占用槽位，禁止人工写入',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '修改时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_component_code (device_id, component_code) COMMENT '设备内部件编号唯一',
  UNIQUE KEY uk_component_slot (device_id, component_type, active_slot) COMMENT '同类活动槽位唯一，停用旧件可保留',
  KEY ix_component_list (device_id, deleted, enabled, component_type, id) COMMENT '部件及实际数量查询',
  CONSTRAINT fk_component_device FOREIGN KEY (device_id) REFERENCES power_device(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_component_type CHECK (component_type IN ('TENSION_SENSOR','HEIGHT_ENCODER','DRIVE_MOTOR')),
  CONSTRAINT ck_component_slot CHECK (slot_no>0),
  CONSTRAINT ck_component_flags CHECK (enabled IN (0,1) AND deleted IN (0,1)),
  CONSTRAINT ck_component_rope CHECK (component_type='TENSION_SENSOR' OR (rope_code IS NULL AND rope_name IS NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='动态设备部件及钢绳测点档案';

-- 05 系统 1:N 来源；三类业务共用来源，不按协议新建业务流水表。
CREATE TABLE data_source (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '来源稳定主键',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  source_code VARCHAR(64) NOT NULL COMMENT '系统内稳定接入标识，如plc-001',
  source_name VARCHAR(100) NOT NULL COMMENT '来源名称，如现场控制柜',
  source_kind VARCHAR(24) NOT NULL COMMENT '来源类型：PLC、HOST、GATEWAY',
  protocol VARCHAR(24) NOT NULL COMMENT '当前发布协议，如MODBUS_TCP、MQTT；适配器注册表校验',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用接入',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '修改时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_source_code (system_id, source_code) COMMENT '同系统来源编号唯一',
  KEY ix_source_list (system_id, deleted, enabled, id) COMMENT '系统接入来源列表',
  CONSTRAINT fk_source_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_source_kind CHECK (source_kind IN ('PLC','HOST','GATEWAY')),
  CONSTRAINT ck_source_flags CHECK (enabled IN (0,1) AND deleted IN (0,1)),
  CONSTRAINT ck_source_protocol CHECK (CHAR_LENGTH(protocol)>0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='协议无关的现场数据来源';

-- 06 系统 1:N 发布版本；发布后内容不可变由服务保证。
CREATE TABLE system_config_version (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '配置版本主键',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  version_no BIGINT NOT NULL COMMENT '系统内递增版本号',
  status VARCHAR(16) NOT NULL DEFAULT 'DRAFT' COMMENT 'DRAFT草稿、PUBLISHED已发布',
  config_json JSON NOT NULL COMMENT '来源、动态部件、绑定、命令、换算、采集、运行及显示策略的有界快照',
  created_by BIGINT NOT NULL COMMENT '创建用户，逻辑关联user_account.id',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  published_by BIGINT NULL COMMENT '发布用户，逻辑关联user_account.id',
  published_at DATETIME(3) NULL COMMENT '发布时间，UTC',
  change_note VARCHAR(500) NULL COMMENT '变更说明',
  PRIMARY KEY (id),
  UNIQUE KEY uk_config_version (system_id, version_no) COMMENT '系统内版本唯一',
  KEY ix_config_status (system_id, status, version_no) COMMENT '查询草稿和已发布版本',
  CONSTRAINT fk_config_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_config_version CHECK (version_no>0),
  CONSTRAINT ck_config_json CHECK (JSON_TYPE(config_json)='OBJECT'),
  CONSTRAINT ck_config_publish CHECK ((status='DRAFT' AND published_by IS NULL AND published_at IS NULL) OR (status='PUBLISHED' AND published_by IS NOT NULL AND published_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='系统通讯与业务配置版本';

-- 07 系统 1:0..1 最新状态；数值质量、逐点时间和来源连接状态置于JSON。
CREATE TABLE system_last_state (
  system_id BIGINT NOT NULL COMMENT '系统主键，同时物理关联site_system.id',
  config_version_id BIGINT NOT NULL COMMENT '实际生效配置，逻辑关联system_config_version.id',
  state_json JSON NOT NULL COMMENT '当前来源、设备、部件和参数快照；按角色裁剪后才能返回',
  last_received_at DATETIME(3) NOT NULL COMMENT '最后收到数据时间，UTC',
  last_valid_at DATETIME(3) NULL COMMENT '系统层最后有效观察时间，逐点时间另存JSON',
  updated_at DATETIME(3) NOT NULL COMMENT '覆盖保存时间，UTC',
  PRIMARY KEY (system_id),
  KEY ix_last_received (last_received_at, system_id) COMMENT '来源超时和状态恢复扫描',
  CONSTRAINT fk_state_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_state_json CHECK (JSON_TYPE(state_json)='OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='系统最新状态快照，每系统一行';

-- 08 系统 1:N 排程；每次执行仅允许一个执行方。
CREATE TABLE schedule_plan (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '排程主键',
  schedule_code VARCHAR(64) NOT NULL COMMENT '排程唯一编号',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  first_start_mode VARCHAR(24) NOT NULL COMMENT 'AT_TIME定时、MANUAL人工，未接入方式不开放执行',
  planned_at DATETIME(3) NULL COMMENT '首次计划时刻，UTC；人工方式可空',
  timezone VARCHAR(64) NOT NULL DEFAULT 'Asia/Shanghai' COMMENT '业务日历时区',
  interval_minutes INT NOT NULL COMMENT '间隔分钟数，正整数；现场上限由映射校验',
  interval_basis VARCHAR(16) NOT NULL COMMENT 'FROM_START按开始起算、FROM_END按结束起算',
  set_speed_mpm DECIMAL(10,4) NOT NULL COMMENT '计划速度，米每分钟',
  top_dwell_seconds INT NULL COMMENT '顶部停留秒数，未接入为空',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用排程',
  version BIGINT NOT NULL DEFAULT 1 COMMENT '当前排程版本，修改时递增',
  apply_state VARCHAR(16) NOT NULL DEFAULT 'SAVED' COMMENT '生效状态：SAVED保存、PENDING待确认、APPLIED生效、FAILED失败、UNCONFIRMED未确认、UNSUPPORTED未支持',
  executor VARCHAR(16) NOT NULL DEFAULT 'FIELD' COMMENT 'FIELD现场执行、PLATFORM平台执行',
  next_expected_at DATETIME(3) NULL COMMENT '下一次预计开始时间，UTC；规则不全为空',
  updated_by BIGINT NOT NULL COMMENT '最近修改用户，逻辑关联user_account.id',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '修改时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_schedule_code (schedule_code) COMMENT '排程编号唯一',
  KEY ix_schedule_list (system_id, enabled, id) COMMENT '系统排程列表',
  KEY ix_schedule_due (executor, enabled, next_expected_at, id) COMMENT '平台排程到期扫描',
  CONSTRAINT fk_schedule_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_schedule_mode CHECK (first_start_mode IN ('AT_TIME','MANUAL') AND (first_start_mode<>'AT_TIME' OR planned_at IS NOT NULL)),
  CONSTRAINT ck_schedule_basis CHECK (interval_basis IN ('FROM_START','FROM_END')),
  CONSTRAINT ck_schedule_values CHECK (interval_minutes>0 AND set_speed_mpm>0 AND (top_dwell_seconds IS NULL OR top_dwell_seconds>=0) AND version>0 AND enabled IN (0,1)),
  CONSTRAINT ck_schedule_executor CHECK (executor IN ('FIELD','PLATFORM')),
  CONSTRAINT ck_schedule_apply CHECK (apply_state IN ('SAVED','PENDING','APPLIED','FAILED','UNCONFIRMED','UNSUPPORTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='排程当前配置，历史版本保存于操作和运行快照';

-- 09 系统 1:N 运行；来源、配置、排程均为逻辑关联，不级联历史。
CREATE TABLE run_record (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '运行稳定主键',
  run_code VARCHAR(64) NOT NULL COMMENT '北京时间业务日期加系统日序号',
  run_date DATE NOT NULL COMMENT 'Asia/Shanghai 业务日',
  daily_run_seq INT UNSIGNED NOT NULL COMMENT '同系统同业务日起始编号',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  source_id BIGINT NOT NULL COMMENT '主要来源，逻辑关联data_source.id',
  started_at DATETIME(3) NOT NULL COMMENT '已确认开始时刻，UTC',
  ended_at DATETIME(3) NULL COMMENT '已确认结束时刻，UTC；不能用失联时刻冒充',
  time_basis VARCHAR(24) NOT NULL COMMENT 'SOURCE_TIME现场时间、ADAPTER_OBSERVED平台观察',
  observed_through DATETIME(3) NOT NULL COMMENT '已有效观察到的时间，UTC',
  state VARCHAR(16) NOT NULL COMMENT '运行状态：RUNNING运行、PAUSED暂停、ENDED结束、INTERRUPTED观测中断',
  result VARCHAR(24) NULL COMMENT 'NORMAL_COMPLETED、ABNORMAL_COMPLETED、ABNORMAL_ENDED；证据不足为空',
  duration_ms BIGINT NULL COMMENT '本轮完整耗时毫秒；未确认结束为空',
  motion_ms BIGINT NOT NULL DEFAULT 0 COMMENT '已观察运动累计毫秒',
  end_reason VARCHAR(64) NULL COMMENT '结束或观测中断原因码',
  set_speed_mpm DECIMAL(10,4) NULL COMMENT '开轮时实际生效的设定速度，米每分钟',
  interval_minutes INT NULL COMMENT '开轮时有效间隔分钟数',
  top_dwell_seconds INT NULL COMMENT '开轮时顶部停留秒数；当前未接入为空',
  parameter_source VARCHAR(32) NOT NULL DEFAULT 'UNKNOWN' COMMENT '参数来源：FIELD_READBACK现场读回、CONFIRMED_COMMAND命令确认、UNKNOWN未知',
  parameter_version BIGINT NULL COMMENT '平台已确认参数版本',
  config_version_id BIGINT NOT NULL COMMENT '开轮配置版本，逻辑关联system_config_version.id',
  participant_snapshot JSON NOT NULL COMMENT '参与设备部件、必需集合、覆盖、聚合口径、标定和参数证据',
  run_evidence JSON NULL COMMENT '实际行程、数据缺口和结束判定依据',
  motion_by_day JSON NULL COMMENT '按自然日拆分的有效运动累计',
  curve_reference JSON NULL COMMENT '已冻结的曲线补充，来源仅超级管理员可查看',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑隐藏，1 隐藏，0 正常',
  CONSTRAINT ck_run_deleted_flag CHECK (deleted IN (0,1)),
  voided_at DATETIME(3) NULL COMMENT '作废时间，UTC',
  voided_by BIGINT NULL COMMENT '作废人',
  void_reason VARCHAR(500) NULL COMMENT '作废原因',
  schedule_id BIGINT NULL COMMENT '排程，逻辑关联schedule_plan.id；无证据为空',
  schedule_version BIGINT NULL COMMENT '当次排程版本快照',
  execution_key VARCHAR(128) NULL COMMENT '有证据时填写排程触发身份',
  rule_version VARCHAR(64) NOT NULL COMMENT '本轮运行识别规则版本',
  active_system_id BIGINT GENERATED ALWAYS AS (CASE WHEN state IN ('RUNNING','PAUSED') THEN system_id ELSE NULL END) STORED COMMENT '技术列：一系统最多一个活动协同轮次',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL COMMENT '本轮事实更新时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_run_code (system_id, run_code) COMMENT '同系统运行编号唯一',
  UNIQUE KEY uk_run_daily_seq (system_id, run_date, daily_run_seq),
  CONSTRAINT ck_run_daily_seq CHECK (daily_run_seq > 0),
  CONSTRAINT ck_run_void CHECK ((voided_at IS NULL AND voided_by IS NULL AND void_reason IS NULL)
      OR (voided_at IS NOT NULL AND voided_by IS NOT NULL AND CHAR_LENGTH(TRIM(void_reason)) > 0)),
  UNIQUE KEY uk_run_active (active_system_id) COMMENT '同系统一个活动轮次',
  UNIQUE KEY uk_run_execution (system_id, execution_key) COMMENT '同排程执行身份不重复开轮，空值可重复',
  KEY ix_run_time (system_id, started_at, id) COMMENT '运行列表和周期次数统计',
  KEY ix_run_result (system_id, result, started_at, id) COMMENT '按结果查询运行',
  KEY ix_run_source (source_id, started_at, id) COMMENT '来源运行追溯',
  CONSTRAINT ck_run_state CHECK (state IN ('RUNNING','PAUSED','ENDED','INTERRUPTED')),
  CONSTRAINT ck_run_result CHECK (result IS NULL OR result IN ('NORMAL_COMPLETED','ABNORMAL_COMPLETED','ABNORMAL_ENDED')),
  CONSTRAINT ck_run_time_basis CHECK (time_basis IN ('SOURCE_TIME','ADAPTER_OBSERVED')),
  CONSTRAINT ck_run_times CHECK (observed_through>=started_at AND (ended_at IS NULL OR ended_at>=started_at)),
  CONSTRAINT ck_run_end CHECK ((state='ENDED' AND ended_at IS NOT NULL AND duration_ms IS NOT NULL AND result IS NOT NULL) OR (state<>'ENDED' AND ended_at IS NULL AND duration_ms IS NULL AND result IS NULL)),
  CONSTRAINT ck_run_duration CHECK (motion_ms>=0 AND (duration_ms IS NULL OR (duration_ms>=0 AND motion_ms<=duration_ms))),
  CONSTRAINT ck_run_parameters CHECK ((set_speed_mpm IS NULL OR set_speed_mpm>0) AND (interval_minutes IS NULL OR interval_minutes>0) AND (top_dwell_seconds IS NULL OR top_dwell_seconds>=0)),
  CONSTRAINT ck_run_schedule CHECK ((schedule_id IS NULL AND schedule_version IS NULL AND execution_key IS NULL) OR (schedule_id IS NOT NULL AND schedule_version IS NOT NULL AND schedule_version>0)),
  CONSTRAINT ck_run_snapshot CHECK (JSON_TYPE(participant_snapshot)='OBJECT')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='系统一次协同运行记录';

-- 10 逐部件留样；不把每次协议读数都强制落库；原码与工程值分开。
CREATE TABLE component_sample (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '采样主键',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  device_id BIGINT NOT NULL COMMENT '逻辑关联power_device.id，服务校验所属系统',
  component_id BIGINT NOT NULL COMMENT '逻辑关联device_component.id，服务校验所属设备及指标类型',
  source_id BIGINT NOT NULL COMMENT '逻辑关联data_source.id',
  source_session VARCHAR(64) NOT NULL COMMENT '稳定采集会话，重放沿用',
  sample_seq BIGINT NOT NULL COMMENT '会话内采样序号，重放沿用',
  point_key VARCHAR(100) NOT NULL COMMENT '来源逻辑点键',
  config_version_id BIGINT NOT NULL COMMENT '解析绑定换算版本，逻辑关联system_config_version.id',
  run_id BIGINT NULL COMMENT '逻辑关联run_record.id，待机或无确定运行时为空',
  metric_code VARCHAR(32) NOT NULL COMMENT 'ROPE_FORCE传感器力、MOTOR_FORCE电机等效力、HEIGHT高度',
  sampled_at DATETIME(3) NOT NULL COMMENT '采样或观察时间，UTC',
  received_at DATETIME(3) NOT NULL COMMENT '接收时间，UTC',
  time_basis VARCHAR(24) NOT NULL COMMENT 'SOURCE_TIME或ADAPTER_OBSERVED',
  read_group_key VARCHAR(100) NOT NULL COMMENT '本采集批次内的读取组或来源同步组身份',
  raw_value DECIMAL(20,6) NULL COMMENT '真实原码，编码器保留有符号整数；非工程值',
  signed_value DECIMAL(20,6) NULL COMMENT '带符号工程力 kg，保留旧符号',
  force_no VARCHAR(96) NULL COMMENT '本轮编号及高度码，允许跨测点重复',
  actual_value DECIMAL(20,6) NULL COMMENT '最终实际工程值，不做用户显示钳位',
  unit VARCHAR(16) NOT NULL COMMENT 'kg或m；工程值单位',
  pulse_count BIGINT NULL COMMENT '现场确实提供的脉冲数，当前未提供则为空',
  context_height_m DECIMAL(12,6) NULL COMMENT '力值对应的有效本机高度，米；无高度能力为空',
  speed_mpm DECIMAL(12,6) NULL COMMENT '实测速度，米每分钟；未知为空',
  quality VARCHAR(16) NOT NULL COMMENT '质量：GOOD有效、INVALID无效、MISSING缺测、STALE过期',
  quality_reason VARCHAR(128) NULL COMMENT '质量原因码，如SENSOR_FAULT、ENCODER_ZERO',
  direction VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN' COMMENT '方向：UP上行、DOWN下行、STOP停止、UNKNOWN未知',
  segment_id VARCHAR(64) NULL COMMENT '本机连续运动段身份',
  selected_height_m DECIMAL(12,6) NULL COMMENT '代表点对应的目标高度，米',
  selection_reason VARCHAR(32) NULL COMMENT '高度代表点、边界、异常、极值或定时留样原因码',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '保存时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_sample_identity (source_id, source_session, sample_seq, component_id, metric_code) COMMENT '重复采样只保存一次',
  KEY ix_sample_system (system_id, sampled_at, id) COMMENT '系统时间范围分页',
  KEY ix_sample_run (run_id, sampled_at, id) COMMENT '一轮运行的测量明细',
  KEY ix_sample_component (component_id, sampled_at, id) COMMENT '单传感器或部件时间曲线',
  KEY ix_sample_device (device_id, metric_code, sampled_at, id) COMMENT '设备传感器与电机分类查询',
  CONSTRAINT ck_sample_seq CHECK (sample_seq>=0),
  CONSTRAINT ck_sample_force CHECK (metric_code='HEIGHT' OR actual_value IS NULL OR actual_value>=0),
  CONSTRAINT ck_sample_metric_unit CHECK ((metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND unit='kg') OR (metric_code='HEIGHT' AND unit='m')),
  CONSTRAINT ck_sample_time_basis CHECK (time_basis IN ('SOURCE_TIME','ADAPTER_OBSERVED')),
  CONSTRAINT ck_sample_quality CHECK (quality IN ('GOOD','INVALID','MISSING','STALE')),
  CONSTRAINT ck_sample_value CHECK ((quality='GOOD' AND actual_value IS NOT NULL) OR (quality<>'GOOD' AND actual_value IS NULL)),
  CONSTRAINT ck_sample_direction CHECK (direction IN ('UP','DOWN','STOP','UNKNOWN')),
  CONSTRAINT ck_sample_speed CHECK (speed_mpm IS NULL OR speed_mpm>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='传感器力电机力编码器高度统一留样';

-- 11 运行 1:N 指标摘要；scope_id依scope逻辑关联系统/设备/部件。
CREATE TABLE run_metric_summary (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '运行指标摘要主键',
  run_id BIGINT NOT NULL COMMENT '逻辑关联run_record.id',
  scope VARCHAR(16) NOT NULL COMMENT '对象范围：SYSTEM系统、DEVICE设备、COMPONENT部件',
  scope_id BIGINT NOT NULL COMMENT '按scope关联site_system、power_device或device_component的ID',
  metric_code VARCHAR(32) NOT NULL COMMENT '固定指标，如ROPE_FORCE、MOTOR_FORCE、ROPE_TOTAL',
  value_basis VARCHAR(16) NOT NULL COMMENT 'ACTUAL实际口径、DISPLAY显示口径',
  aggregation_key VARCHAR(64) NOT NULL COMMENT '参与部件、覆盖和计算规则的可比较口径键',
  sum_value DECIMAL(30,6) NOT NULL DEFAULT 0 COMMENT '所有有效观察值之和，不是平均值',
  expected_count BIGINT NOT NULL DEFAULT 0 COMMENT '应有观察次数',
  valid_count BIGINT NOT NULL DEFAULT 0 COMMENT '有效观察次数，平均分母',
  min_value DECIMAL(20,6) NULL COMMENT '最小值，零有效次数时为空',
  max_value DECIMAL(20,6) NULL COMMENT '最大值，零有效次数时为空',
  min_at DATETIME(3) NULL COMMENT '最小值观察时间，UTC',
  max_at DATETIME(3) NULL COMMENT '最大值观察时间，UTC',
  min_evidence JSON NULL COMMENT '最小值批次、原始测点及设备高度证据',
  max_evidence JSON NULL COMMENT '最大值批次、原始测点及设备高度证据',
  rule_version VARCHAR(64) NOT NULL COMMENT '统计规则版本',
  updated_at DATETIME(3) NOT NULL COMMENT '累计更新时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_run_metric (run_id, scope, scope_id, metric_code, value_basis) COMMENT '同轮同对象指标口径仅一份；口径开轮固定',
  KEY ix_metric_scope (scope, scope_id, metric_code, value_basis, run_id) COMMENT '按对象回查运行摘要',
  CONSTRAINT ck_metric_scope CHECK (scope IN ('SYSTEM','DEVICE','COMPONENT')),
  CONSTRAINT ck_metric_basis CHECK (value_basis IN ('ACTUAL','DISPLAY')),
  CONSTRAINT ck_metric_counts CHECK (expected_count>=0 AND valid_count>=0 AND valid_count<=expected_count),
  CONSTRAINT ck_metric_extrema CHECK ((valid_count=0 AND sum_value=0 AND min_value IS NULL AND max_value IS NULL AND min_at IS NULL AND max_at IS NULL) OR (valid_count>0 AND min_value IS NOT NULL AND max_value IS NOT NULL AND min_value<=max_value AND min_at IS NOT NULL AND max_at IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='一轮运行的总力和部件指标摘要';

-- 12 运行 1:N 高度窗口摘要；可留存新的统计口径并独立重算。
CREATE TABLE run_height_summary (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '运行高度统计主键',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  run_id BIGINT NOT NULL COMMENT '逻辑关联run_record.id，校验同系统',
  scope VARCHAR(16) NOT NULL COMMENT '对象范围：SYSTEM系统、DEVICE设备、COMPONENT部件',
  scope_id BIGINT NOT NULL COMMENT '按scope逻辑关联对应对象ID',
  metric_code VARCHAR(32) NOT NULL COMMENT '拉力指标代码，传感器和电机分开',
  height_m DECIMAL(12,6) NOT NULL COMMENT '高度网格值，米；如0.5米网格',
  value_basis VARCHAR(16) NOT NULL COMMENT 'ACTUAL或DISPLAY',
  aggregation_key VARCHAR(64) NOT NULL COMMENT '测点集合覆盖和计算规则口径键',
  sum_value DECIMAL(30,6) NOT NULL DEFAULT 0 COMMENT '本轮该高度所有有效观察值之和',
  expected_count BIGINT NOT NULL DEFAULT 0 COMMENT '应有观察次数',
  valid_count BIGINT NOT NULL DEFAULT 0 COMMENT '有效观察次数，轮内均值分母',
  min_value DECIMAL(20,6) NULL COMMENT '本轮高度窗口原始有效观察最小值',
  max_value DECIMAL(20,6) NULL COMMENT '本轮高度窗口原始有效观察最大值',
  rule_version VARCHAR(64) NOT NULL COMMENT '高度分桶及统计规则版本',
  data_through DATETIME(3) NULL COMMENT '已处理数据截止时间，UTC',
  computed_at DATETIME(3) NOT NULL COMMENT '统计更新时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_run_height (run_id, scope, scope_id, metric_code, height_m, value_basis, aggregation_key) COMMENT '本轮对象高度和可比较口径唯一',
  KEY ix_run_height_system (system_id, run_id) COMMENT '系统轮次高度统计',
  CONSTRAINT ck_rheight_scope CHECK (scope IN ('SYSTEM','DEVICE','COMPONENT')),
  CONSTRAINT ck_rheight_basis CHECK (value_basis IN ('ACTUAL','DISPLAY')),
  CONSTRAINT ck_rheight_counts CHECK (expected_count>=0 AND valid_count>=0 AND valid_count<=expected_count),
  CONSTRAINT ck_rheight_extrema CHECK ((valid_count=0 AND sum_value=0 AND min_value IS NULL AND max_value IS NULL) OR (valid_count>0 AND min_value IS NOT NULL AND max_value IS NOT NULL AND min_value<=max_value))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='每轮每个高度的拉力统计';

-- 13 系统 1:N 周期运行统计；DATE为北京时间自然周期边界，左闭右开。
CREATE TABLE period_run_summary (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '周期运行统计主键',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  period_type VARCHAR(16) NOT NULL COMMENT '周期：DAY日、MONTH月、QUARTER季度、HALF_YEAR半年、YEAR年',
  period_start DATE NOT NULL COMMENT '北京时间周期起日，包含',
  period_end DATE NOT NULL COMMENT '北京时间下一周期起日，不包含',
  started_count BIGINT NOT NULL DEFAULT 0 COMMENT '按实际开始时间归属的启动次数',
  normal_completed_count BIGINT NOT NULL DEFAULT 0 COMMENT '按开始周期归属的正常完成次数',
  abnormal_completed_count BIGINT NOT NULL DEFAULT 0 COMMENT '按开始周期归属的异常完成次数',
  abnormal_ended_count BIGINT NOT NULL DEFAULT 0 COMMENT '按开始周期归属的异常结束次数',
  interrupted_count BIGINT NOT NULL DEFAULT 0 COMMENT '观测中断轮次数',
  open_count BIGINT NOT NULL DEFAULT 0 COMMENT '尚未结束轮次数',
  motion_ms BIGINT NOT NULL DEFAULT 0 COMMENT '周期内实际发生的运动毫秒，跨午夜拆分',
  data_through DATETIME(3) NULL COMMENT '可靠处理的数据截止时间，UTC',
  computed_at DATETIME(3) NOT NULL COMMENT '计算时间，UTC',
  rule_version VARCHAR(64) NOT NULL COMMENT '归属及统计规则版本，新口径可覆盖重建',
  PRIMARY KEY (id),
  UNIQUE KEY uk_period_run (system_id, period_type, period_start) COMMENT '系统自然周期仅一份当前口径',
  CONSTRAINT ck_prun_type CHECK (period_type IN ('DAY','MONTH','QUARTER','HALF_YEAR','YEAR')),
  CONSTRAINT ck_prun_range CHECK (period_end>period_start),
  CONSTRAINT ck_prun_counts CHECK (started_count>=0 AND normal_completed_count>=0 AND abnormal_completed_count>=0 AND abnormal_ended_count>=0 AND interrupted_count>=0 AND open_count>=0 AND motion_ms>=0),
  CONSTRAINT ck_prun_partition CHECK (started_count=normal_completed_count+abnormal_completed_count+abnormal_ended_count+interrupted_count+open_count)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='日月季度半年年运行次数和时长统计';

-- 14 系统 1:N 周期高度统计；对每轮高度均值等权汇总，不能混合聚合口径。
CREATE TABLE period_height_summary (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '周期高度统计主键',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  period_type VARCHAR(16) NOT NULL COMMENT '周期：DAY日、MONTH月、QUARTER季度、HALF_YEAR半年、YEAR年',
  period_start DATE NOT NULL COMMENT '北京时间周期起日，包含',
  period_end DATE NOT NULL COMMENT '北京时间周期结束边界，不包含',
  scope VARCHAR(16) NOT NULL COMMENT '对象范围：SYSTEM系统、DEVICE设备、COMPONENT部件',
  scope_id BIGINT NOT NULL COMMENT '按scope逻辑关联对应对象ID',
  metric_code VARCHAR(32) NOT NULL COMMENT '固定拉力指标',
  height_m DECIMAL(12,6) NOT NULL COMMENT '目标高度网格，米',
  value_basis VARCHAR(16) NOT NULL COMMENT 'ACTUAL或DISPLAY',
  aggregation_key VARCHAR(64) NOT NULL COMMENT '可比较的测点覆盖和规则口径键',
  run_mean_sum DECIMAL(30,6) NOT NULL DEFAULT 0 COMMENT '各参与轮次高度均值的总和，非原始样本总和',
  participating_run_count BIGINT NOT NULL DEFAULT 0 COMMENT '有有效高度均值的轮数，周期均值分母',
  expected_run_count BIGINT NOT NULL DEFAULT 0 COMMENT '本周期本口径应参与轮数，用于覆盖率',
  min_value DECIMAL(20,6) NULL COMMENT '各轮高度窗口最小值中的最小值，不是轮均值最小值',
  max_value DECIMAL(20,6) NULL COMMENT '各轮高度窗口最大值中的最大值，不是轮均值最大值',
  rule_version VARCHAR(64) NOT NULL COMMENT '分桶及等权统计规则版本',
  data_through DATETIME(3) NULL COMMENT '可靠处理截止时间，UTC',
  computed_at DATETIME(3) NOT NULL COMMENT '计算时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_period_height (system_id, period_type, period_start, scope, scope_id, metric_code, height_m, value_basis, aggregation_key) COMMENT '系统周期对象高度可比较口径唯一',
  KEY ix_pheight_curve (scope, scope_id, metric_code, period_type, period_start, value_basis, aggregation_key, height_m) COMMENT '对象五周期高度曲线',
  CONSTRAINT ck_pheight_type CHECK (period_type IN ('DAY','MONTH','QUARTER','HALF_YEAR','YEAR')),
  CONSTRAINT ck_pheight_range CHECK (period_end>period_start),
  CONSTRAINT ck_pheight_scope CHECK (scope IN ('SYSTEM','DEVICE','COMPONENT')),
  CONSTRAINT ck_pheight_basis CHECK (value_basis IN ('ACTUAL','DISPLAY')),
  CONSTRAINT ck_pheight_counts CHECK (expected_run_count>=0 AND participating_run_count>=0 AND participating_run_count<=expected_run_count),
  CONSTRAINT ck_pheight_extrema CHECK ((participating_run_count=0 AND run_mean_sum=0 AND min_value IS NULL AND max_value IS NULL) OR (participating_run_count>0 AND min_value IS NOT NULL AND max_value IS NOT NULL AND min_value<=max_value))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='日月季度半年年每高度拉力等权统计';

-- 15 告警规则及处理帮助；来源可空表示系统通用规则。
CREATE TABLE alarm_definition (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '告警定义主键',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  rule_code VARCHAR(64) NOT NULL COMMENT '系统内唯一规则编码，稳定不复用',
  source_id BIGINT NULL COMMENT '来源约束，逻辑关联data_source.id；系统通用规则可空',
  source_key VARCHAR(100) NOT NULL COMMENT '规则输入逻辑键，如faultCode',
  fault_code VARCHAR(64) NULL COMMENT '匹配故障码，支持数字字符串或文本码',
  object_type VARCHAR(24) NOT NULL COMMENT '规则对象：系统、动力设备或具体部件类型',
  title VARCHAR(200) NOT NULL COMMENT '告警标题',
  severity VARCHAR(16) NOT NULL COMMENT 'NOTICE提示、SERIOUS严重',
  trigger_condition JSON NOT NULL COMMENT '固定规则类型及结构化触发条件',
  clear_condition JSON NOT NULL COMMENT '明确的解除条件，缺测不表示解除',
  impact_scope VARCHAR(16) NOT NULL COMMENT '影响范围：SENSOR传感器、DEVICE设备、SYSTEM系统',
  guidance_steps JSON NOT NULL COMMENT '有序解决步骤数组，前端不写死',
  contact_name VARCHAR(100) NULL COMMENT '联系人',
  contact_phone VARCHAR(64) NULL COMMENT '联系电话及分机，字符串保存',
  contact_note VARCHAR(500) NULL COMMENT '联系方式说明',
  enabled TINYINT NOT NULL DEFAULT 0 COMMENT '规则是否启用，映射验证后启用',
  version BIGINT NOT NULL DEFAULT 1 COMMENT '定义版本，修改时递增',
  updated_by BIGINT NOT NULL COMMENT '维护用户，逻辑关联user_account.id',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '维护时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_alarm_rule (system_id, rule_code) COMMENT '同系统规则唯一',
  KEY ix_alarm_rule_match (system_id, enabled, source_id, fault_code) COMMENT '加载来源的有效规则',
  CONSTRAINT fk_alarmdef_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_alarmdef_object CHECK (object_type IN ('SYSTEM','POWER_DEVICE','TENSION_SENSOR','HEIGHT_ENCODER','DRIVE_MOTOR')),
  CONSTRAINT ck_alarmdef_severity CHECK (severity IN ('NOTICE','SERIOUS')),
  CONSTRAINT ck_alarmdef_impact CHECK (impact_scope IN ('SENSOR','DEVICE','SYSTEM')),
  CONSTRAINT ck_alarmdef_values CHECK (enabled IN (0,1) AND version>0),
  CONSTRAINT ck_alarmdef_json CHECK (JSON_TYPE(trigger_condition)='OBJECT' AND JSON_TYPE(clear_condition)='OBJECT' AND JSON_TYPE(guidance_steps)='ARRAY')
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='告警定义及解决步骤联系方式';

-- 16 告警事件独立保存，不依赖运行存在；同来源对象规则只能一个活动过程。
CREATE TABLE alarm_event (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '告警事件主键',
  event_code VARCHAR(64) NOT NULL COMMENT '事件唯一编号',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  source_id BIGINT NOT NULL COMMENT '逻辑关联data_source.id',
  object_type VARCHAR(24) NOT NULL COMMENT 'SYSTEM、POWER_DEVICE或具体部件类型',
  object_id BIGINT NOT NULL COMMENT '依object_type关联系统、设备或部件ID',
  object_name_snapshot VARCHAR(150) NOT NULL COMMENT '发生时对象名称',
  rule_id BIGINT NOT NULL COMMENT '逻辑关联alarm_definition.id',
  rule_version BIGINT NOT NULL COMMENT '触发时定义版本，不关联当前版本值',
  fault_code VARCHAR(64) NOT NULL COMMENT '当时标准故障码；通信类也使用稳定代码',
  severity VARCHAR(16) NOT NULL COMMENT 'NOTICE或SERIOUS',
  title VARCHAR(200) NOT NULL COMMENT '当时标题，普通响应需隐藏真实越界数值',
  occurred_at DATETIME(3) NOT NULL COMMENT '首次可信发生或观察时间，UTC',
  ended_at DATETIME(3) NULL COMMENT '现场明确解除时间，UTC',
  time_basis VARCHAR(24) NOT NULL COMMENT 'SOURCE_TIME或ADAPTER_OBSERVED',
  event_state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE持续中、ENDED已解除',
  run_id_at_trigger BIGINT NULL COMMENT '触发时运行ID，逻辑关联run_record.id；无运行可空',
  trigger_snapshot JSON NOT NULL COMMENT '规则触发条件、配置版本、来源批次和有限原始及工程证据',
  end_snapshot JSON NULL COMMENT '明确解除的有限现场证据',
  guidance_snapshot JSON NOT NULL COMMENT '发生时处理步骤和联系方式快照',
  handling_status VARCHAR(16) NOT NULL DEFAULT 'UNHANDLED' COMMENT 'UNHANDLED未处理、ACKNOWLEDGED已确认、HANDLED已处理',
  handled_by BIGINT NULL COMMENT '处理人，逻辑关联user_account.id',
  handled_at DATETIME(3) NULL COMMENT '人工处理时间，UTC',
  handling_note VARCHAR(1000) NULL COMMENT '人工处理说明',
  revision BIGINT NOT NULL DEFAULT 1 COMMENT '机器事件变更版本，乐观并发控制',
  handling_revision BIGINT NOT NULL DEFAULT 0 COMMENT '人工处理独立版本',
  active_marker TINYINT GENERATED ALWAYS AS (CASE WHEN event_state='ACTIVE' THEN 1 ELSE NULL END) STORED COMMENT '技术列：活动唯一，历史已解除过程可重复',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL COMMENT '机器事实变化时间，普通连续采集不刷新',
  PRIMARY KEY (id),
  UNIQUE KEY uk_alarm_code (event_code) COMMENT '告警编号唯一',
  UNIQUE KEY uk_alarm_active (source_id, object_type, object_id, rule_id, active_marker) COMMENT '持续故障去重，解除后允许再次新建',
  KEY ix_alarm_time (system_id, occurred_at, id) COMMENT '系统时间范围告警列表',
  KEY ix_alarm_open (system_id, event_state, severity, occurred_at, id) COMMENT '活动告警及首页提示',
  KEY ix_alarm_handling (system_id, handling_status, occurred_at, id) COMMENT '人工处理列表',
  KEY ix_alarm_object (object_type, object_id, occurred_at, id) COMMENT '对象故障履历',
  KEY ix_alarm_run (run_id_at_trigger, occurred_at, id) COMMENT '触发时运行追溯',
  CONSTRAINT ck_alarm_object CHECK (object_type IN ('SYSTEM','POWER_DEVICE','TENSION_SENSOR','HEIGHT_ENCODER','DRIVE_MOTOR')),
  CONSTRAINT ck_alarm_severity CHECK (severity IN ('NOTICE','SERIOUS')),
  CONSTRAINT ck_alarm_time_basis CHECK (time_basis IN ('SOURCE_TIME','ADAPTER_OBSERVED')),
  CONSTRAINT ck_alarm_lifecycle CHECK ((event_state='ACTIVE' AND ended_at IS NULL) OR (event_state='ENDED' AND ended_at IS NOT NULL AND ended_at>=occurred_at)),
  CONSTRAINT ck_alarm_handling CHECK (handling_status IN ('UNHANDLED','ACKNOWLEDGED','HANDLED')),
  CONSTRAINT ck_alarm_versions CHECK (rule_version>0 AND revision>0 AND handling_revision>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='告警触发持续解除过程及人工处理';

-- 17 远程/现场/排程/平台操作共用；用户维护可无system_id/source_id。
CREATE TABLE operation_record (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '操作主键',
  operation_code VARCHAR(64) NOT NULL COMMENT '操作唯一编号',
  system_id BIGINT NULL COMMENT '逻辑关联site_system.id；平台用户维护可空',
  source_id BIGINT NULL COMMENT '逻辑关联data_source.id；非现场操作可空',
  origin VARCHAR(16) NOT NULL COMMENT 'REMOTE远程、SITE现场、SCHEDULE排程、ADMIN平台管理',
  operation_type VARCHAR(32) NOT NULL COMMENT 'EMERGENCY_STOP、PARAMETER_WRITE、SITE_PARAMETER_CHANGED或固定管理动作',
  operator_user_id BIGINT NULL COMMENT '操作人，逻辑关联user_account.id；现场未知为空',
  operator_name_snapshot VARCHAR(100) NULL COMMENT '操作人名称快照',
  target_type VARCHAR(24) NOT NULL COMMENT '多态目标类型，如SYSTEM、POWER_DEVICE、USER、ALARM_EVENT',
  target_id BIGINT NOT NULL COMMENT '依target_type逻辑关联目标主键',
  request_id VARCHAR(128) NULL COMMENT '远程请求幂等号，要求全局UUID；现场发现记录可空',
  request_hash CHAR(64) NULL COMMENT '规范化请求SHA-256摘要；不含密码明文或哈希',
  requested_value JSON NULL COMMENT '请求参数及版本；敏感认证内容不保存',
  before_value JSON NULL COMMENT '操作前状态或资料',
  after_value JSON NULL COMMENT '实际确认的操作后状态或资料',
  requested_at DATETIME(3) NOT NULL COMMENT '请求或现场变化发现时间，UTC',
  expires_at DATETIME(3) NULL COMMENT '命令截止时间，UTC',
  sent_at DATETIME(3) NULL COMMENT '实际发送时间，UTC',
  ack_at DATETIME(3) NULL COMMENT '收到协议应答时间，UTC',
  confirmed_at DATETIME(3) NULL COMMENT '业务执行或资料提交确认时间，UTC',
  status VARCHAR(24) NOT NULL DEFAULT 'CREATED' COMMENT '阶段：CREATED登记、QUEUED排队、SENT发出、ACKNOWLEDGED应答、CONFIRMED确认、FAILED失败、UNCONFIRMED未确认',
  execution_state VARCHAR(24) NOT NULL DEFAULT 'UNCONFIRMED' COMMENT 'NOT_APPLICABLE、UNCONFIRMED、CONFIRMED；写应答不表示机械停止',
  result_code VARCHAR(64) NULL COMMENT '阶段或结果原因码',
  result_message VARCHAR(500) NULL COMMENT '人可读处理结果',
  confirmed_write_count INT NOT NULL DEFAULT 0 COMMENT '已获协议应答的子写数，部分写入如实保留',
  confirmation_basis VARCHAR(32) NULL COMMENT '如VALUE_MATCH_AFTER_WRITE、COMMAND_ID_MATCH',
  ack_snapshot JSON NULL COMMENT '各子写的协议应答证据',
  feedback_snapshot JSON NULL COMMENT '现场读回或执行反馈、时间及确认依据',
  config_version_id BIGINT NULL COMMENT '使用的映射版本，逻辑关联system_config_version.id',
  schedule_id BIGINT NULL COMMENT '逻辑关联schedule_plan.id',
  schedule_version BIGINT NULL COMMENT '排程版本快照',
  execution_key VARCHAR(128) NULL COMMENT '排程触发身份，恢复重试沿用',
  pending_parameter_source BIGINT GENERATED ALWAYS AS (CASE WHEN operation_type='PARAMETER_WRITE' AND status IN ('CREATED','QUEUED','SENT','ACKNOWLEDGED','UNCONFIRMED') THEN source_id ELSE NULL END) STORED COMMENT '技术列：每来源最多一条未终结参数下发',
  updated_at DATETIME(3) NOT NULL COMMENT '操作阶段更新时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_operation_code (operation_code) COMMENT '操作编号唯一',
  UNIQUE KEY uk_operation_request (request_id) COMMENT '全局请求号幂等；同号内容不同时拒绝',
  UNIQUE KEY uk_operation_execution (system_id, execution_key) COMMENT '同排程触发只能一条正式操作',
  UNIQUE KEY uk_operation_parameter (pending_parameter_source) COMMENT '同来源参数修改互斥',
  KEY ix_operation_time (system_id, requested_at, id) COMMENT '系统操作列表',
  KEY ix_operation_source (source_id, status, expires_at, id) COMMENT '待确认命令及超时恢复',
  KEY ix_operation_target (target_type, target_id, requested_at, id) COMMENT '对象操作履历',
  KEY ix_operation_actor (operator_user_id, requested_at, id) COMMENT '用户操作审计',
  CONSTRAINT ck_operation_origin CHECK (origin IN ('REMOTE','SITE','SCHEDULE','ADMIN')),
  CONSTRAINT ck_operation_status CHECK (status IN ('CREATED','QUEUED','SENT','ACKNOWLEDGED','CONFIRMED','FAILED','UNCONFIRMED')),
  CONSTRAINT ck_operation_execution CHECK (execution_state IN ('NOT_APPLICABLE','UNCONFIRMED','CONFIRMED')),
  CONSTRAINT ck_operation_source CHECK (source_id IS NULL OR system_id IS NOT NULL),
  CONSTRAINT ck_operation_write CHECK (operation_type NOT IN ('EMERGENCY_STOP','PARAMETER_WRITE') OR (system_id IS NOT NULL AND source_id IS NOT NULL AND request_id IS NOT NULL AND request_hash IS NOT NULL AND config_version_id IS NOT NULL)),
  CONSTRAINT ck_operation_request CHECK ((request_id IS NULL AND request_hash IS NULL) OR (request_id IS NOT NULL AND request_hash IS NOT NULL)),
  CONSTRAINT ck_operation_schedule CHECK ((schedule_id IS NULL AND schedule_version IS NULL AND execution_key IS NULL) OR (system_id IS NOT NULL AND schedule_id IS NOT NULL AND schedule_version IS NOT NULL AND schedule_version>0)),
  CONSTRAINT ck_operation_values CHECK (confirmed_write_count>=0 AND (expires_at IS NULL OR expires_at>=requested_at)),
  CONSTRAINT ck_operation_confirm CHECK ((status<>'CONFIRMED' AND execution_state<>'CONFIRMED') OR confirmed_at IS NOT NULL)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='远程操作现场改参排程和管理审计';

-- 18 行为只保存有意义的变化；SUPER可查询，权限在服务层执行。
CREATE TABLE field_behavior_log (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '现场行为日志主键',
  system_id BIGINT NOT NULL COMMENT '逻辑关联site_system.id',
  source_id BIGINT NOT NULL COMMENT '逻辑关联data_source.id',
  object_type VARCHAR(24) NOT NULL COMMENT 'SYSTEM、POWER_DEVICE或具体部件类型',
  object_id BIGINT NOT NULL COMMENT '按对象类型关联相应主键',
  object_name_snapshot VARCHAR(150) NOT NULL COMMENT '变化时对象名称',
  behavior_type VARCHAR(32) NOT NULL COMMENT '状态方向通信等固定变化类型',
  before_state JSON NULL COMMENT '变化前业务状态，首次观察可空',
  after_state JSON NOT NULL COMMENT '变化后业务状态',
  raw_snapshot JSON NOT NULL COMMENT '有限原始证据及来源批次身份',
  converted_snapshot JSON NOT NULL COMMENT '对应换算结果和质量',
  occurred_at DATETIME(3) NOT NULL COMMENT '变化观察时间，UTC',
  run_id BIGINT NULL COMMENT '有证据时逻辑关联run_record.id',
  operation_id BIGINT NULL COMMENT '有证据时逻辑关联operation_record.id',
  config_version_id BIGINT NOT NULL COMMENT '逻辑关联system_config_version.id',
  dedupe_key VARCHAR(128) NOT NULL COMMENT '补充字段：来源会话批次、对象和变化类型生成的稳定事件键',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '保存时间，UTC',
  PRIMARY KEY (id),
  UNIQUE KEY uk_behavior_dedupe (source_id, dedupe_key) COMMENT '持久任务重放不重复创建行为',
  KEY ix_behavior_time (system_id, occurred_at, id) COMMENT '系统行为按时间分页',
  KEY ix_behavior_object (object_type, object_id, occurred_at, id) COMMENT '对象行为履历',
  KEY ix_behavior_run (run_id, occurred_at, id) COMMENT '运行关联行为',
  KEY ix_behavior_operation (operation_id) COMMENT '操作关联行为',
  CONSTRAINT ck_behavior_object CHECK (object_type IN ('SYSTEM','POWER_DEVICE','TENSION_SENSOR','HEIGHT_ENCODER','DRIVE_MOTOR'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='现场系统和设备行为变化日志';

-- 19 系统 1:N 参数；拟下发和现场读回分开，预留参数可不可写。
CREATE TABLE system_parameter (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '参数主键',
  system_id BIGINT NOT NULL COMMENT '所属系统，物理关联site_system.id',
  parameter_key VARCHAR(64) NOT NULL COMMENT '系统内唯一业务参数键',
  parameter_name VARCHAR(100) NOT NULL COMMENT '中文参数名称',
  unit VARCHAR(16) NOT NULL COMMENT '业务单位；时刻可用HH:mm，间隔用s',
  value_type VARCHAR(16) NOT NULL COMMENT '值类型：TIME_OF_DAY当天时刻、INTEGER整数、DECIMAL小数',
  desired_value VARCHAR(128) NULL COMMENT '规范拟下发值，HH:mm或十进制字符串',
  desired_version BIGINT NOT NULL DEFAULT 0 COMMENT '拟下发版本；同组参数在事务内使用同一版本',
  observed_value VARCHAR(128) NULL COMMENT '最后已知的规范现场读回值',
  observed_at DATETIME(3) NULL COMMENT '最后有效读回时间，UTC',
  observed_quality VARCHAR(16) NOT NULL DEFAULT 'MISSING' COMMENT '读回质量：GOOD有效、INVALID无效、MISSING缺测、STALE过期',
  applied_version BIGINT NULL COMMENT '已确认生效的请求版本，不等于PLC原生版本',
  apply_state VARCHAR(16) NOT NULL DEFAULT 'UNSUPPORTED' COMMENT '生效状态：SAVED保存、PENDING待确认、APPLIED生效、FAILED失败、UNCONFIRMED未确认、UNSUPPORTED未支持',
  writable TINYINT NOT NULL DEFAULT 0 COMMENT '映射是否具备写能力，非用户权限',
  write_mapping_key VARCHAR(100) NULL COMMENT '配置中的下发映射键',
  feedback_mapping_key VARCHAR(100) NULL COMMENT '配置中的现场读回映射键',
  modified_by BIGINT NULL COMMENT '最近平台修改人，逻辑关联user_account.id',
  modified_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '拟下发值最近修改时间，UTC',
  last_operation_id BIGINT NULL COMMENT '逻辑关联operation_record.id',
  PRIMARY KEY (id),
  UNIQUE KEY uk_parameter_key (system_id, parameter_key) COMMENT '系统参数键唯一',
  KEY ix_parameter_state (system_id, apply_state, id) COMMENT '待下发或未确认参数列表',
  CONSTRAINT fk_parameter_system FOREIGN KEY (system_id) REFERENCES site_system(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
  CONSTRAINT ck_parameter_type CHECK (value_type IN ('TIME_OF_DAY','INTEGER','DECIMAL')),
  CONSTRAINT ck_parameter_quality CHECK (observed_quality IN ('GOOD','INVALID','MISSING','STALE')),
  CONSTRAINT ck_parameter_observed CHECK (observed_quality<>'GOOD' OR (observed_value IS NOT NULL AND observed_at IS NOT NULL)),
  CONSTRAINT ck_parameter_apply CHECK (apply_state IN ('SAVED','PENDING','APPLIED','FAILED','UNCONFIRMED','UNSUPPORTED')),
  CONSTRAINT ck_parameter_version CHECK (desired_version>=0 AND (applied_version IS NULL OR (applied_version>=0 AND applied_version<=desired_version))),
  CONSTRAINT ck_parameter_write CHECK (writable IN (0,1) AND (writable=0 OR write_mapping_key IS NOT NULL)),
  CONSTRAINT ck_parameter_applied CHECK (apply_state<>'APPLIED' OR (applied_version IS NOT NULL AND applied_version=desired_version AND observed_value IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='参数拟下发值现场读回及生效状态';

-- 20 智能体首期仅档案；无未经配置的自动控制能力。
CREATE TABLE agent_registry (
  id BIGINT NOT NULL AUTO_INCREMENT COMMENT '智能体主键',
  agent_code VARCHAR(64) NOT NULL COMMENT '智能体唯一编号',
  name VARCHAR(100) NOT NULL COMMENT '智能体名称',
  purpose VARCHAR(500) NOT NULL COMMENT '用途说明',
  status VARCHAR(16) NOT NULL DEFAULT 'DISABLED' COMMENT 'ENABLED启用、DISABLED停用',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间，UTC',
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '修改时间，UTC',
  deleted TINYINT NOT NULL DEFAULT 0 COMMENT '逻辑删除标记',
  PRIMARY KEY (id),
  UNIQUE KEY uk_agent_code (agent_code) COMMENT '智能体编号唯一',
  KEY ix_agent_list (deleted, status, id) COMMENT '智能体管理列表',
  CONSTRAINT ck_agent_status CHECK (status IN ('ENABLED','DISABLED')),
  CONSTRAINT ck_agent_deleted CHECK (deleted IN (0,1))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='智能体管理档案';

-- 21 内部进度：与对应业务变更在同一数据库事务提交。
CREATE TABLE ingestion_checkpoint (
  processor_key VARCHAR(64) NOT NULL COMMENT '处理器键，如运行留样、告警、控制反馈；相互独立推进',
  source_id BIGINT NOT NULL COMMENT '逻辑关联data_source.id',
  source_session VARCHAR(64) NOT NULL COMMENT '适配器会话身份，切换协议后新会话',
  last_committed_sequence BIGINT NOT NULL COMMENT '已顺序完成并提交的采集序号',
  updated_at DATETIME(3) NOT NULL COMMENT '进度提交时间，UTC',
  PRIMARY KEY (processor_key, source_id, source_session),
  KEY ix_checkpoint_source (source_id, source_session) COMMENT '来源恢复及会话进度查询',
  CONSTRAINT ck_checkpoint_sequence CHECK (last_committed_sequence>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='各业务处理器持久提交进度';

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

-- 已有数据库执行一次。既有数据继续按 MEASURED 读取。
ALTER TABLE component_sample
  ADD COLUMN object_name_snapshot JSON NULL COMMENT '留样时动力和部件名称',
  ADD COLUMN sample_origin VARCHAR(16) NOT NULL DEFAULT 'MEASURED' COMMENT 'MEASURED本轮观测，REFERENCE历史参考',
  ADD COLUMN origin_snapshot JSON NULL COMMENT '来源采样ID、轮次、原时间和原因',
  ADD COLUMN business_observed_at DATETIME(3) NULL COMMENT '参考点归属目标轮的业务时间';

ALTER TABLE alarm_event MODIFY rule_id BIGINT NULL COMMENT '旧规则行ID；版本化告警由guidance_snapshot保存触发时解释';

-- MySQL 8. Apply once after the runtime sample origin migration.
ALTER TABLE run_record
  ADD COLUMN runtime_pending_owner VARCHAR(255) NULL COMMENT 'Instance owning the unconfirmed final transaction',
  ADD INDEX ix_runtime_run_pending (runtime_pending_owner,id);

CREATE TABLE run_number_reservation (
  system_id BIGINT NOT NULL,
  run_date DATE NOT NULL,
  last_sequence INT NOT NULL,
  PRIMARY KEY (system_id,run_date)
) ENGINE=InnoDB;

-- MySQL 8. Apply once after V20261118_02__run_commit_recovery.sql.
-- Register the dates of confirmed automatic runs and their measured representative rows.
INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,requested_version,computed_version)
SELECT date_set.system_id,'DAY',date_set.business_date,DATE_ADD(date_set.business_date,INTERVAL 1 DAY),
       UTC_TIMESTAMP(3),'DAILY_TREND_ROLLUP',1,0
FROM (
    SELECT r.system_id,DATE(DATE_ADD(r.started_at,INTERVAL 8 HOUR)) business_date
    FROM run_record r
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.deleted=0 AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
    UNION DISTINCT
    SELECT r.system_id,DATE(DATE_ADD(r.observed_through,INTERVAL 8 HOUR))
    FROM run_record r
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.deleted=0 AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
    UNION DISTINCT
    SELECT f.system_id,DATE(DATE_ADD(f.sampled_at,INTERVAL 8 HOUR))
    FROM component_sample f JOIN run_record r ON r.id=f.run_id AND r.system_id=f.system_id
    WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.deleted=0 AND r.voided_at IS NULL AND COALESCE(r.operation_mode,1)=1
      AND f.batch_anchor=1 AND f.selection_mask<>0 AND f.sample_origin='MEASURED'
) AS date_set
ON DUPLICATE KEY UPDATE requested_version=GREATEST(requested_version,computed_version+1);

-- During backfill the dependent periods also advertise that a committed version is pending.
INSERT INTO period_run_summary(system_id,period_type,period_start,period_end,computed_at,rule_version,requested_version,computed_version)
SELECT bucket.system_id,bucket.kind,bucket.start_day,
       CASE bucket.kind WHEN 'MONTH' THEN DATE_ADD(bucket.start_day,INTERVAL 1 MONTH)
                        WHEN 'QUARTER' THEN DATE_ADD(bucket.start_day,INTERVAL 3 MONTH)
                        WHEN 'HALF_YEAR' THEN DATE_ADD(bucket.start_day,INTERVAL 6 MONTH)
                        ELSE DATE_ADD(bucket.start_day,INTERVAL 1 YEAR) END,
       UTC_TIMESTAMP(3),'DAILY_TREND_ROLLUP',1,0
FROM (
    SELECT DISTINCT p.system_id,k.kind,CASE k.kind
        WHEN 'MONTH' THEN DATE_SUB(p.period_start,INTERVAL (DAYOFMONTH(p.period_start)-1) DAY)
        WHEN 'QUARTER' THEN DATE_ADD(MAKEDATE(YEAR(p.period_start),1),INTERVAL ((QUARTER(p.period_start)-1)*3) MONTH)
        WHEN 'HALF_YEAR' THEN DATE_ADD(MAKEDATE(YEAR(p.period_start),1),INTERVAL (IF(MONTH(p.period_start)>6,6,0)) MONTH)
        ELSE MAKEDATE(YEAR(p.period_start),1) END AS start_day
    FROM period_run_summary p CROSS JOIN (
        SELECT 'MONTH' kind UNION ALL SELECT 'QUARTER' UNION ALL SELECT 'HALF_YEAR' UNION ALL SELECT 'YEAR'
    ) k
    WHERE p.period_type='DAY' AND p.requested_version>p.computed_version
      AND p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR))
) bucket
ON DUPLICATE KEY UPDATE requested_version=GREATEST(requested_version,computed_version+1);

-- Archival SQL may void or restore a confirmed run outside the application.
CREATE TRIGGER trg_run_void_rollup AFTER UPDATE ON run_record FOR EACH ROW
UPDATE period_run_summary p SET p.requested_version=p.requested_version+1
WHERE NOT (OLD.voided_at <=> NEW.voided_at) AND OLD.state='ENDED' AND OLD.runtime_pending_owner IS NULL
  AND p.system_id=OLD.system_id
  AND p.period_start<=DATE(DATE_ADD(OLD.observed_through,INTERVAL 8 HOUR))
  AND p.period_end>DATE(DATE_ADD(OLD.started_at,INTERVAL 8 HOUR))
  AND (p.period_type='DAY' OR p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR)));

ALTER TABLE component_sample ADD INDEX ix_component_period_range (system_id,batch_anchor,sampled_at,run_id);

-- MySQL 8. Apply after _02 and _03 with the old cycle writer stopped.
-- A migration alone must never attest that the history was reconciled.
ALTER TABLE site_system
  ADD COLUMN trend_backfill_verified_at DATETIME(3) NULL COMMENT 'UTC reconciliation time for the first public trend backfill',
  ADD COLUMN trend_history_revision BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT 'Fence for concurrent historical reconciliation',
  ADD COLUMN trend_history_importing TINYINT NOT NULL DEFAULT 0 COMMENT 'An operator has opened an old-history import',
  ADD CONSTRAINT ck_trend_history_importing CHECK (trend_history_importing IN (0,1));

-- _03 still owns requeuing the affected periods. This trigger only advances the evidence fence.
CREATE TRIGGER trg_run_trend_revision AFTER UPDATE ON run_record FOR EACH ROW
UPDATE site_system SET trend_history_revision=trend_history_revision+1
WHERE id=OLD.system_id AND OLD.state='ENDED' AND OLD.runtime_pending_owner IS NULL
  AND NOT (OLD.voided_at <=> NEW.voided_at);

-- 按设备与采集帧保存展示总力。既有数据由单独的回补命令使用同一算法计算。
CREATE TABLE IF NOT EXISTS device_force_total (
  id BIGINT NOT NULL AUTO_INCREMENT,
  system_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  source_session VARCHAR(64) NOT NULL,
  sample_seq BIGINT NOT NULL,
  config_version_id BIGINT NOT NULL,
  mapping_version BIGINT NULL,
  read_group_key VARCHAR(100) NOT NULL,
  run_id BIGINT NULL,
  total_source VARCHAR(16) NOT NULL,
  sampled_at DATETIME(3) NOT NULL,
  direction VARCHAR(16) NOT NULL,
  segment_id VARCHAR(64) NULL,
  height_m DECIMAL(12,2) NULL,
  speed_mpm DECIMAL(12,1) NULL,
  actual_kg DECIMAL(26,6) NULL COMMENT '同批完整实测合力，既有未核实记录为空',
  display_kg DECIMAL(26,6) NULL,
  quality VARCHAR(16) NOT NULL,
  device_name VARCHAR(100) NOT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_device_force_frame (system_id,device_id,source_id,source_session,sample_seq,total_source),
  KEY ix_device_force_time (system_id,sampled_at,id),
  KEY ix_device_force_run (run_id,sampled_at,id),
  CONSTRAINT ck_device_force_source CHECK (total_source IN ('SENSOR_TOTAL','SERVO_TOTAL')),
  CONSTRAINT ck_device_force_value CHECK ((quality='GOOD' AND display_kg IS NOT NULL)
    OR (quality='MISSING' AND display_kg IS NULL AND actual_kg IS NULL)),
  CONSTRAINT ck_device_force_actual CHECK (actual_kg IS NULL OR actual_kg>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- 已确认的整机工作区间及其并集。区间端点为 UTC epoch 毫秒，业务日期为北京时间。
CREATE TABLE IF NOT EXISTS system_work_total (
  system_id BIGINT NOT NULL,
  work_ms BIGINT NOT NULL DEFAULT 0,
  first_evidence_ms BIGINT NULL,
  last_evidence_ms BIGINT NULL,
  PRIMARY KEY (system_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_cursor (
  system_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  session_key VARCHAR(180) NOT NULL,
  last_sequence BIGINT NOT NULL,
  observed_ms BIGINT NOT NULL,
  work_state VARCHAR(16) NOT NULL,
  PRIMARY KEY (system_id,source_id)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_day (
  system_id BIGINT NOT NULL,
  business_date DATE NOT NULL,
  work_ms BIGINT NOT NULL,
  PRIMARY KEY (system_id,business_date)
) ENGINE=InnoDB;

CREATE TABLE IF NOT EXISTS system_work_interval (
  system_id BIGINT NOT NULL,
  business_date DATE NOT NULL,
  start_ms BIGINT NOT NULL,
  end_ms BIGINT NOT NULL,
  PRIMARY KEY (system_id,business_date,start_ms),
  KEY ix_system_work_interval_end (system_id,business_date,end_ms,start_ms),
  CONSTRAINT ck_system_work_interval CHECK (start_ms<end_ms)
) ENGINE=InnoDB;

-- MySQL 8. Apply once to the target history schema while runtime writers are stopped.
-- Keep the existing association columns so a deployment can roll back the application.
ALTER TABLE site_system
  ADD COLUMN alarm_change_sequence BIGINT NOT NULL DEFAULT 0 COMMENT 'Committed alarm cursor for this system';

ALTER TABLE alarm_event
  ADD COLUMN run_code VARCHAR(64) NULL COMMENT 'Public code of the confirmed automatic run that first triggered the alarm',
  ADD COLUMN opened_change_sequence BIGINT NULL COMMENT 'Committed OPENED cursor; null for pre-cutover rows',
  ADD COLUMN ended_change_sequence BIGINT NULL COMMENT 'Committed ENDED cursor; null for pre-cutover endings',
  ADD KEY ix_alarm_public_run (system_id,run_code),
  ADD UNIQUE KEY uk_alarm_open_sequence (system_id,opened_change_sequence),
  ADD UNIQUE KEY uk_alarm_end_sequence (system_id,ended_change_sequence);

-- Only a proved trigger identity in the same system qualifies. Legacy participation arrays are unused.
UPDATE alarm_event e
LEFT JOIN run_record by_id ON by_id.id=e.run_id_at_trigger AND by_id.system_id=e.system_id
LEFT JOIN run_record by_key ON by_key.system_id=e.system_id
  AND by_key.record_key=JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.recordCode'))
JOIN run_record confirmed ON confirmed.id=COALESCE(by_id.id,by_key.id) AND confirmed.system_id=e.system_id
SET e.run_code=confirmed.run_code
WHERE e.run_code IS NULL
  AND (e.run_id_at_trigger IS NULL OR by_id.id IS NOT NULL)
  AND (by_id.id IS NULL
    OR JSON_EXTRACT(e.event_snapshot,'$.recordCode') IS NULL
    OR JSON_TYPE(JSON_EXTRACT(e.event_snapshot,'$.recordCode'))='NULL'
    OR by_id.record_key=JSON_UNQUOTE(JSON_EXTRACT(e.event_snapshot,'$.recordCode')))
  AND confirmed.state='ENDED' AND confirmed.runtime_pending_owner IS NULL
  AND confirmed.deleted=0 AND confirmed.voided_at IS NULL AND COALESCE(confirmed.operation_mode,1)=1;

-- External archival SQL can void a run. Its alarms and lifecycle cursors are retained.
CREATE TRIGGER trg_run_void_alarm_association AFTER UPDATE ON run_record FOR EACH ROW
UPDATE alarm_event e SET e.run_code=NULL
WHERE OLD.voided_at IS NULL AND NEW.voided_at IS NOT NULL
  AND e.system_id=OLD.system_id AND e.run_code=OLD.run_code;

-- MySQL 8. Before running, drain the automatic rounds and manual work segments, stop legacy
-- writers, and reconcile system_work_total with the already recorded day and interval amounts.
ALTER TABLE site_system
  ADD COLUMN work_timing_cutover_ms BIGINT NOT NULL DEFAULT 0 COMMENT 'Unix milliseconds at which the new timing rule begins',
  ADD COLUMN legacy_work_baseline_ms BIGINT NOT NULL DEFAULT 0 COMMENT 'Previously credited system work at the timing cutover';

-- Capture the same UTC instant for every existing system. New system rows default to the new rule.
SET @work_timing_cutover_ms=CAST(UNIX_TIMESTAMP(CURRENT_TIMESTAMP(3))*1000 AS UNSIGNED);
UPDATE site_system s LEFT JOIN system_work_total t ON t.system_id=s.id
SET s.work_timing_cutover_ms=@work_timing_cutover_ms,s.legacy_work_baseline_ms=COALESCE(t.work_ms,0);

-- Existing runs keep their timing basis unset until reliable evidence supports a separate backfill.
ALTER TABLE run_record
  ADD COLUMN motion_timing_basis VARCHAR(24) NULL COMMENT 'CONFIRMED_MOTION only for settled runs with verified up and down movements';

CREATE TABLE system_work_settlement (
  system_id BIGINT NOT NULL,
  source_id BIGINT NOT NULL,
  settlement_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  segment_key VARCHAR(180) NOT NULL,
  run_id BIGINT NULL,
  motion_ms BIGINT NULL,
  interval_snapshot JSON NOT NULL,
  settled_at DATETIME(3) NOT NULL,
  PRIMARY KEY (system_id,source_id,settlement_type,segment_key),
  UNIQUE KEY uk_work_settlement_run (run_id),
  CONSTRAINT ck_work_settlement_type CHECK (
    (settlement_type='AUTOMATIC' AND run_id IS NOT NULL AND motion_ms IS NOT NULL)
    OR (settlement_type='MANUAL' AND run_id IS NULL AND motion_ms IS NULL)),
  CONSTRAINT ck_work_settlement_motion CHECK (motion_ms IS NULL OR motion_ms>=0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- MySQL 8.0. Run after the work-timing settlement migration and with writers stopped.
CREATE TABLE IF NOT EXISTS system_work_period (
  system_id BIGINT NOT NULL,
  period_type VARCHAR(16) NOT NULL,
  period_start DATE NOT NULL,
  period_end DATE NOT NULL,
  work_ms BIGINT NULL,
  requested_version BIGINT NOT NULL DEFAULT 1,
  computed_version BIGINT NOT NULL DEFAULT 0,
  computed_at DATETIME(3) NULL,
  PRIMARY KEY (system_id,period_type,period_start),
  CONSTRAINT ck_system_work_period_range CHECK (period_start < period_end),
  CONSTRAINT ck_system_work_period_type CHECK (period_type IN ('DAY','MONTH','QUARTER','HALF_YEAR','YEAR'))
) ENGINE=InnoDB;

-- Queue periods represented by the existing settled day totals. No runtime history is rewritten.
INSERT INTO system_work_period(system_id,period_type,period_start,period_end)
SELECT DISTINCT system_id,period_type,period_start,
    CASE period_type
        WHEN 'DAY' THEN DATE_ADD(period_start,INTERVAL 1 DAY)
        WHEN 'MONTH' THEN DATE_ADD(period_start,INTERVAL 1 MONTH)
        WHEN 'QUARTER' THEN DATE_ADD(period_start,INTERVAL 3 MONTH)
        WHEN 'HALF_YEAR' THEN DATE_ADD(period_start,INTERVAL 6 MONTH)
        ELSE DATE_ADD(period_start,INTERVAL 1 YEAR)
    END
FROM (
    SELECT system_id,'DAY' period_type,business_date period_start FROM system_work_day
    UNION ALL
    SELECT system_id,'MONTH',DATE_SUB(business_date,INTERVAL (DAYOFMONTH(business_date)-1) DAY) FROM system_work_day
    UNION ALL
    SELECT system_id,'QUARTER',DATE_ADD(MAKEDATE(YEAR(business_date),1),INTERVAL ((QUARTER(business_date)-1)*3) MONTH) FROM system_work_day
    UNION ALL
    SELECT system_id,'HALF_YEAR',DATE_ADD(MAKEDATE(YEAR(business_date),1),INTERVAL (IF(MONTH(business_date)<7,0,6)) MONTH) FROM system_work_day
    UNION ALL
    SELECT system_id,'YEAR',MAKEDATE(YEAR(business_date),1) FROM system_work_day
) AS periods
ON DUPLICATE KEY UPDATE requested_version=system_work_period.requested_version+1;

-- MySQL 8. A historical height correction requests both value bases for the affected period version.
-- Committed version, height snapshots and other aggregation keys remain visible until the rebuild commits.
ALTER TABLE period_run_summary
  ADD COLUMN actual_height_rebuild_pending TINYINT NOT NULL DEFAULT 0
    COMMENT 'Rebuild measured and display height summaries for the pending historical correction',
  ADD CONSTRAINT ck_period_actual_height_rebuild CHECK (actual_height_rebuild_pending IN (0,1));

-- 为新留样规则增加元数据，已有记录继续使用原规则。
ALTER TABLE component_sample
  ADD COLUMN detail_rule_version VARCHAR(32) NULL COMMENT '正式拉力明细留样规则',
  ADD COLUMN detail_height_m DECIMAL(12,6) NULL COMMENT '逐米留样的十厘米格高',
  ADD COLUMN motion_event VARCHAR(16) NULL COMMENT 'UP、DOWN、BOTTOM_STOP 或 TOP_STOP',
  ADD COLUMN speed_basis VARCHAR(24) NULL COMMENT 'MEASURED、HEIGHT_DELTA 或 CONFIRMED_STOP',
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND speed_mpm IS NOT NULL AND speed_mpm>=0
    AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND ((motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL
          AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm=0))
  ));

-- 先停止旧后端并结算待写，保留已有明细原值。
ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND speed_mpm IS NOT NULL AND speed_mpm>=0
    AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version='METER_FORCE_V2' AND speed_mpm>0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        OR (detail_rule_version<>'METER_FORCE_V2' AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm=0)
    )
  ));

CREATE TABLE run_force_representative (
  run_id BIGINT NOT NULL,
  device_id BIGINT NOT NULL,
  component_id BIGINT NOT NULL,
  representative_height_m DECIMAL(12,6) NOT NULL,
  source_sample_id BIGINT NOT NULL,
  actual_height_m DECIMAL(12,6) NULL,
  display_kg DECIMAL(20,6) NOT NULL,
  speed_mpm DECIMAL(12,6) NULL,
  sampled_at DATETIME(3) NOT NULL,
  PRIMARY KEY (run_id,device_id,component_id,representative_height_m),
  UNIQUE KEY uk_force_representative_sample (source_sample_id),
  CONSTRAINT fk_force_representative_run FOREIGN KEY (run_id) REFERENCES run_record(id) ON DELETE CASCADE,
  CONSTRAINT fk_force_representative_sample FOREIGN KEY (source_sample_id) REFERENCES component_sample(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin COMMENT='自动运行半米代表点及源明细';

-- 可追溯旧代表仅补登记子表。实测优先于历史参考，同口径重复使用最早落库的行。
INSERT INTO run_force_representative(run_id,device_id,component_id,representative_height_m,source_sample_id,
                                      actual_height_m,display_kg,speed_mpm,sampled_at)
SELECT run_id,device_id,component_id,selected_height_m,id,
       IF(sample_origin='REFERENCE',NULL,context_height_m),display_value,speed_mpm,sampled_at
FROM (
  SELECT p.run_id,p.device_id,p.component_id,p.selected_height_m,p.id,p.sample_origin,p.context_height_m,
         p.display_value,p.speed_mpm,p.sampled_at,
         ROW_NUMBER() OVER (PARTITION BY p.run_id,p.device_id,p.component_id,p.selected_height_m
                            ORDER BY (p.sample_origin='MEASURED') DESC,p.id) AS candidate
  FROM component_sample p JOIN run_record r ON r.id=p.run_id
  WHERE r.state='ENDED' AND r.runtime_pending_owner IS NULL AND r.deleted=0 AND r.voided_at IS NULL
    AND COALESCE(r.operation_mode,1)=1 AND p.selection_reason='HEIGHT_REPRESENTATIVE'
    AND p.selected_height_m IS NOT NULL AND p.direction='UP' AND p.quality='GOOD'
    AND p.metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND p.unit='kg' AND p.display_value IS NOT NULL
    AND p.sample_origin IN ('MEASURED','REFERENCE')
) eligible
WHERE candidate=1
ON DUPLICATE KEY UPDATE source_sample_id=run_force_representative.source_sample_id;

-- MySQL 8. Install write hooks before the first backfill, then verify and switch readers.
CREATE TABLE IF NOT EXISTS force_collection_day (
  system_id BIGINT NOT NULL,
  list_kind VARCHAR(24) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  collection_day DATE NOT NULL,
  PRIMARY KEY (system_id,list_kind,collection_day),
  CONSTRAINT ck_force_collection_kind CHECK (list_kind IN ('FORCE_READINGS','DEVICE_FORCE_TOTALS'))
) ENGINE=InnoDB COMMENT='管理页可见采集日，和业务行同事务维护';

-- V2 手动留样与 V3 自动留样均可保留有有效拉力、但无可信速度的运动点。
ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (detail_rule_version<>'METER_FORCE_V3' OR operation_mode=1)
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version IN ('METER_FORCE_V2','METER_FORCE_V3') AND (
          (speed_mpm IS NULL AND speed_basis='UNAVAILABLE')
          OR (speed_mpm IS NOT NULL AND speed_mpm>0 AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        ))
        OR (detail_rule_version NOT IN ('METER_FORCE_V2','METER_FORCE_V3') AND speed_mpm IS NOT NULL AND speed_mpm>=0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm IS NOT NULL AND speed_mpm=0)
    )
  ));

-- 本机运动后的实测停稳点。实测高度保存在 context_height_m，速度为零。
ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED' AND quality='GOOD'
    AND context_height_m IS NOT NULL AND actual_value IS NOT NULL AND display_value IS NOT NULL AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (detail_rule_version<>'METER_FORCE_V3' OR operation_mode=1)
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version IN ('METER_FORCE_V2','METER_FORCE_V3') AND (
          (speed_mpm IS NULL AND speed_basis='UNAVAILABLE')
          OR (speed_mpm IS NOT NULL AND speed_mpm>0 AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        ))
        OR (detail_rule_version NOT IN ('METER_FORCE_V2','METER_FORCE_V3') AND speed_mpm IS NOT NULL AND speed_mpm>=0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP','MOTION_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm IS NOT NULL AND speed_mpm=0)
    )
  ));

ALTER TABLE component_sample
  DROP CHECK ck_meter_force_detail,
  ADD CONSTRAINT ck_meter_force_detail CHECK (detail_rule_version IS NULL OR (
    metric_code IN ('ROPE_FORCE','MOTOR_FORCE') AND sample_origin='MEASURED'
    AND context_height_m IS NOT NULL AND ((quality='GOOD' AND actual_value IS NOT NULL AND display_value IS NOT NULL)
      OR (metric_code='ROPE_FORCE' AND quality='INVALID' AND quality_reason IS NOT NULL AND actual_value IS NULL AND display_value=0 AND display_value IS NOT NULL)) AND segment_id IS NOT NULL
    AND operation_mode IS NOT NULL AND motion_event IS NOT NULL AND speed_basis IS NOT NULL
    AND (detail_rule_version<>'METER_FORCE_V3' OR operation_mode=1)
    AND (
      (motion_event IN ('UP','DOWN') AND detail_height_m IS NOT NULL AND (
        (detail_rule_version IN ('METER_FORCE_V2','METER_FORCE_V3') AND (
          (speed_mpm IS NULL AND speed_basis='UNAVAILABLE')
          OR (speed_mpm IS NOT NULL AND speed_mpm>0 AND speed_basis IN ('MEASURED','HEIGHT_DELTA','APPLIED_SETTING'))
        ))
        OR (detail_rule_version NOT IN ('METER_FORCE_V2','METER_FORCE_V3') AND speed_mpm IS NOT NULL AND speed_mpm>=0
            AND speed_basis IN ('MEASURED','HEIGHT_DELTA'))
      ))
      OR (motion_event IN ('BOTTOM_STOP','TOP_STOP','MOTION_STOP') AND detail_height_m IS NULL
          AND speed_basis='CONFIRMED_STOP' AND speed_mpm IS NOT NULL AND speed_mpm=0)
    )
  ));


ALTER TABLE device_force_total DROP CHECK ck_device_force_value,
  ADD CONSTRAINT ck_device_force_value CHECK (
    (quality='GOOD' AND display_kg IS NOT NULL)
    OR (total_source='SENSOR_TOTAL' AND quality='PARTIAL' AND actual_kg IS NOT NULL AND display_kg IS NOT NULL)
    OR (quality='MISSING' AND display_kg IS NULL AND actual_kg IS NULL));

-- Imported runs can reference a foreign configuration snapshot without publishing a PLC configuration or creating a draft.
ALTER TABLE system_config_version DROP CHECK ck_config_publish,
 ADD CONSTRAINT ck_config_publish CHECK (
   (status IN ('DRAFT','HISTORY') AND published_by IS NULL AND published_at IS NULL)
   OR (status='PUBLISHED' AND published_by IS NOT NULL AND published_at IS NOT NULL));


ALTER TABLE component_sample
  ADD INDEX ix_force_management (system_id,sampled_at,source_id,device_id,component_id,run_id,metric_code,unit,sample_origin,source_session,sample_seq),
  ALGORITHM=INPLACE, LOCK=NONE;
ALTER TABLE device_force_total
  ADD INDEX ix_total_management (system_id,sampled_at,source_id,device_id,run_id,total_source,quality,source_session,sample_seq),
  ALGORITHM=INPLACE, LOCK=NONE;

DROP TRIGGER IF EXISTS trg_run_visibility_rollup;
CREATE TRIGGER trg_run_visibility_rollup AFTER UPDATE ON run_record FOR EACH ROW
UPDATE period_run_summary p SET p.requested_version=GREATEST(p.requested_version,p.computed_version)+1,
    p.actual_height_rebuild_pending=1
WHERE OLD.deleted<>NEW.deleted AND OLD.runtime_pending_owner IS NULL
  AND p.system_id=OLD.system_id
  AND p.period_start<=DATE(DATE_ADD(OLD.observed_through,INTERVAL 8 HOUR))
  AND p.period_end>DATE(DATE_ADD(OLD.started_at,INTERVAL 8 HOUR))
  AND (p.period_type='DAY' OR p.period_start<DATE(DATE_ADD(UTC_TIMESTAMP(),INTERVAL 8 HOUR)));

DROP TRIGGER IF EXISTS trg_run_visibility_revision;
CREATE TRIGGER trg_run_visibility_revision AFTER UPDATE ON run_record FOR EACH ROW
UPDATE site_system SET trend_history_revision=trend_history_revision+1
WHERE id=OLD.system_id AND OLD.runtime_pending_owner IS NULL AND OLD.deleted<>NEW.deleted;
