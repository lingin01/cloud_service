package com.company.project.service;

import com.company.project.domain.bo.CleaningCommand;
import com.company.project.domain.bo.CleaningCommandStatusBo;
import java.util.Optional;
import com.company.project.domain.bo.plc.PlcOperationResultBo;

/** 命令服务聚合登记、查询和超时能力；设备通道未就绪时不得假报已发送。 */
public interface CleaningCommandService {
    /**
     * 登记已完成业务校验的命令并提交设备执行流程。
     *
     * @param command 已生成操作编号和幂等请求号的业务命令
     * @return 当前命令状态，可据此判断是否入队或被拦截
     */
    CleaningCommandStatusBo submit(CleaningCommand command);

    /** 登记本次明确拒绝的操作。同请求号重试返回原结果。 */
    CleaningCommandStatusBo reject(CleaningCommand command,String code,String message);

    /** 在持久化参数前检查现场写点、单位和寄存器取值范围。 */
    default void validateSettings(CleaningCommand command, long version) { }
    /**
     * 按设备和原请求号查找命令处理结果。
     *
     * @param deviceId 通信设备内部编号
     * @param requestId 原请求的幂等编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> find(String deviceId, String requestId);
    default Optional<CleaningCommandStatusBo> findVisible(String deviceId, String requestId) { return find(deviceId, requestId); }
    /**
     * 按目标设备和平台操作编号查询命令状态。
     *
     * @param deviceId 通信设备内部编号
     * @param commandCode 平台操作编号
     * @return 匹配的数据；不存在时返回空Optional
     */
    Optional<CleaningCommandStatusBo> findByCommandCode(String deviceId, String commandCode);
    /**
     * 检查未完成命令的超时状态，并推进必要的审计处理。
     */
    void runTimeoutCycle();
    /**
     * 处理PLC协议写入结果，更新远程命令状态及审计处理。
     *
     * @param result PLC写入结果或运行结果筛选条件
     * @return 根据协议应答更新后的命令状态
     */
    CleaningCommandStatusBo acceptDeviceResult(PlcOperationResultBo result);
    /**
     * 从PLC读取快照核对待确认参数的现场反馈。
     * <p>默认返回false，实际启用状态或反馈由实现类提供。</p>
     *
     * @param snapshot PLC读取快照，含设备编号、采样时间和点位值
     * @return 确认操作或同步现场参数而需要刷新配置时返回 true
     */
    default boolean observe(com.company.project.domain.bo.plc.PlcDeviceSnapshotBo snapshot) { return false; }
}
