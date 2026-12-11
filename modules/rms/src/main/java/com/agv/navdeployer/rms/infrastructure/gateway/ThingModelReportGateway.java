package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelReplyAwaiter;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRoutes;
import com.agv.navdeployer.rms.infrastructure.zenoh.RmsMessageLog;
import com.agv.navdeployer.rms.infrastructure.zenoh.ZenohChannel;
import com.zioneer.robotmanager.common.thingmodel.message.RobotMessageEnvelope;
import com.zioneer.robotmanager.common.thingmodel.validation.ValidationResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class ThingModelReportGateway {

    private static final Logger log = LoggerFactory.getLogger(ThingModelReportGateway.class);

    public record InitResult(String robotCode, String robotTypeNo, String robotSn, String modelVersion,
                             long heartbeatIntervalMs, long offlineThresholdMs) {
    }

    private final ThingModelEnvelopeCodec codec;
    private final ThingModelReplyAwaiter awaiter;
    private final ThingModelRobotModel model;
    private final RmsProperties props;
    private final ThingModelClock clock;

    private static final int HEARTBEAT_LOG_EVERY = 12;
    private static final long POSITION_LOG_INTERVAL_MS = 5000L;
    private final java.util.concurrent.atomic.AtomicLong heartbeatCount = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastPositionLogAt = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong positionReports = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong lastPropertyTimestamp = new java.util.concurrent.atomic.AtomicLong();
    private volatile ZenohChannel channel;
    private volatile String robotTypeNo;
    private volatile String robotSn;

    public ThingModelReportGateway(ThingModelEnvelopeCodec codec, ThingModelReplyAwaiter awaiter,
                                   ThingModelRobotModel model, RmsProperties props, ThingModelClock clock) {
        this.codec = codec;
        this.awaiter = awaiter;
        this.model = model;
        this.props = props;
        this.clock = clock;
    }

    public void attach(ZenohChannel channel, String robotTypeNo, String robotSn) {
        this.channel = channel;
        this.robotTypeNo = robotTypeNo;
        this.robotSn = robotSn;
    }

    public void detach() {
        this.channel = null;
    }

    public boolean attached() {
        return channel != null && channel.isOpen();
    }

    public ThingModelReplyAwaiter awaiter() {
        return awaiter;
    }

    public String key(String suffix) {
        return ThingModelRoutes.key(robotTypeNo, robotSn, suffix);
    }

    public InitResult init(ZenohChannel target, long timeoutMs) throws Exception {
        String route = props.getThingModel().getInitRoute();
        String suffix = route == null || route.isBlank() ? ThingModelRoutes.INIT : route.trim();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model_version", model.modelVersion());
        // 非标准可选字段：云端建档时采用，名字只在仍是默认名（SN）时覆盖
        RmsProperties.Robot robot = props.getRobot();
        putText(payload, "robot_name", robot.getRobotName());
        putText(payload, "ip", robot.getIp());
        putText(payload, "firmware_version", robot.getFirmwareVersion());
        String messageId = codec.newMessageId();
        String request = codec.request(messageId, payload, timeoutMs);
        String key = ThingModelRoutes.key(props.getRobot().getRobotType(), props.getRobot().getRobotSn(), suffix);
        RmsMessageLog.outboundQuery(key, request);
        String reply = target.query(key, request, timeoutMs).orElseThrow(
                () -> new IllegalStateException("init query timeout: " + key));
        RmsMessageLog.inboundReply(key, reply);
        RobotMessageEnvelope<Object> envelope = codec.decodeReply(reply, messageId);
        clock.sample(envelope.getTimestamp());
        if (envelope.getStatus() != ThingModelEnvelopeCodec.STATUS_SUCCESS) {
            throw new IllegalStateException("init rejected: status=" + envelope.getStatus()
                    + " code=" + envelope.getErrorCode() + " message=" + envelope.getErrorMessage());
        }
        Map<String, Object> data = codec.objectPayload(envelope);
        InitResult result = new InitResult(
                text(data.get("robot_code")),
                text(data.get("robot_type_no")),
                text(data.getOrDefault("robot_sn", props.getRobot().getRobotSn())),
                text(data.get("model_version")),
                longOf(data.get("heartbeat_interval_ms"), props.getReport().getHeartbeatIntervalMs()),
                longOf(data.get("offline_threshold_ms"), 0L));
        if (result.robotCode() == null || result.robotCode().isBlank()) {
            throw new IllegalStateException("init reply without robot_code");
        }
        return result;
    }

    public void heartbeat() throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("uptime_ms", ManagementFactory.getRuntimeMXBean().getUptime());
        // 心跳低频打印（每 12 次约 2 分钟一条），避免周期日志刷屏又能在排障时看到 payload
        boolean log = heartbeatCount.getAndIncrement() % HEARTBEAT_LOG_EVERY == 0;
        publish(ThingModelRoutes.SYS_HEARTBEAT, codec.report(codec.newMessageId(), payload), log);
    }

    public boolean reportProperties(Map<String, Object> values) throws Exception {
        publish(ThingModelRoutes.PROPERTY_REPORT, codec.report(codec.newMessageId(), propertyTimestamp(), values), true);
        return true;
    }

    public void reportPosition(Map<String, Object> position) throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("position", position);
        positionReports.incrementAndGet();
        long now = System.currentTimeMillis();
        boolean logPayload = now - lastPositionLogAt.get() >= POSITION_LOG_INTERVAL_MS;
        if (logPayload) {
            lastPositionLogAt.set(now);
            log.info("thing model position reports since last log: {}", positionReports.getAndSet(0));
        }
        publish(ThingModelRoutes.PROPERTY_REPORT, codec.report(codec.newMessageId(), propertyTimestamp(), values), logPayload);
    }

    // 云端对"同一时间戳、不同取值"的属性上报判冲突并整条丢弃：全量与位置两路共用严格递增的时间戳
    long propertyTimestamp() {
        long now = System.currentTimeMillis();
        return lastPropertyTimestamp.accumulateAndGet(now, (previous, current) -> Math.max(current, previous + 1));
    }

    public boolean reportEvent(String eventId, Object data, boolean awaitAck) throws Exception {
        ValidationResult validation = model.validateEventOutput(eventId, data);
        if (!validation.isValid()) {
            log.warn("thing model event dropped, local output does not match model: event_id={} issues={}",
                    eventId, ThingModelRobotModel.describe(validation));
            return true;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_id", eventId);
        payload.put("data", data);
        String messageId = codec.newMessageId();
        CompletableFuture<RobotMessageEnvelope<Object>> ack = awaitAck ? awaiter.register(messageId) : null;
        publish(ThingModelRoutes.EVENT_REPORT, codec.report(messageId, payload), true);
        return !awaitAck || awaitAck(ack, "event/report", messageId);
    }

    public boolean reportCapabilities(Object snapshot, boolean awaitAck) throws Exception {
        String messageId = codec.newMessageId();
        CompletableFuture<RobotMessageEnvelope<Object>> ack = awaitAck ? awaiter.register(messageId) : null;
        publish(ThingModelRoutes.CAPABILITY_REPORT, codec.report(messageId, snapshot), true);
        return !awaitAck || awaitAck(ack, "capability/report", messageId);
    }

    private boolean awaitAck(CompletableFuture<RobotMessageEnvelope<Object>> ack, String route, String messageId)
            throws Exception {
        long timeoutMs = props.getThingModel().getAckTimeoutMs();
        try {
            RobotMessageEnvelope<Object> envelope = ack.get(timeoutMs, TimeUnit.MILLISECONDS);
            if (envelope.getStatus() != ThingModelEnvelopeCodec.STATUS_SUCCESS) {
                log.warn("thing model {} ack rejected: message_id={} code={} message={}", route, messageId,
                        envelope.getErrorCode(), envelope.getErrorMessage());
                return false;
            }
            return true;
        } catch (TimeoutException exception) {
            awaiter.cancel(messageId);
            log.warn("thing model {} ack timeout: message_id={} timeout_ms={}", route, messageId, timeoutMs);
            return false;
        }
    }

    private void publish(String suffix, String json, boolean logPayload) throws Exception {
        ZenohChannel current = channel;
        if (current == null || !current.isOpen()) {
            throw new IllegalStateException("thing model channel is not attached");
        }
        String key = key(suffix);
        if (logPayload) {
            RmsMessageLog.outboundPublish(key, json);
        }
        current.publish(key, json);
    }

    private static void putText(Map<String, Object> payload, String key, String value) {
        if (value != null && !value.isBlank()) {
            payload.put(key, value.trim());
        }
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    /** 云端按契约发数字；兼容把 Long 序列化成字符串的实现。 */
    private static long longOf(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }
}
