package com.agv.navdeployer.rms.infrastructure.session;

import com.agv.navdeployer.rms.application.ThingModelRobotState;
import com.agv.navdeployer.rms.domain.RmsResultReporter;
import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.domain.RmsTaskStatus;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.gateway.ThingModelCommandGateway;
import com.agv.navdeployer.rms.infrastructure.gateway.ThingModelReportGateway;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRoutes;
import com.agv.navdeployer.rms.infrastructure.zenoh.ZenohChannel;
import com.agv.navdeployer.rms.inspection.RmsInspectionResultFactory;
import io.zenoh.sample.Sample;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

public class ThingModelRobotSession {

    private static final Logger log = LoggerFactory.getLogger(ThingModelRobotSession.class);
    // 与云端 ThingModelRouteIdentity 的路由段规则一致，不合法的 key 会被 Zenoh 直接拒绝
    private static final java.util.regex.Pattern ROUTE_SEGMENT = java.util.regex.Pattern.compile("[A-Za-z0-9_-]+");
    private static final java.util.regex.Pattern SN_SEGMENT = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]+");

    private final RmsProperties props;
    private final ThingModelReportGateway reportGateway;
    private final ThingModelCommandGateway commandGateway;
    private final ThingModelRobotState robotState;
    private final RmsResultReporter resultReporter;
    private final ThingModelEnvelopeCodec codec;
    private final ThingModelEventPublisher eventPublisher;
    private final Function<RmsProperties.Zenoh, ZenohChannel> channelFactory;

    private final AtomicBoolean building = new AtomicBoolean(false);
    private final ScheduledThreadPoolExecutor scheduler = createScheduler("rms-thing-model-scheduler");
    private final ExecutorService initExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rms-thing-model-init");
        thread.setDaemon(true);
        return thread;
    });

    private volatile ZenohChannel channel;
    private volatile boolean ready;
    private volatile String robotCode;
    private ScheduledFuture<?> heartbeatTask;
    private ScheduledFuture<?> propertyTask;
    private ScheduledFuture<?> positionTask;
    private ScheduledFuture<?> reinitTask;
    private long lastPositionReportAt;
    private double[] lastReportedPose;

    public ThingModelRobotSession(RmsProperties props,
                                  ThingModelReportGateway reportGateway,
                                  ThingModelCommandGateway commandGateway,
                                  ThingModelRobotState robotState,
                                  RmsResultReporter resultReporter,
                                  ThingModelEnvelopeCodec codec,
                                  ThingModelEventPublisher eventPublisher) {
        this(props, reportGateway, commandGateway, robotState, resultReporter, codec, eventPublisher, ZenohChannel::new);
    }

    ThingModelRobotSession(RmsProperties props,
                           ThingModelReportGateway reportGateway,
                           ThingModelCommandGateway commandGateway,
                           ThingModelRobotState robotState,
                           RmsResultReporter resultReporter,
                           ThingModelEnvelopeCodec codec,
                           ThingModelEventPublisher eventPublisher,
                           Function<RmsProperties.Zenoh, ZenohChannel> channelFactory) {
        this.props = props;
        this.reportGateway = reportGateway;
        this.commandGateway = commandGateway;
        this.robotState = robotState;
        this.resultReporter = resultReporter;
        this.codec = codec;
        this.eventPublisher = eventPublisher;
        this.channelFactory = channelFactory;
    }

    public boolean isReady() {
        return ready && channel != null && channel.isOpen();
    }

    public String robotCode() {
        return robotCode;
    }

    public void start() {
        resultReporter.addObserver(this::onTaskReported);
        eventPublisher.onSessionLost(this::requestRebuild);
        ensureSession();
    }

    @Scheduled(fixedDelay = 5000)
    public void ensureSession() {
        if (!props.isEnabled() || !props.isThingModelProtocol()) {
            return;
        }
        if (isReady()) {
            return;
        }
        if (!building.compareAndSet(false, true)) {
            return;
        }
        try {
            rebuild();
        } catch (Exception exception) {
            log.warn("thing model session build failed, retry in 5s: {}", exception.getMessage());
            closeChannel();
        } finally {
            building.set(false);
        }
    }

    private void rebuild() throws Exception {
        closeChannel();
        String robotType = props.getRobot().getRobotType();
        String robotSn = props.getRobot().getRobotSn();
        requireRouteIdentity(robotType, robotSn);
        ZenohChannel fresh = channelFactory.apply(props.getZenoh());
        boolean ownershipTransferred = false;
        try {
            fresh.open();
            fresh.subscribe(ThingModelRoutes.key(robotType, robotSn, ThingModelRoutes.EVENT_REPORT_REPLY),
                    this::acceptAck);
            fresh.subscribe(ThingModelRoutes.key(robotType, robotSn, ThingModelRoutes.CAPABILITY_REPORT_REPLY),
                    this::acceptAck);

            ThingModelReportGateway.InitResult init = reportGateway.init(fresh, props.getZenoh().getQueryTimeoutMs());
            reportGateway.attach(fresh, robotType, init.robotSn());
            commandGateway.attach(fresh, robotType, init.robotSn());

            channel = fresh;
            robotCode = init.robotCode();
            ready = true;
            ownershipTransferred = true;

            scheduleReports(init);
            eventPublisher.ready(true);
            initExecutor.execute(this::initialReports);
            log.info("thing model session ready: robot_code={} robot_type={} robot_type_no={} robot_sn={} model_version={} heartbeat={}ms",
                    init.robotCode(), robotType, init.robotTypeNo(), init.robotSn(), init.modelVersion(), init.heartbeatIntervalMs());
        } finally {
            if (!ownershipTransferred) {
                fresh.close();
            }
        }
    }

    private static void requireRouteIdentity(String robotType, String robotSn) {
        if (robotType == null || robotType.isBlank()) {
            throw new IllegalStateException("rms.robot.robot_type 未配置：物模型路由第一段就是它（质检机器人固定 qc-robot，"
                    + "与老协议 register 的 robot_type 同值），型号由云端解析，机器人不需要配置型号编号");
        }
        if (!ROUTE_SEGMENT.matcher(robotType).matches()) {
            throw new IllegalStateException("rms.robot.robot_type must match [A-Za-z0-9_-]+ but was \""
                    + robotType + "\"; check unresolved ${...} in yaml");
        }
        if (robotSn == null || robotSn.isBlank()) {
            throw new IllegalStateException("rms.robot.robot_sn 未配置：写在 yaml 的 rms.robot.robot_sn 或环境变量 RMS_ROBOT_SN（不能是空串）");
        }
        if (!SN_SEGMENT.matcher(robotSn).matches()) {
            throw new IllegalStateException("rms.robot.robot_sn must match [A-Za-z0-9_.-]+ but was \""
                    + robotSn + "\"; unresolved ${...} in yaml? (placeholder default uses a colon, not equals)");
        }
    }

    private void acceptAck(Sample sample) {
        if (sample == null || sample.getPayload() == null) {
            return;
        }
        String text = sample.getPayload().tryToString();
        reportGateway.awaiter().accept(text == null
                ? new String(sample.getPayload().toBytes(), StandardCharsets.UTF_8) : text, codec);
    }

    private void initialReports() {
        try {
            publishWithRetry(() -> reportGateway.reportCapabilities(capabilitySnapshot(), true), "capability/report");
            publishWithRetry(() -> reportGateway.reportProperties(robotState.currentProperties()), "property/report");
        } catch (Exception exception) {
            log.warn("thing model initial reports failed: {}", exception.getMessage());
        }
    }

    private Map<String, Object> capabilitySnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("capability_revision", props.getThingModel().getCapabilityRevision());
        snapshot.put("capabilities", java.util.List.of());
        return snapshot;
    }

    private synchronized void scheduleReports(ThingModelReportGateway.InitResult init) {
        cancelReports();
        long heartbeatMs = Math.max(1000L, init.heartbeatIntervalMs());
        long propertyMs = Math.max(200L, props.getThingModel().getPropertyIntervalMs());
        heartbeatTask = scheduler.scheduleAtFixedRate(this::heartbeatSafe, heartbeatMs, heartbeatMs, TimeUnit.MILLISECONDS);
        propertyTask = scheduler.scheduleAtFixedRate(this::propertyReportSafe, propertyMs, propertyMs, TimeUnit.MILLISECONDS);
        long positionTickMs = props.getThingModel().getPositionIntervalMs();
        if (positionTickMs > 0) {
            positionTask = scheduler.scheduleAtFixedRate(this::positionReportSafe,
                    Math.max(50L, positionTickMs), Math.max(50L, positionTickMs), TimeUnit.MILLISECONDS);
        }
        long reinitMs = props.getThingModel().getReinitIntervalMs();
        if (reinitMs > 0) {
            reinitTask = scheduler.scheduleAtFixedRate(this::refreshSessionSafe, reinitMs, reinitMs, TimeUnit.MILLISECONDS);
        }
    }

    private synchronized void cancelReports() {
        if (heartbeatTask != null) {
            heartbeatTask.cancel(false);
            heartbeatTask = null;
        }
        if (propertyTask != null) {
            propertyTask.cancel(false);
            propertyTask = null;
        }
        if (positionTask != null) {
            positionTask.cancel(false);
            positionTask = null;
        }
        if (reinitTask != null) {
            reinitTask.cancel(false);
            reinitTask = null;
        }
        lastPositionReportAt = 0L;
        lastReportedPose = null;
    }

    private void heartbeatSafe() {
        try {
            reportGateway.heartbeat();
        } catch (Exception exception) {
            log.warn("thing model heartbeat failed: {}", exception.getMessage());
            markChannelBroken();
        }
    }

    private void propertyReportSafe() {
        try {
            Map<String, Object> values = robotState.currentProperties();
            reportGateway.reportProperties(values);
            if (values.get("position") instanceof Map<?, ?> position) {
                markPositionReported(position);
            }
        } catch (Exception exception) {
            log.warn("thing model property report failed: {}", exception.getMessage());
            markChannelBroken();
        }
    }

    // 位置快通道：只含 position 的 property/report，判定与老协议 position/report 相同
    private void positionReportSafe() {
        try {
            RmsProperties.Report report = props.getReport();
            Map<String, Object> position = robotState.currentPosition();
            if (position == null) {
                return;
            }
            boolean intervalDue = System.currentTimeMillis() - lastPositionReportAt >= report.getPositionIntervalMs();
            boolean thresholdExceeded = false;
            double[] baseline = lastReportedPose;
            if (baseline == null) {
                thresholdExceeded = true;
            } else {
                double move = Math.hypot(doubleOf(position.get("x")) - baseline[0], doubleOf(position.get("y")) - baseline[1]);
                double yawDelta = normalizeAngle(doubleOf(position.get("yaw")) - baseline[2]);
                thresholdExceeded = move >= report.getPositionMoveThresholdM()
                        || Math.abs(yawDelta) >= report.getPositionYawThresholdRad();
            }
            if (!intervalDue && !thresholdExceeded) {
                return;
            }
            reportGateway.reportPosition(position);
            markPositionReported(position);
        } catch (Exception exception) {
            log.warn("thing model position report failed: {}", exception.getMessage());
            markChannelBroken();
        }
    }

    private void markPositionReported(Map<?, ?> position) {
        lastPositionReportAt = System.currentTimeMillis();
        if (position.get("x") instanceof Number && position.get("y") instanceof Number
                && position.get("yaw") instanceof Number) {
            lastReportedPose = new double[]{doubleOf(position.get("x")), doubleOf(position.get("y")),
                    doubleOf(position.get("yaw"))};
        }
    }

    private static double doubleOf(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0;
    }

    private static double normalizeAngle(double angle) {
        return Math.atan2(Math.sin(angle), Math.cos(angle));
    }

    // 空闲时云端会话丢失既不回 ACK 也没有事件可触发重连，定时重新 init 兜底（init 幂等）
    private void refreshSessionSafe() {
        ZenohChannel current = channel;
        if (!ready || current == null) {
            return;
        }
        try {
            ThingModelReportGateway.InitResult init = reportGateway.init(current, props.getZenoh().getQueryTimeoutMs());
            robotCode = init.robotCode();
            log.info("thing model session refreshed: robot_code={} heartbeat={}ms",
                    init.robotCode(), init.heartbeatIntervalMs());
        } catch (Exception exception) {
            log.warn("thing model session refresh failed, rebuild session: {}", exception.getMessage());
            current.markBroken();
        }
    }

    private void onTaskReported(RmsTask task) {
        if (task.status().failed()) {
            robotState.recordFault("TASK_FAILED", task.message());
        } else if (task.status() == RmsTaskStatus.COMPLETED) {
            robotState.clearFault();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("task_id", truncate(task.taskId(), 128));
        data.put("action_id", truncate(task.actionId() == null ? "" : task.actionId(), 128));
        if (task.taskType() != null && !task.taskType().isBlank()) {
            data.put("action_type", truncate(task.taskType(), 64));
        }
        data.put("action_status", ThingModelRobotState.taskStatus(task));
        data.put("msg", truncate(task.message() == null ? "" : task.message(), 512));
        data.put("timestamp", System.currentTimeMillis());
        // 只有 COMPLETED 的质检任务带质检结论，失败终态带 NG 会被任务流当成质检不合格
        if (task.isInspectionAction() && task.status() == RmsTaskStatus.COMPLETED) {
            data.put("result_report", codec.encode(RmsInspectionResultFactory.create(
                    task.taskId(), props.getBehavior().getInspectionResult(), task.parameters())));
        }
        eventPublisher.publish(ThingModelRoutes.EVENT_TASK_RESULT, data);
    }

    private void requestRebuild() {
        ZenohChannel current = channel;
        if (current != null) {
            current.markBroken();
        }
        scheduler.execute(this::ensureSession);
    }

    private void publishWithRetry(ReportAction action, String label) throws Exception {
        int attempts = Math.max(1, props.getThingModel().getAckRetries());
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                if (action.run()) {
                    return;
                }
            } catch (Exception exception) {
                log.warn("thing model {} failed, attempt={}/{}: {}", label, attempt, attempts, exception.getMessage());
                if (!isReady()) {
                    break;
                }
            }
        }
        log.error("thing model {} not acknowledged after {} attempts", label, attempts);
    }

    private void markChannelBroken() {
        ZenohChannel current = channel;
        if (current != null) {
            current.markBroken();
        }
    }

    private void closeChannel() {
        cancelReports();
        ready = false;
        eventPublisher.ready(false);
        reportGateway.detach();
        ZenohChannel current = channel;
        channel = null;
        if (current != null) {
            current.close();
        }
    }

    private static String truncate(String value, int maxLength) {
        return value != null && value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    @PreDestroy
    public void shutdown() {
        closeChannel();
        scheduler.shutdownNow();
        initExecutor.shutdownNow();
    }

    @FunctionalInterface
    private interface ReportAction {
        boolean run() throws Exception;
    }

    private static ScheduledThreadPoolExecutor createScheduler(String threadName) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, threadName);
            thread.setDaemon(true);
            return thread;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        return executor;
    }
}
