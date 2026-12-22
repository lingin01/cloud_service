package com.company.project.domain.bo;

import java.time.Instant;
import java.util.Map;

/** 平台保存与PLC生效分别表达，初始保存版本由数据库返回0。 */
public record StoredSettingsBo(long savedVersion, CleaningSettingsBo saved, Long appliedVersion,
                               CleaningSettingsBo applied, String state, String message,String requestId,String commandCode,
                               CleaningCommandStatusBo receipt, Map<String, Observation> observations) {
    public record Observation(Instant observedAt, String quality) { }

    public StoredSettingsBo(long version,CleaningSettingsBo saved,Long appliedVersion,CleaningSettingsBo applied,
                            String state,String message,String requestId,String commandCode,CleaningCommandStatusBo receipt) {
        this(version,saved,appliedVersion,applied,state,message,requestId,commandCode,receipt,Map.of());
    }
    public StoredSettingsBo(long version,CleaningSettingsBo saved,Long appliedVersion,CleaningSettingsBo applied,String state,String message) {
        this(version,saved,appliedVersion,applied,state,message,null,null,null);
    }
    public StoredSettingsBo(long version,CleaningSettingsBo saved,Long appliedVersion,CleaningSettingsBo applied,
                            String state,String message,String requestId,String commandCode) {
        this(version,saved,appliedVersion,applied,state,message,requestId,commandCode,null);
    }
    public StoredSettingsBo withReceipt(CleaningCommandStatusBo receipt) {
        return new StoredSettingsBo(savedVersion,saved,appliedVersion,applied,state,message,receipt.requestId(),receipt.commandId(),receipt,observations);
    }
}
