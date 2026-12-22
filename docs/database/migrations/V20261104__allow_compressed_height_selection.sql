-- 适用于已有 V2 业务库。先选择目标库、停止后端并备份。
-- 兼容旧节点位 1 和压缩节点位 64，保留选中设备与原因码的一致性检查。
-- 四台约束一起替换，保留已有采样值，允许待写队列按原样补写。
ALTER TABLE cleaning_up_sample
    DROP CHECK ck_sample_w1_selection,
    DROP CHECK ck_sample_w2_selection,
    DROP CHECK ck_sample_w3_selection,
    DROP CHECK ck_sample_w4_selection,
    MODIFY COLUMN w1_selection_reason_mask TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '1旧高度节点2起点4终点8异常16极值32重连或显式来源64压缩节点128区间终点',
    MODIFY COLUMN w2_selection_reason_mask TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '1旧高度节点2起点4终点8异常16极值32重连或显式来源64压缩节点128区间终点',
    MODIFY COLUMN w3_selection_reason_mask TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '1旧高度节点2起点4终点8异常16极值32重连或显式来源64压缩节点128区间终点',
    MODIFY COLUMN w4_selection_reason_mask TINYINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '1旧高度节点2起点4终点8异常16极值32重连或显式来源64压缩节点128区间终点',
    ADD CONSTRAINT ck_sample_w1_selection CHECK (w1_height_selected IN (0,1) AND w1_selection_reason_mask BETWEEN 0 AND 255 AND ((selection_mask & 1) <> 0) = (w1_selection_reason_mask <> 0) AND (w1_height_selected = ((w1_selection_reason_mask & 65) <> 0))),
    ADD CONSTRAINT ck_sample_w2_selection CHECK (w2_height_selected IN (0,1) AND w2_selection_reason_mask BETWEEN 0 AND 255 AND ((selection_mask & 2) <> 0) = (w2_selection_reason_mask <> 0) AND (w2_height_selected = ((w2_selection_reason_mask & 65) <> 0))),
    ADD CONSTRAINT ck_sample_w3_selection CHECK (w3_height_selected IN (0,1) AND w3_selection_reason_mask BETWEEN 0 AND 255 AND ((selection_mask & 4) <> 0) = (w3_selection_reason_mask <> 0) AND (w3_height_selected = ((w3_selection_reason_mask & 65) <> 0))),
    ADD CONSTRAINT ck_sample_w4_selection CHECK (w4_height_selected IN (0,1) AND w4_selection_reason_mask BETWEEN 0 AND 255 AND ((selection_mask & 8) <> 0) = (w4_selection_reason_mask <> 0) AND (w4_height_selected = ((w4_selection_reason_mask & 65) <> 0)));
