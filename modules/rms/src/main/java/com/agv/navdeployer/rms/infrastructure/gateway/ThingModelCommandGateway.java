package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.application.RmsBodyOpsService;
import com.agv.navdeployer.rms.application.RmsTaskService;
import com.agv.navdeployer.rms.application.ThingModelRobotState;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.TaskCommandRequest;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.TaskInfoReport;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelClock;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelEnvelopeCodec;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelErrorCodes;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelProtocolException;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRobotModel;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRoutes;
import com.agv.navdeployer.rms.infrastructure.zenoh.RmsMessageLog;
import com.agv.navdeployer.rms.infrastructure.zenoh.ZenohChannel;
import com.zioneer.robotmanager.common.thingmodel.message.RobotMessageEnvelope;
import com.zioneer.robotmanager.common.thingmodel.validation.ValidationResult;
import io.zenoh.query.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

public class ThingModelCommandGateway {

    private static final Logger log = LoggerFactory.getLogger(ThingModelCommandGateway.class);

    private static final List<String> QUERYABLE_ROUTES = List.of(
            ThingModelRoutes.PROPERTY_GET,
            ThingModelRoutes.PROPERTY_SET,
            ThingModelRoutes.ACTION_INVOKE,
            ThingModelRoutes.CAPABILITY_GET,
            ThingModelRoutes.CAPABILITY_INVOKE);

    // 预签名地址带签名，不能原样进日志
    private static final Pattern URL_FIELD = Pattern.compile(
            "(\"(?:upload_url|map_url|template_file_url|path_url|url)\"\\s*:\\s*\")[^\"]*(\")");

    private static final String CONFLICT_ACTION_FAIL = "FAIL";

    private final RmsTaskService taskService;
    private final RmsBodyOpsService bodyOps;
    private final List<ThingModelActionHandler> handlers;
    private final ThingModelRobotState robotState;
    private final ThingModelRobotModel model;
    private final ThingModelEnvelopeCodec codec;
    private final ThingModelClock clock;
    private final RmsProperties props;
    private final long periodicLogIntervalMs;

    // action/invoke 里有最长 300 s 的同步动作，不能占 Zenoh 回调线程
    private final ExecutorService actionExecutor = Executors.newFixedThreadPool(4, runnable -> {
        Thread thread = new Thread(runnable, "rms-thing-model-action");
        thread.setDaemon(true);
        return thread;
    });

    public ThingModelCommandGateway(RmsTaskService taskService,
                                    RmsBodyOpsService bodyOps,
                                    List<ThingModelActionHandler> handlers,
                                    ThingModelRobotState robotState,
                                    ThingModelRobotModel model,
                                    ThingModelEnvelopeCodec codec,
                                    ThingModelClock clock,
                                    RmsProperties props,
                                    long periodicLogIntervalMs) {
        this.taskService = taskService;
        this.bodyOps = bodyOps;
        this.handlers = List.copyOf(handlers);
        this.robotState = robotState;
        this.model = model;
        this.codec = codec;
        this.clock = clock;
        this.props = props;
        this.periodicLogIntervalMs = periodicLogIntervalMs;
    }

    public void shutdown() {
        actionExecutor.shutdownNow();
    }

    public void attach(ZenohChannel channel, String robotTypeNo, String robotSn) throws Exception {
        for (String suffix : QUERYABLE_ROUTES) {
            channel.declareQueryable(ThingModelRoutes.key(robotTypeNo, robotSn, suffix), query -> dispatch(query, suffix));
        }
        log.info("thing model queryables ready: robot_type_no={} robot_sn={} routes={}", robotTypeNo, robotSn, QUERYABLE_ROUTES);
    }

    void dispatch(Query query, String suffix) {
        String key = String.valueOf(query.getKeyExpr());
        String raw = ZenohChannel.readPayload(query);
        RobotMessageEnvelope<Object> envelope;
        try {
            envelope = codec.decodeRequest(raw);
        } catch (ThingModelProtocolException exception) {
            RmsMessageLog.inboundQuery(key, redactUrls(raw));
            replyAndClose(query, key, null, exception, false);
            return;
        }
        clock.sample(envelope.getTimestamp());
        String correlationId = envelope.getMessageId();
        // action/invoke 是一次性指令，逐条打印；其余路由是云端周期轮询，按 key 节流
        boolean action = ThingModelRoutes.ACTION_INVOKE.equals(suffix);
        if (action) {
            RmsMessageLog.inboundQuery(key, redactUrls(raw));
        } else {
            RmsMessageLog.inboundQueryThrottled(key, raw, periodicLogIntervalMs);
        }
        // 过期判断以云端时钟为基准，过期的命令不得执行
        if (clock.expired(envelope.getTimestamp(), envelope.getTtlMs())) {
            replyAndClose(query, key, correlationId, ThingModelProtocolException.rejected(ThingModelErrorCodes.COMMAND_EXPIRED,
                    "command expired: timestamp=" + envelope.getTimestamp() + " ttl_ms=" + envelope.getTtlMs()), !action);
            return;
        }
        if (action) {
            try {
                actionExecutor.execute(() -> invoke(query, key, correlationId, envelope));
            } catch (RejectedExecutionException exception) {
                replyAndClose(query, key, correlationId,
                        ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, "nav-deployer is shutting down", exception),
                        false);
            }
            return;
        }
        try {
            Object output = handle(suffix, envelope);
            replyAndClose(query, key, correlationId, codec.successReply(correlationId, output), true);
        } catch (ThingModelProtocolException exception) {
            replyAndClose(query, key, correlationId, exception, true);
        } catch (Exception exception) {
            log.warn("thing model query failed key={} payload={}", key, raw, exception);
            replyAndClose(query, key, correlationId,
                    ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, "nav-deployer failed: "
                            + exception.getMessage(), exception), true);
        }
    }

    private void invoke(Query query, String key, String correlationId, RobotMessageEnvelope<Object> envelope) {
        try {
            Object output = actionInvoke(envelope.getPayload());
            replyAndClose(query, key, correlationId, codec.successReply(correlationId, output), false);
        } catch (ThingModelProtocolException exception) {
            replyAndClose(query, key, correlationId, exception, false);
        } catch (Exception exception) {
            log.warn("thing model action failed key={} action_id={}", key, actionIdOf(envelope), exception);
            replyAndClose(query, key, correlationId,
                    ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, "nav-deployer failed: "
                            + exception.getMessage(), exception), false);
        }
    }

    private Object handle(String suffix, RobotMessageEnvelope<Object> envelope) {
        return switch (suffix) {
            case ThingModelRoutes.PROPERTY_GET -> propertyGet(envelope.getPayload());
            case ThingModelRoutes.PROPERTY_SET -> propertySet(envelope.getPayload());
            case ThingModelRoutes.CAPABILITY_GET -> capabilitySnapshot();
            default -> throw ThingModelProtocolException.rejected(ThingModelErrorCodes.CAPABILITY_UNDEFINED,
                    "capability is not defined: " + payloadMap(envelope).get("capability_id"));
        };
    }

    private Object propertyGet(Object payload) {
        if (!(payload instanceof List<?> ids)) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID, "property/get payload must be an array of property ids");
        }
        Map<String, Object> current = robotState.currentProperties();
        Map<String, Object> result = new LinkedHashMap<>();
        for (Object id : ids) {
            String propertyId = String.valueOf(id);
            if (model.property(propertyId) == null) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PROPERTY_UNDEFINED, "property is not defined: " + propertyId);
            }
            if (current.containsKey(propertyId)) {
                result.put(propertyId, current.get(propertyId));
            }
        }
        return result;
    }

    private Object propertySet(Object payload) {
        Map<String, Object> values = payloadMap(payload);
        if (values.size() != 1) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID, "property/set payload must contain exactly one property");
        }
        Map.Entry<String, Object> entry = values.entrySet().iterator().next();
        if (!model.isWritable(entry.getKey())) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PROPERTY_NOT_WRITABLE, "property is not writable: " + entry.getKey());
        }
        ValidationResult validation = model.validatePropertyValue(entry.getKey(), entry.getValue());
        if (!validation.isValid()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PROPERTY_VALUE_INVALID, ThingModelRobotModel.describe(validation));
        }
        if ("operating_mode".equals(entry.getKey())) {
            switchMode(String.valueOf(entry.getValue()).toUpperCase(Locale.ROOT));
        }
        return Map.of();
    }

    // 与 mode.set 落到同一个内部实现
    private void switchMode(String mode) {
        try {
            bodyOps.switchMode(mode);
        } catch (IllegalStateException exception) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MODE_STATE_NOT_ALLOWED, exception.getMessage());
        }
    }

    private Object actionInvoke(Object payload) {
        Map<String, Object> request = payloadMap(payload);
        String actionId = String.valueOf(request.get("action_id"));
        Object input = request.get("input") == null ? Map.of() : request.get("input");
        ValidationResult inputValidation = model.validateActionInput(actionId, input);
        if (!inputValidation.isValid()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.ACTION_INPUT_INVALID, ThingModelRobotModel.describe(inputValidation));
        }
        Map<String, Object> actionInput = payloadMap(input);
        Object output = invokeRegistered(actionId, actionInput);
        ValidationResult outputValidation = model.validateActionOutput(actionId, output);
        if (!outputValidation.isValid()) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED,
                    "action output does not match local model: " + ThingModelRobotModel.describe(outputValidation), null);
        }
        return output;
    }

    private Object invokeRegistered(String actionId, Map<String, Object> input) {
        for (ThingModelActionHandler handler : handlers) {
            if (handler.supports(actionId)) {
                return handler.invoke(actionId, input);
            }
        }
        return invokeTaskAction(actionId, input);
    }

    private String actionIdOf(RobotMessageEnvelope<Object> envelope) {
        return envelope.getPayload() instanceof Map<?, ?> map && map.get("action_id") != null
                ? String.valueOf(map.get("action_id")) : "?";
    }

    private Object invokeTaskAction(String actionId, Map<String, Object> input) {
        String taskId = text(input.get("task_id"));
        return switch (actionId) {
            case "task.add" -> toOutcome(taskService.addTask(new TaskCommandRequest(
                    taskId, text(input.get("action_id")), null, lower(text(input.get("task_type"))),
                    text(input.get("task_template_type")), text(input.get("template_code")),
                    text(input.get("template_id")),
                    input.get("parameters") == null ? Map.of() : payloadMap(input.get("parameters")))));
            case "task.start" -> {
                // RMS 调度不带 conflict_action；仿真只支持 FAIL（有在途任务即拒绝），其余取值按文档回 status=2
                String conflictAction = text(input.get("conflict_action"));
                if (conflictAction != null && !CONFLICT_ACTION_FAIL.equals(conflictAction)) {
                    throw ThingModelProtocolException.rejected(ThingModelErrorCodes.CONFLICT_ACTION_UNSUPPORTED,
                            "conflict_action 取值不支持（仿真只支持 FAIL）: " + conflictAction);
                }
                String missingTemplate = taskService.templateMissingMessage(taskId).orElse(null);
                if (missingTemplate != null) {
                    throw ThingModelProtocolException.rejected(ThingModelErrorCodes.TASK_TEMPLATE_MISSING, missingTemplate);
                }
                yield toOutcome(taskService.startTask(new TaskCommandRequest(
                        taskId, text(input.get("action_id")), null, lower(text(input.get("task_type"))),
                        null, null, null, Map.of())));
            }
            case "task.pause" -> toOutcome(taskService.pauseTask(taskId));
            case "task.resume" -> toOutcome(taskService.resumeTask(taskId));
            case "task.stop" -> toOutcome(taskService.stopTask(taskId));
            case "task.delete" -> toOutcome(taskService.deleteTask(taskId));
            case "task.status" -> taskStatus(taskId);
            default -> throw ThingModelProtocolException.rejected(ThingModelErrorCodes.ACTION_UNDEFINED, "action is not defined: " + actionId);
        };
    }

    private Object taskStatus(String taskId) {
        BodyReply reply = taskService.taskStatus(taskId);
        if (reply.status() != 0) {
            return toOutcome(reply);
        }
        if (!(reply.data() instanceof TaskInfoReport report)) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, "task status unavailable", null);
        }
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("action_status", ThingModelRobotState.taskStatus(
                com.agv.navdeployer.rms.domain.RmsTaskStatus.fromWire(report.taskStatus())));
        output.put("msg", "");
        output.put("update_time", System.currentTimeMillis());
        return output;
    }

    private Object toOutcome(BodyReply reply) {
        if (reply.status() == 0) {
            return Map.of();
        }
        if (reply.status() >= 500) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.DEVICE_HANDLER_FAILED, reply.msg(), null);
        }
        throw ThingModelProtocolException.rejected(ThingModelErrorCodes.TASK_REJECTED, reply.msg());
    }

    private Object capabilitySnapshot() {
        return Map.of("capability_revision", props.getThingModel().getCapabilityRevision(), "capabilities", List.of());
    }

    private Map<String, Object> payloadMap(Object payload) {
        if (!(payload instanceof Map<?, ?> map)) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.PAYLOAD_INVALID, "payload must be a JSON object");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        map.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private void replyAndClose(Query query, String key, String correlationId,
                               ThingModelProtocolException error, boolean throttled) {
        replyAndClose(query, key, correlationId,
                codec.errorReply(correlationId, error.status(), error.errorCode(), error.getMessage()), throttled);
    }

    private void replyAndClose(Query query, String key, String correlationId, String json, boolean throttled) {
        try {
            if (throttled) {
                RmsMessageLog.outboundReplyThrottled(key, json, periodicLogIntervalMs);
            } else {
                RmsMessageLog.outboundReply(key, json);
            }
            ZenohChannel.replyJson(query, json);
        } finally {
            try {
                query.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String redactUrls(String json) {
        return json == null ? null : URL_FIELD.matcher(json).replaceAll("$1[redacted]$2");
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(Locale.ROOT);
    }
}
