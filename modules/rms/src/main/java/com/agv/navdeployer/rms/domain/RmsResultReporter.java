package com.agv.navdeployer.rms.domain;

import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.domain.RmsTaskStatus;

import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.inspection.RmsInspectionResultFactory;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.report.TaskResultEnvelope;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Deque;

@Component
public class RmsResultReporter {

    private static final Logger log = LoggerFactory.getLogger(RmsResultReporter.class);
    private static final int PENDING_MAX = 100;
    private final RmsProperties properties;

    public interface Sink {
        void publish(TaskResultEnvelope envelope, String taskId) throws Exception;
    }

    private record Pending(TaskResultEnvelope envelope, String taskId) {
    }

    private volatile Sink sink;
    private final Deque<Pending> pending = new ArrayDeque<>();
    private final java.util.List<java.util.function.Consumer<RmsTask>> observers =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    public RmsResultReporter(RmsProperties properties) {
        this.properties = properties;
    }

    public synchronized void attach(Sink sink) {
        this.sink = sink;
        replayPending();
    }

    public synchronized void detach() {
        this.sink = null;
    }

    public void addObserver(java.util.function.Consumer<RmsTask> observer) {
        observers.add(observer);
    }

    public void notifyStateChanged(RmsTask task) {
        notifyObservers(task);
    }

    public synchronized void report(RmsTask task) {
        TaskResultEnvelope envelope = TaskResultEnvelope.of(new TaskResultEnvelope.TaskResultData(
                task.taskId(),
                task.actionId(),
                task.taskType(),
                task.status().actionStatusCode(),
                resultMessage(task),
                task.isInspectionAction() && task.status() == RmsTaskStatus.COMPLETED
                        ? inspectionResult(task) : null
        ));
        notifyObservers(task);
        Sink current = sink;
        if (current == null) {
            // 物模型协议下任务结果只走 task.result 事件，老协议 sink 永远不会挂上
            if (properties.isThingModelProtocol()) {
                return;
            }
            enqueue(envelope, task.taskId());
            log.warn("rms result sink not ready, result_report 已入待发队列 task_id={} status={} pending={}",
                    task.taskId(), task.status(), pending.size());
            return;
        }
        try {
            replayPending();
            if (!pending.isEmpty()) {
                enqueue(envelope, task.taskId());
                return;
            }
            current.publish(envelope, task.taskId());
        } catch (Exception exception) {
            enqueue(envelope, task.taskId());
            log.warn("failed to publish result_report, 已入待发队列 task_id={} pending={} msg={}",
                    task.taskId(), pending.size(), exception.getMessage());
        }
    }

    private void notifyObservers(RmsTask task) {
        for (java.util.function.Consumer<RmsTask> observer : observers) {
            try {
                observer.accept(task);
            } catch (Exception exception) {
                log.warn("rms result observer failed task_id={} msg={}", task.taskId(), exception.getMessage());
            }
        }
    }

    private void replayPending() {
        int replayed = 0;
        while (!pending.isEmpty() && sink != null) {
            Pending head = pending.peek();
            try {
                sink.publish(head.envelope(), head.taskId());
                pending.poll();
                replayed++;
            } catch (Exception exception) {
                log.warn("replay result_report deferred, task_id={} remaining={} msg={}",
                        head.taskId(), pending.size(), exception.getMessage());
                return;
            }
        }
        if (replayed > 0) {
            log.info("replayed {} pending result_report(s), remaining={}", replayed, pending.size());
        }
    }

    private void enqueue(TaskResultEnvelope envelope, String taskId) {
        if (pending.size() >= PENDING_MAX) {
            Pending dropped = pending.pollFirst();
            log.error("pending result_report overflow, drop oldest task_id={}", dropped.taskId());
        }
        pending.addLast(new Pending(envelope, taskId));
    }

    private java.util.Map<String, Object> inspectionResult(RmsTask task) {
        return RmsInspectionResultFactory.create(
                task.taskId(), properties.getBehavior().getInspectionResult(), task.parameters());
    }

    private static String resultMessage(RmsTask task) {
        if (task.message() != null && !task.message().isBlank()) {
            return task.message();
        }
        if (task.status() == RmsTaskStatus.COMPLETED) {
            return "task successed";
        }
        if (task.status() == RmsTaskStatus.CANCELED) {
            return "task cancelled";
        }
        return task.status().failed() ? task.status().wireName() : "task finished";
    }
}
