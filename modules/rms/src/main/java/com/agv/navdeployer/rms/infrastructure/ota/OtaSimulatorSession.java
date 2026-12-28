package com.agv.navdeployer.rms.infrastructure.ota;

import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec;
import com.agv.navdeployer.rms.infrastructure.zenoh.RmsMessageLog;
import com.agv.navdeployer.rms.infrastructure.zenoh.ZenohChannel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zioneer.robotmanager.common.thingmodel.message.RobotMessageEnvelope;
import io.zenoh.sample.Sample;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

public class OtaSimulatorSession {

    private static final Logger log = LoggerFactory.getLogger(OtaSimulatorSession.class);

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int HISTORY_LIMIT = 200;

    private final RmsProperties props;
    private final ObjectMapper mapper;
    private final Object lock = new Object();
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "rms-ota-pull");
        thread.setDaemon(true);
        return thread;
    });
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rms-ota-io");
        thread.setDaemon(true);
        return thread;
    });
    private final Set<String> processedActionIds = new LinkedHashSet<>();
    private final Deque<String> history = new ArrayDeque<>();
    private final List<Map<String, Object>> queuedActions = new ArrayList<>();

    private ThingModelEnvelopeCodec codec;
    private ZenohChannel channel;
    private String robotType;
    private String robotSn;
    private boolean started;
    private boolean manifestReported;
    private String activeVersion;
    private List<Map<String, Object>> currentManifest = List.of();
    private Map<String, Object> stagedPackage;
    private String stagedActionId;
    private Map<String, Object> currentAction;
    private String currentActionStatus;
    private List<Map<String, Object>> lastDownloadUrls = List.of();
    private volatile String lastError;
    private boolean pullNoReply;

    public OtaSimulatorSession(RmsProperties props, ObjectMapper mapper) {
        this.props = props;
        this.mapper = mapper;
    }

    public void start() {
        synchronized (lock) {
            if (started) {
                return;
            }
            robotType = props.getRobot().getRobotType();
            robotSn = props.getRobot().getRobotSn();
            codec = new ThingModelEnvelopeCodec(mapper);
            activeVersion = props.getOta().getInitialVersion();
            currentManifest = initialManifest(activeVersion);
            started = true;
            try {
                ensureChannelLocked();
                reportManifestLocked();
            } catch (Exception exception) {
                lastError = exception.getMessage();
                log.warn("ota simulator initial connect failed: {}", exception.getMessage());
            }
            long interval = Math.max(3000L, props.getOta().getPullIntervalMs());
            scheduler.scheduleWithFixedDelay(this::pullSafe, interval, interval, TimeUnit.MILLISECONDS);
            history("OTA 模拟器启动：robot_type=" + robotType + " robot_sn=" + robotSn
                    + " 初始版本=" + activeVersion);
            log.info("ota simulator started: robot_type={} robot_sn={} initial_version={}",
                    robotType, robotSn, activeVersion);
        }
    }

    public void shutdown() {
        synchronized (lock) {
            started = false;
            scheduler.shutdownNow();
            ioExecutor.shutdownNow();
            closeChannelLocked();
        }
    }

    public Map<String, Object> snapshot() {
        synchronized (lock) {
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("enabled", props.getOta().isEnabled());
            state.put("channel_open", channel != null && channel.isOpen());
            state.put("robot_type", robotType);
            state.put("robot_sn", robotSn);
            state.put("active_version", activeVersion);
            state.put("current_manifest", currentManifest);
            state.put("staged_package", stagedPackage);
            state.put("staged_action_id", stagedActionId);
            state.put("current_action", currentAction);
            state.put("current_action_status", currentActionStatus);
            state.put("queued_actions", List.copyOf(queuedActions));
            state.put("history", List.copyOf(history));
            state.put("last_download_urls", lastDownloadUrls);
            state.put("last_error", lastError);
            return state;
        }
    }

    public Map<String, Object> pullTasks() {
        synchronized (lock) {
            try {
                ensureChannelLocked();
                pullTasksLocked();
                lastError = null;
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("拉取任务失败：" + exception.getMessage());
                log.warn("ota task/get failed: {}", exception.getMessage());
            }
            return snapshotLocked();
        }
    }

    public Map<String, Object> completeCurrent() {
        synchronized (lock) {
            if (currentAction == null) {
                throw new IllegalStateException("没有待完成的 OTA Action");
            }
            try {
                String actionId = text(currentAction.get("action_id"));
                String type = text(currentAction.get("action_type"));
                if ("OTA_ACTIVATE".equals(type)) {
                    if (stagedPackage == null) {
                        reportLocked(actionId, "FAILED", "STAGED_VERSION_NOT_AVAILABLE");
                        markProcessed(actionId);
                        clearCurrent();
                        history("激活失败：没有待生效版本");
                        return snapshotLocked();
                    }
                    applyManifest(stagedPackage);
                    history("激活完成：运行版本 " + activeVersion);
                    stagedPackage = null;
                    stagedActionId = null;
                } else if ("OTA_STAGE".equals(type)) {
                    stagedPackage = copyMap(currentAction);
                    stagedActionId = actionId;
                    history("安装到待生效区完成：版本 " + text(currentAction.get("version")) + "（未生效）");
                } else {
                    applyManifest(currentAction);
                    history("升级完成：运行版本 " + activeVersion);
                }
                reportLocked(actionId, "COMPLETED", null);
                markProcessed(actionId);
                clearCurrent();
                reportManifestLocked();
                ioExecutor.execute(this::pullSafe);
                lastError = null;
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("完成动作失败：" + exception.getMessage());
                log.warn("ota complete failed: {}", exception.getMessage());
            }
            return snapshotLocked();
        }
    }

    public Map<String, Object> failCurrent(String detail) {
        synchronized (lock) {
            if (currentAction == null) {
                throw new IllegalStateException("没有待完成的 OTA Action");
            }
            String actionId = text(currentAction.get("action_id"));
            String failureDetail = detail == null || detail.isBlank() ? "SIMULATED_FAILURE" : detail.trim();
            try {
                reportLocked(actionId, "FAILED", failureDetail);
                markProcessed(actionId);
                clearCurrent();
                history("模拟失败：" + failureDetail);
                ioExecutor.execute(this::pullSafe);
                lastError = null;
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("上报失败动作出错：" + exception.getMessage());
            }
            return snapshotLocked();
        }
    }

    public Map<String, Object> reportManifest() {
        synchronized (lock) {
            try {
                ensureChannelLocked();
                reportManifestLocked();
                lastError = null;
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("上报清单失败：" + exception.getMessage());
            }
            return snapshotLocked();
        }
    }

    public Map<String, Object> queryDownloadUrls() {
        synchronized (lock) {
            if (currentAction == null) {
                throw new IllegalStateException("当前没有 OTA Action");
            }
            try {
                ensureChannelLocked();
                queryDownloadUrlsLocked(currentAction);
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("查询下载地址失败：" + exception.getMessage());
            }
            return snapshotLocked();
        }
    }

    private void pullSafe() {
        synchronized (lock) {
            if (!started) {
                return;
            }
            try {
                ensureChannelLocked();
                if (!manifestReported) {
                    reportManifestLocked();
                }
                pullTasksLocked();
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("定时拉取失败：" + exception.getMessage());
                closeChannelLocked();
            }
        }
    }

    private void pullTasksLocked() throws Exception {
        String key = OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.TASK_GET);
        String requestId = codec.newMessageId();
        String request = codec.request(requestId, Map.of(), props.getZenoh().getQueryTimeoutMs());
        RmsMessageLog.outboundQuery(key, request);
        Optional<String> reply = channel.query(key, request, props.getZenoh().getQueryTimeoutMs());
        if (reply.isEmpty()) {
            // 无回包 = RMS 上没有 ota/task/get 的应答方：OTA 网关未部署，或两边 zenoh 不在同一 namespace/router
            lastError = "RMS 无响应：ota/task/get 超时 " + props.getZenoh().getQueryTimeoutMs()
                    + "ms（检查 RMS 是否部署 OTA 网关、两边 zenoh 的 namespace 与 router 是否一致）";
            if (!pullNoReply) {
                pullNoReply = true;
                history(lastError);
                log.warn("ota task/get no reply within {}ms", props.getZenoh().getQueryTimeoutMs());
            }
            return;
        }
        pullNoReply = false;
        RmsMessageLog.inboundReply(key, reply.get());
        RobotMessageEnvelope<Object> envelope = codec.decodeReply(reply.get(), requestId);
        if (envelope.getStatus() == null || envelope.getStatus() != ThingModelEnvelopeCodec.STATUS_SUCCESS) {
            lastError = "task/get rejected: " + envelope.getErrorCode();
            return;
        }
        if (!(envelope.getPayload() instanceof List<?> actions)) {
            return;
        }
        int added = 0;
        for (Object item : actions) {
            if (!(item instanceof Map<?, ?> action)) {
                continue;
            }
            Map<String, Object> payload = copyMap(action);
            String actionId = text(payload.get("action_id"));
            if (actionId == null || processedActionIds.contains(actionId)
                    || (currentAction != null && actionId.equals(text(currentAction.get("action_id"))))
                    || containsQueued(actionId)) {
                continue;
            }
            queuedActions.add(payload);
            added++;
        }
        if (added > 0) {
            history("拉取到 " + added + " 条待执行 Action");
        }
        if (currentAction == null && !queuedActions.isEmpty()) {
            acceptActionLocked(queuedActions.remove(0));
        }
    }

    private boolean containsQueued(String actionId) {
        return queuedActions.stream().anyMatch(item -> actionId.equals(text(item.get("action_id"))));
    }

    private void onAction(Sample sample) {
        String raw = sampleText(sample);
        RmsMessageLog.inboundPublish(String.valueOf(sample.getKeyExpr()), raw);
        synchronized (lock) {
            try {
                RobotMessageEnvelope<Object> envelope = codec.decodeEnvelope(raw);
                Map<String, Object> payload = codec.objectPayload(envelope);
                String actionId = text(payload.get("action_id"));
                if (actionId == null) {
                    history("忽略无 action_id 的 OTA Action");
                    return;
                }
                if (processedActionIds.contains(actionId)
                        || (currentAction != null && actionId.equals(text(currentAction.get("action_id"))))
                        || containsQueued(actionId)) {
                    return;
                }
                if (currentAction != null) {
                    history("忙碌中，丢弃新 Action " + actionId);
                    return;
                }
                acceptActionLocked(payload);
            } catch (Exception exception) {
                lastError = exception.getMessage();
                history("解析 Action 失败：" + exception.getMessage());
                log.warn("ota action parse failed: {}", exception.getMessage());
            }
        }
    }

    private void acceptActionLocked(Map<String, Object> payload) {
        String actionId = text(payload.get("action_id"));
        String type = text(payload.get("action_type"));
        String version = text(payload.get("version"));
        if ("OTA_ACTIVATE".equals(type) && stagedPackage == null) {
            history("收到激活 Action " + actionId + "，但没有待生效版本，回 FAILED");
            try {
                reportLocked(actionId, "FAILED", "STAGED_VERSION_NOT_AVAILABLE");
            } catch (Exception exception) {
                lastError = exception.getMessage();
            }
            markProcessed(actionId);
            return;
        }
        currentAction = copyMap(payload);
        currentActionStatus = "IN_PROGRESS";
        history("收到 " + type + " action_id=" + actionId
                + (version == null ? "" : " version=" + version));
        try {
            reportLocked(actionId, "IN_PROGRESS", null);
        } catch (Exception exception) {
            lastError = exception.getMessage();
            history("上报 IN_PROGRESS 失败：" + exception.getMessage());
        }
        ioExecutor.execute(() -> {
            synchronized (lock) {
                if (currentAction != null && actionId.equals(text(currentAction.get("action_id")))) {
                    try {
                        ensureChannelLocked();
                        queryDownloadUrlsLocked(currentAction);
                    } catch (Exception exception) {
                        lastError = exception.getMessage();
                    }
                }
            }
        });
    }

    private void queryDownloadUrlsLocked(Map<String, Object> action) throws Exception {
        String packageId = text(action.get("package_id"));
        if (packageId == null) {
            return;
        }
        String key = OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.PACKAGE_DOWNLOAD_URL);
        String requestId = codec.newMessageId();
        String request = codec.request(requestId, Map.of("package_id", packageId),
                props.getZenoh().getQueryTimeoutMs());
        RmsMessageLog.outboundQuery(key, request);
        Optional<String> reply = channel.query(key, request, props.getZenoh().getQueryTimeoutMs());
        if (reply.isEmpty()) {
            lastError = "RMS 无响应：package/download-url 超时 " + props.getZenoh().getQueryTimeoutMs() + "ms";
            history(lastError);
            log.warn("ota package/download-url no reply within {}ms", props.getZenoh().getQueryTimeoutMs());
            return;
        }
        RmsMessageLog.inboundReply(key, reply.get());
        RobotMessageEnvelope<Object> envelope = codec.decodeReply(reply.get(), requestId);
        if (envelope.getStatus() == null || envelope.getStatus() != ThingModelEnvelopeCodec.STATUS_SUCCESS) {
            history("下载地址查询被拒绝：" + envelope.getErrorCode());
            return;
        }
        if (envelope.getPayload() instanceof List<?> urls) {
            lastDownloadUrls = urls.stream().map(OtaSimulatorSession::copyMap).toList();
            history("已查询安装包 " + packageId + " 下载地址 " + lastDownloadUrls.size() + " 条");
        }
    }

    private void reportLocked(String actionId, String status, String failureDetail) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action_id", actionId);
        payload.put("action_status", status);
        if (failureDetail != null) {
            payload.put("failure_detail", failureDetail);
        }
        payload.put("reported_at", System.currentTimeMillis());
        String messageId = codec.newMessageId();
        String json = codec.report(messageId, payload);
        String key = OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.ACTION_REPORT);
        RmsMessageLog.outboundPublish(key, json);
        channel.publish(key, json);
        currentActionStatus = status;
        history("上报 " + status + " action_id=" + actionId
                + (failureDetail == null ? "" : " detail=" + failureDetail));
    }

    private void reportManifestLocked() throws Exception {
        String messageId = codec.newMessageId();
        String json = codec.report(messageId, Map.of("manifest", currentManifest));
        String key = OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.MANIFEST_REPORT);
        RmsMessageLog.outboundPublish(key, json);
        channel.publish(key, json);
        manifestReported = true;
        history("已上报当前版本清单（版本 " + activeVersion + "）");
    }

    private void ensureChannelLocked() throws Exception {
        if (channel != null && channel.isOpen()) {
            return;
        }
        closeChannelLocked();
        ZenohChannel fresh = new ZenohChannel(props.getZenoh());
        fresh.open();
        fresh.subscribe(OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.ACTION), this::onAction);
        fresh.subscribe(OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.ACTION_REPORT_REPLY), this::onAck);
        fresh.subscribe(OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.MANIFEST_REPORT_REPLY), this::onAck);
        fresh.declareQueryable(OtaProtocolRoutes.key(robotType, robotSn, OtaProtocolRoutes.MANIFEST_GET),
                this::onManifestGet);
        channel = fresh;
        manifestReported = false;
        history("已连接 OTA topic：" + OtaProtocolRoutes.key(robotType, robotSn, "…"));
    }

    private void closeChannelLocked() {
        if (channel != null) {
            try {
                channel.close();
            } catch (Exception ignored) {
                // ignore
            }
            channel = null;
        }
        manifestReported = false;
    }

    private void onAck(Sample sample) {
        String raw = sampleText(sample);
        RmsMessageLog.inboundPublish(String.valueOf(sample.getKeyExpr()), raw);
        synchronized (lock) {
            try {
                RobotMessageEnvelope<Object> envelope = codec.decodeEnvelope(raw);
                history("收到云端 ACK：status=" + envelope.getStatus()
                        + (envelope.getErrorCode() == null ? "" : " error=" + envelope.getErrorCode()));
            } catch (Exception exception) {
                history("ACK 解析失败：" + exception.getMessage());
            }
        }
    }

    private void onManifestGet(io.zenoh.query.Query query) {
        String key = String.valueOf(query.getKeyExpr());
        synchronized (lock) {
            try {
                String raw = ZenohChannel.readPayload(query);
                RmsMessageLog.inboundQuery(key, raw);
                RobotMessageEnvelope<Object> envelope = codec.decodeEnvelope(raw);
                String json = codec.successReply(envelope.getMessageId(), Map.of("manifest", currentManifest));
                ZenohChannel.replyJson(query, json);
                RmsMessageLog.outboundReply(key, json);
                history("响应云端清单拉取，当前版本 " + activeVersion);
            } catch (Exception exception) {
                ZenohChannel.replyError(query, exception.getMessage());
                log.warn("ota manifest/get failed key={} reason={}", key, exception.getMessage());
            }
        }
    }

    private void applyManifest(Map<String, Object> action) {
        Object manifest = action.get("manifest");
        if (manifest instanceof List<?> list) {
            currentManifest = list.stream().map(OtaSimulatorSession::copyMap).toList();
        }
        String version = text(action.get("version"));
        if (version != null) {
            activeVersion = version;
        }
    }

    private void markProcessed(String actionId) {
        if (actionId != null) {
            processedActionIds.add(actionId);
            if (processedActionIds.size() > 500) {
                processedActionIds.remove(processedActionIds.iterator().next());
            }
        }
    }

    private void clearCurrent() {
        currentAction = null;
        currentActionStatus = null;
    }

    private Map<String, Object> snapshotLocked() {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("enabled", props.getOta().isEnabled());
        state.put("channel_open", channel != null && channel.isOpen());
        state.put("robot_type", robotType);
        state.put("robot_sn", robotSn);
        state.put("active_version", activeVersion);
        state.put("current_manifest", currentManifest);
        state.put("staged_package", stagedPackage);
        state.put("staged_action_id", stagedActionId);
        state.put("current_action", currentAction);
        state.put("current_action_status", currentActionStatus);
        state.put("queued_actions", List.copyOf(queuedActions));
        state.put("history", List.copyOf(history));
        state.put("last_download_urls", lastDownloadUrls);
        state.put("last_error", lastError);
        return state;
    }

    private void history(String message) {
        history.addFirst(LocalTime.now().format(TIME) + "  " + message);
        while (history.size() > HISTORY_LIMIT) {
            history.removeLast();
        }
    }

    private List<Map<String, Object>> initialManifest(String version) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("key", props.getOta().getInitialManifestKey());
        entry.put("name", props.getOta().getInitialManifestKey());
        entry.put("version", version);
        entry.put("children", List.of());
        return List.of(entry);
    }

    private static String sampleText(Sample sample) {
        if (sample == null || sample.getPayload() == null) {
            return "";
        }
        String text = sample.getPayload().tryToString();
        return text == null ? new String(sample.getPayload().toBytes(), StandardCharsets.UTF_8) : text;
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Map<String, Object> copyMap(Object value) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            map.forEach((key, item) -> result.put(String.valueOf(key), item));
        }
        return result;
    }

}
