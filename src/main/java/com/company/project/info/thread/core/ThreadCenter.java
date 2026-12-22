package com.company.project.info.thread.core;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.stereotype.Component;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;

/** 原线程中心增加专用通道；业务服务仍不自行 new Thread，停止等待不持中心锁。 */
@Component
public class ThreadCenter implements BackgroundWorkerRegistrar {
    private static final Logger log = LoggerFactory.getLogger(ThreadCenter.class);
    private final ScheduledExecutorService shared = Executors.newScheduledThreadPool(2, task -> thread(task, "cleaning-shared"));
    private final Map<String, ScheduledFuture<?>> workers = new HashMap<>();
    private final Map<String, ScheduledExecutorService> dedicated = new HashMap<>();
    private final Map<String, WorkerState> stoppedWorkers = new HashMap<>();
    private boolean stopping;
    private static Thread thread(Runnable task, String name) {
        Thread thread = new Thread(task, name); thread.setDaemon(true); return thread;
    }
    @Override public synchronized boolean registerPeriodic(String name, Runnable cycle, Duration interval) {
        return register(name, cycle, interval, shared);
    }
    /** 给会阻塞的任务分配单独线程，登记失败时释放线程资源。 */
    @Override public synchronized boolean registerDedicatedPeriodic(String name, Runnable cycle, Duration interval) {
        if (stopping || workers.containsKey(name)) return false;
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(task -> thread(task, name));
        try {
            if (!register(name, cycle, interval, executor)) { executor.shutdown(); return false; }
            dedicated.put(name, executor); return true;
        } catch (RuntimeException failure) { executor.shutdownNow(); throw failure; }
    }
    @Override public synchronized boolean registerDedicatedDaily(String name,Runnable cycle,LocalTime time,ZoneId zone) {
        // 每次按当地日历求下一次，任务耗时不会将运行时间逐日推迟。
        LongSupplier delay = () -> {
            ZonedDateTime now=ZonedDateTime.now(zone);
            ZonedDateTime next=now.toLocalDate().atTime(time).atZone(zone);
            if(!next.isAfter(now))next=now.toLocalDate().plusDays(1).atTime(time).atZone(zone);
            return Math.max(1,Duration.between(now,next).toMillis()+1);
        };
        return registerRescheduled(name, cycle, delay.getAsLong(), delay);
    }
    @Override public synchronized boolean registerDedicatedAdaptive(String name, Runnable cycle, LongSupplier nextDelayMs) {
        return registerRescheduled(name, cycle, 0, nextDelayMs);
    }
    private boolean registerRescheduled(String name, Runnable cycle, long firstDelay, LongSupplier nextDelayMs) {
        if(stopping||workers.containsKey(name))return false;
        var executor=Executors.newSingleThreadScheduledExecutor(task->thread(task,name));
        Runnable monitoredCycle=monitor(name,cycle);
        class Schedule implements Runnable {
            // 在中心锁外计算间隔。计算异常时记录并稍后重试，避免丢失后续任务。
            long delay;
            final Runnable updateDelay = monitor(name, () -> delay = Math.max(1, nextDelayMs.getAsLong()));
            @Override public void run() {
                // Error 终止本次调度，并保留已失败的 Future 供只读诊断。
                monitoredCycle.run();
                delay = 1000;
                updateDelay.run();
                schedule(delay);
            }
            void schedule(long waitMs) {
                synchronized(ThreadCenter.this) {
                    if(executor.isShutdown()||dedicated.get(name)!=executor)return;
                    workers.put(name,executor.schedule(this,waitMs,TimeUnit.MILLISECONDS));
                    stoppedWorkers.remove(name);
                }
            }
        }
        dedicated.put(name,executor);
        try { new Schedule().schedule(firstDelay);return true; }
        catch(RuntimeException failure) { dedicated.remove(name);executor.shutdownNow();throw failure; }
    }
    /** 同名任务只登记一次，按上次结束到下次启动之间的固定间隔调度。 */
    private boolean register(String name, Runnable cycle, Duration interval, ScheduledExecutorService executor) {
        if (stopping || workers.containsKey(name)) return false;
        if (interval.toMillis() <= 0) throw new IllegalArgumentException("任务周期必须大于零");
        var future = executor.scheduleWithFixedDelay(monitor(name,cycle), 0, interval.toMillis(), TimeUnit.MILLISECONDS);
        workers.put(name, future);
        stoppedWorkers.remove(name);
        return true;
    }
    /** 保留周期任务的后续执行，连续相同失败限频记录，恢复时记录一次。 */
    private Runnable monitor(String name, Runnable cycle) {
        return new Runnable() {
            private long consecutiveFailures;
            private long lastReport;
            private String lastReason;

            @Override public void run() {
                try {
                    cycle.run();
                    if (consecutiveFailures > 0) {
                        log.info("后台任务已恢复，任务 {}，此前连续失败 {} 次", name, consecutiveFailures);
                        consecutiveFailures=0;
                    }
                } catch (Exception failure) {
                    consecutiveFailures++;
                    String reason=failureReason(NestedExceptionUtils.getMostSpecificCause(failure));
                    long now=System.nanoTime();
                    if(consecutiveFailures==1||!reason.equals(lastReason)||now-lastReport>=TimeUnit.MINUTES.toNanos(1)) {
                        log.error("后台任务执行失败，任务 {}，原因 {}，连续失败 {} 次", name, reason, consecutiveFailures, failure);
                        lastReport=now;
                        lastReason=reason;
                    }
                } catch (Error fatal) {
                    // 调度器会把 Error 存入 Future。先保留完整原因，再让调度终止。
                    String reason = failureReason(NestedExceptionUtils.getMostSpecificCause(fatal));
                    log.error("后台任务已异常终止，任务 {}，根因 {}", name, reason, fatal);
                    throw fatal;
                }
            }
        };
    }
    private static String failureReason(Throwable cause) {
        if(cause instanceof SQLException sql) {
            return switch(sql.getErrorCode()) {
                case 1205 -> "数据库锁等待超时";
                case 1213 -> "数据库事务死锁";
                default -> "数据库异常，错误码 " + sql.getErrorCode();
            };
        }
        return "异常类型 " + cause.getClass().getSimpleName();
    }
    /** 从中心摘除任务后再等待专用线程退出，避免退出过程争用中心锁。 */
    @Override public void unregister(String name) {
        ScheduledFuture<?> future;
        ScheduledExecutorService executor;
        synchronized (this) {
            future = workers.remove(name);
            executor = dedicated.remove(name);
            if (future != null) stoppedWorkers.put(name, stoppedState(future));
        }
        if (future != null) future.cancel(executor != null);
        if (executor != null) {
            executor.shutdownNow();
            if (!Thread.currentThread().getName().equals(name)) try {
                if (!executor.awaitTermination(1, TimeUnit.SECONDS)) log.warn("后台任务尚未退出，任务 {}", name);
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        }
    }
    public enum WorkerState { UNREGISTERED, SCHEDULED, CANCELLED, TERMINATED }
    /** 只读观察；SCHEDULED 包括等待或本次正在执行，不保证队首持续前进。 */
    public synchronized WorkerState workerState(String name) {
        var future = workers.get(name);
        if (future == null) return stoppedWorkers.getOrDefault(name, WorkerState.UNREGISTERED);
        if (future.isCancelled()) return WorkerState.CANCELLED;
        return future.isDone() ? WorkerState.TERMINATED : WorkerState.SCHEDULED;
    }
    private static WorkerState stoppedState(ScheduledFuture<?> future) {
        return future.isDone() && !future.isCancelled() ? WorkerState.TERMINATED : WorkerState.CANCELLED;
    }
    public synchronized boolean isRegistered(String name) { return workers.containsKey(name); }
    @PreDestroy public void shutdown() {
        List<ScheduledExecutorService> owned;
        synchronized (this) {
            stopping = true;
            owned = new ArrayList<>(dedicated.values()); owned.add(shared);
            workers.forEach((name, future) -> {
                stoppedWorkers.put(name, stoppedState(future));
                future.cancel(true);
            });
            workers.clear(); dedicated.clear();
        }
        owned.forEach(ScheduledExecutorService::shutdownNow);
        // await 放在锁外，避免工作者退出时需要登记中心形成交叉等待。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (var executor : owned) try {
            long remaining = deadline - System.nanoTime();
            if (remaining > 0) executor.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
    }
}
