package com.company.project.presentation.plc;

import com.company.project.domain.bo.plc.PlcReadGroup;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.repository.device.DisplayReadings;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** 复用采集器已有的分组快照。取出引用后再转换，不占用采集锁做查询或等待历史分发。 */
@Component
final class BufferedDisplayReadings implements DisplayReadings {
    private final PlcMessageBuffer messages;
    private final PlcSnapshotConverter converter=new PlcSnapshotConverter();

    BufferedDisplayReadings(PlcMessageBuffer messages) { this.messages=messages; }

    @Override public Optional<View> latest(String deviceId, PlcReadGroup group) {
        return messages.diagnostic(deviceId).map(snapshot->{
            var batch=snapshot.groups().get(group);
            return new View(snapshot.latest().online(),batch==null?null:converter.convert(batch));
        });
    }
}
