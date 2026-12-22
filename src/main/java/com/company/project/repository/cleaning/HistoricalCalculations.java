package com.company.project.repository.cleaning;

import com.company.project.config.PlcAccessProperties.Device;
import com.company.project.domain.bo.plc.PlcDeviceSnapshotBo;
import com.company.project.domain.bo.plc.SystemWorkObservation.Interval;
import com.company.project.domain.bo.plc.WorkTiming;
import com.company.project.domain.bo.telemetry.RunHistoryBo.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** 离线修复在命令入口绑定既有计算规则。仓储只负责装载、校验及事务写入。 */
public record HistoricalCalculations(Compression compression, Summaries summaries, Confirmation confirmation) {
    public interface Compression {
        List<SavedFrame> replay(List<SavedFrame> frames, Map<Long,Map<Integer,String>> segments,
                                BigDecimal absolute, BigDecimal relative, BigDecimal minimum, BigDecimal maximum);
    }
    public interface Summaries {
        List<Height> heights(String system, Run run, Iterable<SavedFrame> frames, boolean actual);
    }
    public interface Confirmation {
        Run confirm(long system, long sourceId, String source, long mapping, Device target, List<PlcDeviceSnapshotBo> frames);
    }

    public record Work(AutomaticFactory automatic, Supplier<Manual> manual) {}
    public interface AutomaticFactory {
        Automatic create(Instant start, Instant end, Device calibration, Long mapping, Long policy, boolean referenceKnown);
    }
    public interface Automatic {
        record Capture(String process, PlcDeviceSnapshotBo snapshot) {}
        record Result(boolean complete, String reason, Instant firstEvidence, Instant lastEvidence,
                      WorkTiming.Automatic intervals) {}
        void accept(Capture capture);
        Result finish();
    }
    public interface Manual {
        void accept(Automatic.Capture capture);
        List<Interval> finish(String source);
    }
}
