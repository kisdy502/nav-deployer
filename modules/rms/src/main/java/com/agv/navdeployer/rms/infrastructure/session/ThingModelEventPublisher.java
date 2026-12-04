package com.agv.navdeployer.rms.infrastructure.session;

import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class ThingModelEventPublisher {

    private static final Logger log = LoggerFactory.getLogger(ThingModelEventPublisher.class);
    private static final int PENDING_MAX = 100;
    private static final int MAX_ROUNDS = 2;
    private static final long REINIT_COOLDOWN_MS = 60_000L;
    private static final long REDRAIN_MS = 30_000L;

    private record Pending(String eventId, Map<String, Object> data, int rounds) {
    }

    private enum Outcome {ACKED, RETRY_LATER, DROPPED}

    private final ThingModelReportGateway reportGateway;
    private final RmsProperties props;
    // 仅工作线程读写队列，publish 只在锁内入队
    private final Deque<Pending> pending = new ArrayDeque<>();
    private final Object lock = new Object();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rms-thing-model-event");
        thread.setDaemon(true);
        return thread;
    });
    private volatile boolean ready;
    private volatile boolean awaitingReinit;
    private volatile Runnable sessionLost = () -> {
    };
    private volatile long lastSessionLostAt;
    private final java.util.concurrent.atomic.AtomicBoolean redrainScheduled =
            new java.util.concurrent.atomic.AtomicBoolean();

    public ThingModelEventPublisher(ThingModelReportGateway reportGateway, RmsProperties props) {
        this.reportGateway = reportGateway;
        this.props = props;
    }

    public void ready(boolean value) {
        ready = value;
        if (value) {
            awaitingReinit = false;
            flush();
        }
    }

    public void onSessionLost(Runnable runnable) {
        this.sessionLost = runnable;
    }

    public void publish(String eventId, Map<String, Object> data) {
        synchronized (lock) {
            if (pending.size() >= PENDING_MAX) {
                Pending dropped = pending.pollFirst();
                log.error("pending thing model events overflow, drop oldest event_id={}", dropped.eventId());
            }
            pending.addLast(new Pending(eventId, data, 0));
        }
        flush();
    }

    public void flush() {
        try {
            worker.execute(this::drain);
        } catch (RejectedExecutionException ignored) {
        }
    }

    public int pendingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    public void shutdown() {
        worker.shutdownNow();
    }

    private void drain() {
        while (true) {
            Pending head;
            synchronized (lock) {
                head = pending.peekFirst();
            }
            if (head == null) {
                return;
            }
            Outcome outcome = send(head);
            if (outcome == Outcome.RETRY_LATER) {
                scheduleRedrain();
                return;
            }
            synchronized (lock) {
                pending.pollFirst();
            }
        }
    }

    // 暂存的事件在会话未就绪或等待重新 init 期间不能无限重试，也不能卡死队列：定时回头再发
    private void scheduleRedrain() {
        synchronized (lock) {
            if (pending.isEmpty()) {
                return;
            }
        }
        if (!redrainScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            worker.schedule(() -> {
                redrainScheduled.set(false);
                drain();
            }, REDRAIN_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException exception) {
            redrainScheduled.set(false);
        }
    }

    private Outcome send(Pending event) {
        if (awaitingReinit) {
            return Outcome.RETRY_LATER;
        }
        int attempts = Math.max(1, props.getThingModel().getAckRetries());
        for (int attempt = 1; attempt <= attempts; attempt++) {
            if (!ready) {
                return Outcome.RETRY_LATER;
            }
            try {
                if (reportGateway.reportEvent(event.eventId(), event.data(), true)) {
                    return Outcome.ACKED;
                }
                log.warn("thing model event not acknowledged: event_id={} attempt={}/{}", event.eventId(), attempt, attempts);
            } catch (Exception exception) {
                if (!ready) {
                    return Outcome.RETRY_LATER;
                }
                log.warn("thing model event publish failed: event_id={} attempt={}/{}: {}",
                        event.eventId(), attempt, attempts, exception.getMessage());
            }
        }
        if (event.rounds() + 1 >= MAX_ROUNDS) {
            log.error("thing model event dropped without ack: event_id={}", event.eventId());
            return Outcome.DROPPED;
        }
        // 会话可能已在云端失效（上行被丢弃不回 ACK），重新 init 后再补发
        Pending retried = new Pending(event.eventId(), event.data(), event.rounds() + 1);
        synchronized (lock) {
            pending.pollFirst();
            pending.addFirst(retried);
        }
        // 已触发重新 init 的事件等 init 完成再发；冷却期内没触发成功的走定时重发
        if (requestReinit()) {
            awaitingReinit = true;
        }
        return Outcome.RETRY_LATER;
    }

    private boolean requestReinit() {
        long now = System.currentTimeMillis();
        if (now - lastSessionLostAt < REINIT_COOLDOWN_MS) {
            return false;
        }
        lastSessionLostAt = now;
        log.warn("thing model event ack lost repeatedly, re-init requested");
        sessionLost.run();
        return true;
    }
}
