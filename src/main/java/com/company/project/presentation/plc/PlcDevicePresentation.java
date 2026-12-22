package com.company.project.presentation.plc;
import com.company.project.dto.plc.PlcReadSnapshotDto;
import com.company.project.domain.bo.plc.PlcOperationResultBo;
import com.company.project.service.CleaningLobbyService;
import org.springframework.stereotype.Component;
/** 上层设备表示入口：DTO转换后进入大厅，不写系统状态、命令状态或DAO。 */
@Component
public class PlcDevicePresentation {
    private final CleaningLobbyService lobby;
    private final PlcSnapshotConverter converter=new PlcSnapshotConverter();
    public PlcDevicePresentation(CleaningLobbyService lobby){this.lobby=lobby;}
    /** 将点位采集 DTO 转为业务快照后交给清洗大厅。 */
    public void onSnapshot(PlcReadSnapshotDto snapshot){lobby.acceptDeviceSnapshot(converter.convert(snapshot));}
    /** 把本轮最新读数立即交给实时视图。 */
    public void onRealtimeSnapshot(PlcReadSnapshotDto snapshot){lobby.acceptRealtimeSnapshot(converter.convert(snapshot));}
    /** 保留写结果的请求关联，交给业务层推进命令状态。 */
    public void onWriteResult(PlcOperationResultBo result){lobby.acceptDeviceWriteResult(result);}
}
