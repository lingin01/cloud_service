package com.company.project.service.cleaning;

import com.company.project.domain.bo.SystemRealtimeStatusBo.Status;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.telemetry.RunHistoryBo.Event;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 按动作和测量变化留存现场行为。每台 PLC 各自维护上次留存值和停留起点。 */
final class PlcBehaviorTracker {
    private static final Duration SNAPSHOT_INTERVAL = Duration.ofSeconds(5);
    private static final Duration LONG_HOLD = Duration.ofMinutes(1);

    private enum Action {
        TOP_WAIT("顶部等待"), STANDBY("等待"), UP("上行"), DOWN("下行"), MIXED("各动力设备方向不同"),
        HOLD("停留"), MAINTENANCE("进入检修"), FAULT("停止（故障）");

        private final String text;
        Action(String text) { this.text = text; }
    }

    private Action lastAction;
    private TelemetrySample lastSaved;
    private Instant holdStarted;
    private boolean longHoldRecorded;

    /** 返回本批值得留存的一条行为。通信过程已有独立事件，设备故障也继续进入告警流程。 */
    Event observe(TelemetrySample sample, boolean inAutomaticRun, String recordCode) {
        var status = sample.status();
        if (status == null || !status.online()) {
            lastAction = null;
            lastSaved = null;
            holdStarted = null;
            longHoldRecorded = false;
            return null;
        }
        Action action = action(sample, inAutomaticRun);
        if (action == null) return null;

        Instant at = sample.sampledAt();
        boolean changed = action != lastAction;
        boolean firstStandby = changed && lastAction == null && action == Action.STANDBY;
        lastAction = action;
        if (changed) {
            holdStarted = action == Action.HOLD ? at : null;
            longHoldRecorded = false;
        }
        boolean longHold = holdStarted != null && !longHoldRecorded
                && Duration.between(holdStarted, at).compareTo(LONG_HOLD) >= 0;
        boolean snapshotDue = action != Action.TOP_WAIT && inAutomaticRun && (lastSaved == null
                || Duration.between(lastSaved.sampledAt(), at).compareTo(SNAPSHOT_INTERVAL) >= 0);
        if (firstStandby || !(changed || longHold || snapshotDue)) return null;

        lastSaved = sample;
        if (longHold) longHoldRecorded = true;
        String text = longHold ? "持续停留已满 1 分钟" : action.text;
        return new Event("EVT-" + UUID.randomUUID(), sample.deviceId(), recordCode,
                longHold ? "LONG_HOLD" : action.name(), "PLC", null, 0,
                Event.PLC_BEHAVIOR_TYPE, text, false, null, at, at, 1, sample, null);
    }

    private static Action action(TelemetrySample sample, boolean inAutomaticRun) {
        var status = sample.status();
        if (status.statusValid() && status.systemStatus() == Status.MAINTENANCE) return Action.MAINTENANCE;
        if (status.statusValid() && status.systemStatus() == Status.FAULT) return Action.FAULT;
        var directions = sample.winches().stream().map(TelemetrySample.WinchSample::direction).toList();
        boolean up = directions.contains("UP") || "UP".equals(status.direction());
        boolean down = directions.contains("DOWN") || "DOWN".equals(status.direction());
        if (up && down || "MIXED".equals(status.direction())) return Action.MIXED;
        if (up) return Action.UP;
        if (down) return Action.DOWN;
        if (directions.isEmpty() || directions.stream().anyMatch(direction -> !"STOP".equals(direction))) return null;
        if (status.statusValid() && status.systemStatus() == Status.TOP_WAIT) return Action.TOP_WAIT;
        if (inAutomaticRun || status.statusValid() && status.systemStatus() == Status.RUNNING) return Action.HOLD;
        return status.statusValid() && status.systemStatus() == Status.STANDBY ? Action.STANDBY : null;
    }
}
