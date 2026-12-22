package com.company.project.domain.param.cleaning;
/** 已绑定操作账号、目标 PLC 和请求号的急停业务输入。 */
public record EmergencyStopParam(CleaningOperationContext context, String reason, RealtimeState clientRealtimeState) {
    public EmergencyStopParam(CleaningOperationContext context,String reason) { this(context,reason,null); }

    public enum RealtimeState {
        ONLINE, OFFLINE, DISCONNECTING, REALTIME_INTERRUPTED;

        public boolean blocksSend() { return this!=ONLINE; }
    }

    public boolean clientBlocksSend() { return clientRealtimeState!=null && clientRealtimeState.blocksSend(); }
}
