package com.company.project.controller;
import com.company.project.dto.cleaning.*;
import com.company.project.domain.Result;
import com.company.project.presentation.web.CleaningWebPresentation;
import com.company.project.security.ParameterPageAccess;
import com.company.project.vo.cleaning.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 用户侧网络接入：只接收 HTTP 对象并交表示层，不直接读缓冲、DAO 或发送设备报文。 */
@RestController
@RequestMapping("/api/cleaning/devices/{deviceId}")
public class CleaningController {
    private final CleaningWebPresentation presentation;
    private final com.company.project.presentation.web.RealtimePushPresentation push;
    private final ParameterPageAccess parameterAccess;
    public CleaningController(CleaningWebPresentation presentation, com.company.project.presentation.web.RealtimePushPresentation push,
                              ParameterPageAccess parameterAccess) { this.presentation = presentation; this.push=push; this.parameterAccess=parameterAccess; }
    /**
     * 兼容入口：按内部设备编号申请PLC远程急停，返回旧版操作状态。
     * <p>请求：POST /api/cleaning/devices/{deviceId}/emergency-stop。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param request 幂等请求号及急停申请信息
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 兼容格式的远程急停处理状态及操作回执
     */
    @PostMapping("/emergency-stop")
    public ResponseEntity<Result<CleaningCommandVo>> emergencyStop(@PathVariable String deviceId,
            @RequestBody EmergencyStopDto request, Authentication auth) {
        return presentation.emergencyStop(deviceId, request, auth);
    }
    /**
     * 兼容入口：通过已配置的PLC写点尝试写入运行参数，返回协议写入状态。
     * <p>请求：PUT /api/cleaning/devices/{deviceId}/settings。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param request 参数版本、启动时刻、运行间隔和设定速度等写入信息
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 兼容格式的参数写入处理状态
     */
    @PutMapping("/settings")
    public ResponseEntity<Result<CleaningCommandVo>> updateSettings(@PathVariable String deviceId,
            @RequestBody SettingsUpdateDto request, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        parameterAccess.require(deviceId, auth, token);
        return presentation.updateSettings(deviceId, request, auth);
    }
    /**
     * 兼容入口：按内部设备编号读取最近实时快照，拉力单位为kg。
     * <p>请求：GET /api/cleaning/devices/{deviceId}/realtime。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 指定内部设备的最新实时快照，拉力单位为kg
     */
    @GetMapping("/realtime") public Result<CleaningRealtimeVo> realtime(@PathVariable String deviceId, Authentication auth) {
        return presentation.realtime(deviceId, auth);
    }
    /**
     * 兼容入口：读取当前进程保留的参数同步状态和已写入参数视图。
     * <p>请求：GET /api/cleaning/devices/{deviceId}/settings。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 参数同步状态及当前保留的参数视图
     */
    @GetMapping("/settings") public Result<CleaningSettingsVo> settings(@PathVariable String deviceId, Authentication auth,
            @RequestHeader(value = ParameterPageAccess.HEADER, required = false) String token) {
        parameterAccess.require(deviceId, auth, token);
        return presentation.settings(deviceId, auth);
    }
    /**
     * 兼容入口：按内部设备编号和请求号查询原操作的处理结果。
     * <p>请求：GET /api/cleaning/devices/{deviceId}/commands/{requestId}。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param requestId 需要查询的原操作请求号
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 该设备原操作的处理结果和状态
     */
    @GetMapping("/commands/{requestId}") public Result<CleaningCommandVo> operation(@PathVariable String deviceId,
            @PathVariable String requestId, Authentication auth) {
        return presentation.operation(deviceId, requestId, auth);
    }
    /**
     * 兼容入口：查询当前后端进程接收的实时样本数量、极值和平均值。
     * <p>请求：GET /api/cleaning/devices/{deviceId}/statistics。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 当前后端进程内的实时样本统计，区别于数据库周期历史统计
     */
    @GetMapping("/statistics") public Result<CleaningStatisticsVo> statistics(@PathVariable String deviceId,Authentication auth) {
        return presentation.statistics(deviceId,auth);
    }
    /**
     * 兼容入口：持续推送内部设备的最新实时快照，供旧版页面刷新数据。
     * <p>请求：GET /api/cleaning/devices/{deviceId}/realtime/stream。</p>
     *
     * @param deviceId 通信设备的内部编号，与PLC接入配置中的设备编号一致
     * @param auth 当前登录身份，由认证流程提供，用于校验访问权限
     * @return 持续推送该内部设备实时快照的服务端事件流连接
     */
    @GetMapping(value="/realtime/stream",produces=org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(@PathVariable String deviceId,Authentication auth) {
        return push.subscribe(deviceId,auth);
    }
}
