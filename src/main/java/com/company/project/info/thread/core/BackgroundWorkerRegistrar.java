package com.company.project.info.thread.core;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.function.LongSupplier;

/** 业务只登记周期；阻塞技术任务必须由统一中心提供专用线程，不占共享任务池。 */
public interface BackgroundWorkerRegistrar {
    /**
     * 向统一任务中心登记使用共享执行资源的周期任务。
     *
     * @param workerName 后台任务的唯一名称
     * @param businessCycle 每个周期执行的业务动作
     * @param interval 任务执行间隔
     * @return 登记成功返回true，否则返回false
     */
    boolean registerPeriodic(String workerName, Runnable businessCycle, Duration interval);
    /**
     * 向统一任务中心登记使用专用线程的周期任务。
     *
     * @param workerName 后台任务的唯一名称
     * @param businessCycle 每个周期执行的业务动作
     * @param interval 任务执行间隔
     * @return 登记成功返回true，否则返回false
     */
    boolean registerDedicatedPeriodic(String workerName, Runnable businessCycle, Duration interval);
    /** 首轮立即执行，每轮结束后再计算下一次等待时间（毫秒），不并发、不补跑。 */
    boolean registerDedicatedAdaptive(String workerName, Runnable businessCycle, LongSupplier nextDelayMs);
    /** 按业务时区每天在指定时刻执行。 */
    boolean registerDedicatedDaily(String workerName,Runnable businessCycle,LocalTime time,ZoneId zone);
    /**
     * 撤销指定名称的后台周期任务并释放相应执行资源。
     *
     * @param workerName 后台任务的唯一名称
     */
    void unregister(String workerName);
}
