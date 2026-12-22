package com.company.project.info.thread.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.company.project.info.thread.core.ThreadCenter.WorkerState.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class ThreadCenterHealthTest {
    @Test void adaptiveWorkerRecomputesDelayAfterEachCycleAndStopsOnUnregister() throws Exception {
        var center = new ThreadCenter();
        var calls = new AtomicInteger();
        var delays = new AtomicInteger();
        var done = new CountDownLatch(1);
        String name = "test-adaptive-io";
        try {
            assertTrue(center.registerDedicatedAdaptive(name, calls::incrementAndGet, () -> {
                int count = delays.incrementAndGet();
                assertEquals(count, calls.get());
                if (count == 2) done.countDown();
                return count == 1 ? 1L : 60_000L;
            }));
            assertFalse(center.registerDedicatedPeriodic(name, calls::incrementAndGet, Duration.ofMillis(2)));
            assertTrue(done.await(3, TimeUnit.SECONDS));
            assertEquals(SCHEDULED, center.workerState(name));
            center.unregister(name);
            assertEquals(CANCELLED, center.workerState(name));
            assertEquals(2, calls.get());
        } finally {
            center.shutdown();
        }
    }

    @Test void fatalDispatchFailureKeepsOriginalStackAndDoesNotStartAnotherConsumer() {
        ThreadCenter center = new ThreadCenter();
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(ThreadCenter.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        var fatal = new NoClassDefFoundError("test/AxisRecovery");
        fatal.initCause(new ClassNotFoundException("test.AxisRecovery"));
        var count = new AtomicInteger();
        String name = "test-plc-device-dispatch";
        try {
            assertEquals(UNREGISTERED, center.workerState(name));
            assertTrue(center.registerDedicatedPeriodic(name, () -> {
                count.incrementAndGet();
                throw fatal;
            }, Duration.ofMillis(5)));
            await().atMost(Duration.ofSeconds(3)).until(() -> center.workerState(name) == TERMINATED);
            assertTrue(center.isRegistered(name));
            assertFalse(center.registerDedicatedPeriodic(name, count::incrementAndGet, Duration.ofMillis(5)));
            assertEquals(1, count.get());
            assertTrue(logs.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                    && e.getFormattedMessage().contains(name) && e.getFormattedMessage().contains("ClassNotFoundException")
                    && e.getThrowableProxy() instanceof ThrowableProxy p && p.getThrowable() == fatal));
            center.unregister(name);
            assertEquals(TERMINATED, center.workerState(name));
            assertFalse(center.isRegistered(name));
        } finally {
            center.shutdown();
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test void runningCycleCanBeInspectedAndRecoverableExceptionRetries() throws Exception {
        ThreadCenter center = new ThreadCenter();
        var attempts = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        String name = "test-retry";
        try {
            assertTrue(center.registerPeriodic(name, () -> {
                if (attempts.incrementAndGet() == 1) throw new IllegalStateException("transient");
                recovered.countDown();
                try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }, Duration.ofMillis(5)));
            assertTrue(recovered.await(3, TimeUnit.SECONDS));
            assertTimeoutPreemptively(Duration.ofSeconds(1),
                    () -> assertEquals(SCHEDULED, center.workerState(name)));
        } finally {
            release.countDown();
            center.shutdown();
        }
        assertEquals(CANCELLED, center.workerState(name));
    }

    @Test void dailyErrorDoesNotReplaceFailedFutureWithTomorrowsSchedule() {
        ThreadCenter center = new ThreadCenter();
        String name = "test-daily-error";
        ZoneId zone = ZoneId.of("UTC");
        try {
            assertTrue(center.registerDedicatedDaily(name, () -> { throw new AssertionError("fatal"); },
                    LocalTime.now(zone).plusSeconds(1), zone));
            await().atMost(Duration.ofSeconds(5)).until(() -> center.workerState(name) == TERMINATED);
        } finally {
            center.shutdown();
        }
    }
}
