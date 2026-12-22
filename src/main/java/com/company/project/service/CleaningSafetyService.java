package com.company.project.service;

import com.company.project.domain.param.cleaning.CleaningOperationContext;

/** 服务端控制权限与请求校验；不替代 PLC 的本地安全联锁。 */
public interface CleaningSafetyService {
    /**
     * 校验当前身份是否有权读取目标设备数据。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     */
    void verifyRead(CleaningOperationContext context);
    /**
     * 校验当前身份是否有权提交目标设备的远程急停。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     */
    void verifyEmergencyStop(CleaningOperationContext context);
    /**
     * 校验当前身份是否有权修改目标设备参数。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     */
    void verifySettingsChange(CleaningOperationContext context);
    /**
     * 校验页面接口要求的权限，校验失败时抛出权限异常。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param permission 要求具备的权限标识
     */
    void verifyPagePermission(CleaningOperationContext context, String permission);
    /**
     * 校验当前身份是否有权访问给定系统。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param system 待校验的系统及设备映射
     */
    void verifyPageSystem(CleaningOperationContext context, com.company.project.domain.bo.page.PageSystemBo system);
    /**
     * 判断当前身份能否读取给定系统，用于系统列表筛选。
     *
     * @param context 含操作人、目标设备和权限的调用上下文
     * @param system 待校验的系统及设备映射
     * @return 允许读取返回true，否则返回false
     */
    boolean canReadPageSystem(CleaningOperationContext context, com.company.project.domain.bo.page.PageSystemBo system);
}
