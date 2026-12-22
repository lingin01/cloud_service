package com.company.project.service.cleaning;

import com.company.project.domain.bo.OperationMode;

import java.time.Duration;
import java.time.Instant;

final class AutomaticRunLifecycle {
    enum Decision { KEEP, WAIT, DISCARD, FINISH_ABNORMAL, END_DIRECTION_TIMEOUT }
    enum Direction { UP, DOWN, STOP, UNKNOWN }

    private Instant disconnectedAt;
    private Instant recoveredAt;
    private Instant directionDeadline;
    private Instant offlineDeadline;
    private Instant manualAt;
    private boolean manualRecovery;
    private boolean ascentBeforeManual;

    record State(Instant disconnectedAt, Instant recoveredAt, Instant directionDeadline, Instant offlineDeadline,
                 Instant manualAt, boolean manualRecovery, boolean ascentBeforeManual) {}

    State checkpoint() {
        return new State(disconnectedAt,recoveredAt,directionDeadline,offlineDeadline,manualAt,manualRecovery,ascentBeforeManual);
    }

    void restore(State state) {
        disconnectedAt=state.disconnectedAt();
        recoveredAt=state.recoveredAt();
        directionDeadline=state.directionDeadline();
        offlineDeadline=state.offlineDeadline();
        manualAt=state.manualAt();
        manualRecovery=state.manualRecovery();
        ascentBeforeManual=state.ascentBeforeManual();
    }

    Decision observe(Instant now, boolean online, OperationMode mode, Direction direction, boolean hasAscent,
                     boolean completedAscent, Duration offlineLimit, Duration directionLimit) {
        return observe(now,online,mode,direction,hasAscent,completedAscent,Direction.UP,offlineLimit,directionLimit);
    }

    Decision observe(Instant now, boolean online, OperationMode mode, Direction direction, boolean hasMotion,
                     boolean completedSegment, Direction expected, Duration offlineLimit, Duration directionLimit) {
        var expired = expire(now);
        if (expired != Decision.KEEP) return expired;
        if (!online) {
            if (disconnectedAt == null || recoveredAt != null) {
                disconnectedAt = now;
                offlineDeadline = now.plus(offlineLimit);
                recoveredAt = directionDeadline = null;
            }
            return Decision.WAIT;
        }
        if (disconnectedAt != null) {
            if (recoveredAt == null) {
                recoveredAt = now;
                offlineDeadline = null;
                directionDeadline = now.plus(directionLimit);
                return Decision.WAIT;
            }
            if (direction == Direction.UNKNOWN) return Decision.WAIT;
            boolean longGap = Duration.between(disconnectedAt, recoveredAt).compareTo(Duration.ofMinutes(10)) > 0;
            disconnectedAt = recoveredAt = directionDeadline = null;
            if (manualAt == null && ((!longGap && !hasMotion) || (longGap && direction != expected)))
                return Decision.DISCARD;
        }
        if (mode == OperationMode.MANUAL && manualAt == null) {
            manualAt = now;
            ascentBeforeManual = completedSegment;
        }
        if (manualAt == null) return Decision.KEEP;
        if (mode == OperationMode.AUTO) manualRecovery = true;
        if (!manualRecovery && now.isBefore(manualAt.plus(Duration.ofMinutes(5)))) return Decision.WAIT;
        if (direction == Direction.UNKNOWN || mode == null) {
            manualRecovery = true;
            if (directionDeadline == null) directionDeadline = now.plus(directionLimit);
            return Decision.WAIT;
        }
        directionDeadline = null;
        if (manualRecovery) {
            if (direction == Direction.STOP) return Decision.WAIT;
            if (direction != expected) return Decision.FINISH_ABNORMAL;
            if (mode != OperationMode.AUTO) return Decision.WAIT;
            manualAt = directionDeadline = null;
            manualRecovery = false;
            return Decision.KEEP;
        }
        return direction != Direction.STOP && ascentBeforeManual ? Decision.FINISH_ABNORMAL : Decision.DISCARD;
    }

    Decision expire(Instant now) {
        if (offlineDeadline != null && !now.isBefore(offlineDeadline)) return Decision.DISCARD;
        if (directionDeadline != null && !now.isBefore(directionDeadline)) return Decision.END_DIRECTION_TIMEOUT;
        return Decision.KEEP;
    }

    void awaitObservation(Instant lastValid, Duration retention) {
        disconnectedAt = lastValid;
        offlineDeadline = lastValid.plus(retention);
        recoveredAt = null;
        directionDeadline = null;
    }

    boolean awaitingObservation() {
        return disconnectedAt != null;
    }

    void resumeObservation() {
        disconnectedAt = recoveredAt = directionDeadline = offlineDeadline = null;
    }
}
