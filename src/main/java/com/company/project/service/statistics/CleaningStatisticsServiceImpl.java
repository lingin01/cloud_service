package com.company.project.service.statistics;
import com.company.project.domain.bo.TelemetrySample;
import com.company.project.domain.bo.RuntimeProcessingConfiguration;
import com.company.project.domain.bo.statistics.CleaningStatisticsBo;
import com.company.project.service.CleaningStatisticsService;
import org.springframework.stereotype.Service;
import com.company.project.info.buffer.cleaning.OrdinaryWriteBuffer;
/** 统计门面只委派：样本累计与历史事务保存由各自辅助类承担。 */
@Service
public class CleaningStatisticsServiceImpl implements CleaningStatisticsService,AutoCloseable, com.company.project.domain.bo.plc.ArchiveSettlement {
    @Override public String archiveEvidence(){return runtime.archiveEvidence();}
    @Override public Stage archiveStage(){return Stage.WRITES;}
    @Override public boolean settledForArchive(){return runtime!=null && runtime.settledForArchive();}

    private final SampleStatistics samples=new SampleStatistics();
    private RuntimeHistory runtime;
    public CleaningStatisticsServiceImpl() { }
    public CleaningStatisticsServiceImpl(
            org.springframework.beans.factory.ObjectProvider<com.company.project.repository.cleaning.RuntimeHistoryDao> store,
            org.springframework.beans.factory.ObjectProvider<com.company.project.info.buffer.cleaning.DurableHistoryInbox> inbox,
            com.company.project.info.buffer.plc.PlcMessageBuffer messages,
            com.company.project.repository.device.PageSystemRegistry systems, String exportDirectory) {
        this(store, inbox, messages, systems, exportDirectory, null, new OrdinaryWriteBuffer());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CleaningStatisticsServiceImpl(
            org.springframework.beans.factory.ObjectProvider<com.company.project.repository.cleaning.RuntimeHistoryDao> store,
            org.springframework.beans.factory.ObjectProvider<com.company.project.info.buffer.cleaning.DurableHistoryInbox> inbox,
            com.company.project.info.buffer.plc.PlcMessageBuffer messages,
            com.company.project.repository.device.PageSystemRegistry systems,
            @org.springframework.beans.factory.annotation.Value("${cleaning.exports.directory:var/exports}") String exportDirectory,
            org.springframework.beans.factory.ObjectProvider<com.company.project.repository.cleaning.ForceDataQueries> forceData,
            OrdinaryWriteBuffer ordinary) {
        if (store.getIfAvailable() != null && inbox.getIfAvailable() != null) {
            runtime = new RuntimeHistory(store.getObject(), inbox.getObject(), messages, systems, exportDirectory,
                    forceData == null ? null : forceData.getIfAvailable(), ordinary);
        }
    }
    /** 正式历史组件就绪后执行库准备与历史恢复。 */
    @jakarta.annotation.PostConstruct public void initialize() { if(runtime!=null)runtime.initialize(); }
    @Override public void acceptSample(TelemetrySample sample){samples.accept(sample);}
    @Override public void refreshRuntimeConfiguration(String deviceId){if(runtime!=null)runtime.refreshConfiguration(deviceId);}
    @Override public RuntimeProcessingConfiguration.Status processingSettingsApplication(String deviceId) {
        return runtime == null ? CleaningStatisticsService.super.processingSettingsApplication(deviceId)
                : runtime.processingSettingsApplication(deviceId);
    }
    @Override public void retryRuntimeConfigurations() { if (runtime != null) runtime.retryConfigurations(); }
    @Override public CleaningStatisticsBo statistics(String deviceId){return samples.snapshot(deviceId);}
    /** 写入运行、告警和独立拉力。 */
    @Override public void flushPersistence(){if(runtime!=null)runtime.persistenceCycle(true);}
    @Override public void runPersistenceCycle(){if(runtime!=null)runtime.persistenceCycle();}
    @Override public void runAuditCycle(){if(runtime!=null)runtime.auditCycle();}
    @Override public boolean runtimeEnabled(){return runtime!=null;}
    @Override public boolean runtimeRecovering(){return runtime!=null&&runtime.recovering();}
    @Override public boolean hasPendingAlarmWrites(String source) {
        return runtime!=null&&runtime.hasPendingAlarmWrites(source);
    }
    @Override public void acceptRuntimeWrite(com.company.project.domain.bo.telemetry.RunHistoryBo.Write write){if(runtime!=null)runtime.accept(write);}
    @Override public void acceptSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation) {
        acceptSystemWork(observation,false);
    }
    @Override public void acceptSystemWork(com.company.project.domain.bo.plc.SystemWorkObservation observation, boolean latchedLegacy) {
        if (runtime != null) runtime.acceptWork(observation,latchedLegacy);
    }
    @Override public long workTimingCutoverMs(String source) {
        return runtime == null ? Long.MAX_VALUE : runtime.workTimingCutoverMs(source);
    }
    @Override public void settleManualWork(com.company.project.domain.bo.plc.WorkTiming.Manual work) {
        if (runtime != null) runtime.enqueueManualWork(work);
        else CleaningStatisticsService.super.settleManualWork(work);
    }
    @Override public java.util.Optional<TelemetrySample> restoredState(String deviceId){return runtime==null?java.util.Optional.empty():runtime.restored(deviceId);}
    @Override public java.util.Map<String,com.company.project.domain.bo.LastMeasuredHeight> restoredHeights(String deviceId) {
        return runtime==null ? java.util.Map.of() : runtime.restoredHeights(deviceId);
    }
    @Override public void recoverHeightCycle(){ if(runtime!=null)runtime.recoverHeightCycle(); }
    @Override public java.util.Map<String,Object> runtimeConfiguration(String deviceId){return runtime==null?java.util.Map.of():runtime.configuration(deviceId);}
    /** 回放期间暂缓周期构建，避免统计读取尚未补齐的历史。 */
    @Override public void runPeriodCycle(ReportWindow window){if(runtime!=null&&!runtime.recovering())runtime.periodCycle(window);}
    @Override public void runExportCycle(){if(runtime!=null&&!runtime.recovering())runtime.exportCycle();}
    @Override public com.company.project.domain.bo.ExportAccess exports(com.company.project.domain.param.cleaning.CleaningOperationContext context) {
        if(runtime==null)return CleaningStatisticsService.super.exports(context);
        requireRecoveryComplete();
        return runtime.exports(context);
    }
    @Override @jakarta.annotation.PreDestroy public void close(){if(runtime!=null)runtime.close();}
    @Override public java.util.List<com.company.project.domain.bo.telemetry.RunHistoryBo.Event> activeEvents(String deviceId) {
        return runtime==null?java.util.List.of():runtime.activeEvents(deviceId);
    }
    @Override public com.company.project.domain.bo.telemetry.HistoryReader history(String deviceId) {
        if(runtime==null)return CleaningStatisticsService.super.history(deviceId);
        requireRecoveryComplete();
        return runtime.reader(deviceId);
    }
    /** 历史查询和导出等待读取范围内的历史回放完成。 */
    private void requireRecoveryComplete() {
        if(runtimeRecovering())throw new com.company.project.domain.exception.PageApiException(503,"HISTORY_RECOVERING","历史数据正在恢复，请稍后重试");
    }
    @Override public com.company.project.domain.bo.StoredSettingsBo storedSettings(String deviceId){return runtime==null?null:runtime.settings(deviceId);}
    @Override public com.company.project.domain.bo.StoredThresholdsBo thresholds(String deviceId,String winchId){return runtime==null?null:runtime.thresholds(deviceId,winchId);}
    @Override public com.company.project.domain.bo.StoredThresholdsBo saveThresholds(com.company.project.domain.bo.CleaningCommand command,String winchId,long version,
            java.util.List<com.company.project.domain.bo.StoredThresholdsBo.Value> values) {
        if(runtime==null)return CleaningStatisticsService.super.saveThresholds(command,winchId,version,values);
        return runtime.saveThresholds(command,winchId,version,values);
    }
    @Override public com.company.project.domain.bo.StoredSettingsBo saveSettings(com.company.project.domain.bo.CleaningCommand command,long version,com.company.project.domain.bo.CleaningSettingsBo value) {
        if(runtime==null)return CleaningStatisticsService.super.saveSettings(command,version,value);
        return runtime.saveSettings(command,version,value);
    }
}
