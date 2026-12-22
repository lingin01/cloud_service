package com.company.project.domain.bo;

import com.company.project.domain.bo.plc.PlcParameterMapping;
import com.company.project.domain.bo.plc.PlcOperationResultBo;
import java.time.Instant;

/** PLC 操作状态；协议写入确认与实际设备动作分别核对。 */
public record CleaningCommandStatusBo(String requestId, String commandId,
        String deviceId, String type, State state, String code, String message,
        Instant createdAt, Instant expiresAt, Instant updatedAt, Transport transport, PlcParameterMapping.Feedback parameterFeedback) {
    public CleaningCommandStatusBo(String requestId, String commandId, String deviceId, String type, State state,
            String code, String message, Instant createdAt, Instant expiresAt, Instant updatedAt, Transport transport) {
        this(requestId,commandId,deviceId,type,state,code,message,createdAt,expiresAt,updatedAt,transport,null);
    }
    public CleaningCommandStatusBo(String requestId, String commandId, String deviceId, String type, State state,
            String code, String message, Instant createdAt, Instant expiresAt, Instant updatedAt) {
        this(requestId, commandId, deviceId, type, state, code, message, createdAt, expiresAt, updatedAt, null);
    }
    public record Transport(boolean sent, boolean acknowledged, int confirmedWrites, Instant completedAt,
                            PlcParameterMapping.WriteEvidence parameterWrites, String resultCode) {
        public Transport(boolean sent, boolean acknowledged, int confirmedWrites, Instant completedAt) {
            this(sent,acknowledged,confirmedWrites,completedAt,null,null);
        }
        public boolean parameterDispatchConfirmed() {
            return sent && acknowledged && confirmedWrites == 8 && PlcOperationResultBo.COMMIT_CONFIRMED.equals(resultCode);
        }
        public boolean parameterDispatchBlocked() {
            return PlcOperationResultBo.NOT_SUBMITTED.equals(resultCode);
        }
    }
    public CleaningCommandStatusBo withParameterFeedback(PlcParameterMapping.Feedback feedback,String explanation) {
        return new CleaningCommandStatusBo(requestId,commandId,deviceId,type,state,code,explanation,createdAt,expiresAt,
                Instant.now(),transport,feedback);
    }

    public boolean awaitingParameterReadback() {
        return "update_cleaning_parameters".equals(type) && state == State.UNCONFIRMED
                && transport != null && transport.sent()
                && !PlcOperationResultBo.COMMIT_UNKNOWN.equals(transport.resultCode())
                && !"PLC_SETTINGS_READBACK_TIMEOUT".equals(code) && !"DEVICE_RESULT_TIMEOUT".equals(code)
                && !"COMMAND_DISPATCH_UNKNOWN".equals(code);
    }
    public enum State {
        CREATED, QUEUED,
        SUCCEEDED, REJECTED, FAILED, UNCONFIRMED, BLOCKED;

        /** 成功、拒绝、失败和阻断属于终态。未确认还可由后续反馈推进。 */
        public boolean terminal() {
            return this == SUCCEEDED || this == REJECTED || this == FAILED || this == BLOCKED;
        }

        /** 状态顺序显式表达，避免移除传输状态后 ordinal 比较改变原业务含义。 */
        public boolean canAdvanceTo(State next) {
            if (next == null) return false;
            if (next == this) return true;
            if (terminal()) return false;
            return switch (this) {
                case CREATED -> next == QUEUED || next == REJECTED || next == BLOCKED
                        || next == FAILED || next == UNCONFIRMED;
                case QUEUED -> next == SUCCEEDED
                        || next == REJECTED || next == FAILED || next == UNCONFIRMED;
                case UNCONFIRMED -> next == SUCCEEDED || next == FAILED || next == REJECTED;
                default -> false;
            };
        }
    }
}
