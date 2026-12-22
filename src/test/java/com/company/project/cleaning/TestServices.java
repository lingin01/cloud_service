package com.company.project.cleaning;
import com.company.project.config.PlcAccessProperties;
import com.company.project.info.buffer.plc.PlcMessageBuffer;
import com.company.project.info.buffer.cleaning.DurableHistoryInbox;
import com.company.project.infrastructure.plc.PlcDeviceService;
import com.company.project.repository.cleaning.*;
import com.company.project.repository.device.DeviceManager;
import com.company.project.service.*;
import com.company.project.service.command.CleaningCommandServiceImpl;
import com.company.project.service.cleaning.CleaningServiceImpl;
import com.company.project.service.lobby.CleaningLobbyServiceImpl;
import com.company.project.service.safety.CleaningSafetyServiceImpl;
import com.company.project.service.statistics.CleaningStatisticsServiceImpl;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import java.util.Optional;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
final class TestServices {
    static DeviceManager devices(PlcAccessProperties props){return new DeviceManager(props,mock(CleaningDeviceDao.class));}
    static CleaningCommandServiceImpl commands(PlcAccessProperties props,PlcMessageBuffer buffer){return new CleaningCommandServiceImpl(devices(props),buffer);}
    /** 只验证编码和队列的用例在此提供已经核实的假通信状态。 */
    static CleaningCommandServiceImpl commandsWithReadyTransport(PlcAccessProperties props,PlcMessageBuffer buffer) {
        var beans=new DefaultListableBeanFactory();
        var plc=mock(PlcDeviceService.class);
        props.getDevices().forEach(definition->when(plc.emergencyStopBlockReason(definition.getId())).thenReturn(Optional.empty()));
        beans.registerSingleton("plc",plc);
        return new CleaningCommandServiceImpl(devices(props),buffer,beans.getBeanProvider(RuntimeHistoryDao.class),
                beans.getBeanProvider(DurableHistoryInbox.class),beans.getBeanProvider(PlcDeviceService.class));
    }
    static CleaningStatisticsServiceImpl statistics(){return new CleaningStatisticsServiceImpl();}
    static CleaningServiceImpl cleaning(CleaningCommandService commands){return new CleaningServiceImpl(devices(new PlcAccessProperties()),commands,statistics());}
    static CleaningLobbyServiceImpl lobby(CleaningService cleaning){return new CleaningLobbyServiceImpl(cleaning,new CleaningSafetyServiceImpl(),statistics());}
    static com.company.project.domain.message.Message<com.company.project.domain.bo.plc.PlcOperationBo> prepare(
            PlcAccessProperties props,com.company.project.domain.bo.CleaningCommand command){
        var buffer=new PlcMessageBuffer();var status=commandsWithReadyTransport(props,buffer).submit(command);
        if(status.state()!=com.company.project.domain.bo.CleaningCommandStatusBo.State.QUEUED)
            throw new AssertionError("operation was not queued: "+status.code());
        return buffer.pollOperation();
    }
}
