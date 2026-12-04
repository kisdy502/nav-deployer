package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.application.RmsBodyOpsService;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelErrorCodes;
import com.agv.navdeployer.rms.application.RmsTelemetryService;
import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.domain.RmsTaskRegistry;
import com.agv.navdeployer.rms.infrastructure.inspection.RmsInspectionUploader;
import com.agv.navdeployer.rms.infrastructure.log.RmsLogCollector;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelProtocolException;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelRoutes;
import com.agv.navdeployer.rms.infrastructure.session.ThingModelEventPublisher;
import com.agv.navdeployer.rms.infrastructure.teach.RmsTeachCollector;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public class ThingModelOpsActions implements ThingModelActionHandler {

    private static final Logger log = LoggerFactory.getLogger(ThingModelOpsActions.class);

    private static final String UPLOAD_START = "task.result_files.upload_start";
    private static final String CAMERA = "camera.control";
    private static final String TEACH = "teach.capture";
    private static final String LOG_COLLECT = "log.collect";
    private static final String CONFIG_GET = "config.get";
    private static final String CONFIG_SET = "config.set";
    private static final String MODE_SET = "mode.set";
    private static final String POSE_QUERY = "pose.query";
    private static final String AGV_VECTOR = "agv_vector";

    private static final Set<String> ACTION_IDS = Set.of(
            UPLOAD_START, CAMERA, TEACH, LOG_COLLECT, CONFIG_GET, CONFIG_SET, MODE_SET, POSE_QUERY);
    private static final Set<String> POSE_KEYS = Set.of(AGV_VECTOR, "head_vector", "leftarm_vector",
            "rightarm_vector", "waist_joints", "left_joints", "right_joints");
    private static final int MAX_POSE_VALUES = 16;

    private final RmsInspectionUploader inspectionUploader;
    private final RmsLogCollector logCollector;
    private final RmsTeachCollector teachCollector;
    private final RmsTelemetryService telemetryService;
    private final RmsBodyOpsService bodyOps;
    private final RmsTaskRegistry taskRegistry;
    private final ThingModelEventPublisher eventPublisher;
    private final ObjectMapper mapper;

    public ThingModelOpsActions(RmsInspectionUploader inspectionUploader,
                                RmsLogCollector logCollector,
                                RmsTeachCollector teachCollector,
                                RmsTelemetryService telemetryService,
                                RmsBodyOpsService bodyOps,
                                RmsTaskRegistry taskRegistry,
                                ThingModelEventPublisher eventPublisher,
                                ObjectMapper mapper) {
        this.inspectionUploader = inspectionUploader;
        this.logCollector = logCollector;
        this.teachCollector = teachCollector;
        this.telemetryService = telemetryService;
        this.bodyOps = bodyOps;
        this.taskRegistry = taskRegistry;
        this.eventPublisher = eventPublisher;
        this.mapper = mapper;
    }

    @Override
    public Set<String> actionIds() {
        return ACTION_IDS;
    }

    @Override
    public Object invoke(String actionId, Map<String, Object> input) {
        return switch (actionId) {
            case UPLOAD_START -> uploadStart(input);
            case CAMERA -> camera(input);
            case TEACH -> teach(input);
            case LOG_COLLECT -> collectLog(input);
            case CONFIG_GET -> configGet();
            case CONFIG_SET -> configSet(input);
            case MODE_SET -> modeSet(input);
            case POSE_QUERY -> poseQuery();
            default -> throw ThingModelProtocolException.rejected(ThingModelErrorCodes.ACTION_UNDEFINED, "action is not defined: " + actionId);
        };
    }

    private Map<String, Object> uploadStart(Map<String, Object> input) {
        String taskId = ThingModelActionSupport.text(input, "task_id");
        if (!inspectionUploader.startUpload(taskId, ThingModelActionSupport.text(input, "upload_url"),
                true, this::onUploadFinished)) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.TASK_NOT_FOUND, "任务不存在或没有可上传的结果: " + taskId);
        }
        log.info("thing model task.result_files.upload_start accepted: task_id={}", taskId);
        return Map.of();
    }

    private void onUploadFinished(RmsInspectionUploader.UploadOutcome outcome) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("task_id", ThingModelActionSupport.truncate(outcome.taskId(), 128));
        taskRegistry.find(outcome.taskId()).map(RmsTask::actionId)
                .ifPresent(actionId -> data.put("action_id", ThingModelActionSupport.truncate(actionId, 128)));
        if (outcome.success()) {
            data.put("result", "SUCCEEDED");
            data.put("file_name", ThingModelActionSupport.truncate(outcome.fileName(), 256));
            data.put("file_size", outcome.fileSize());
            data.put("sha256", outcome.sha256());
        } else {
            data.put("result", "FAILED");
            data.put("msg", ThingModelActionSupport.truncate(outcome.errorMessage(), 512));
        }
        eventPublisher.publish(ThingModelRoutes.EVENT_RESULT_FILES_UPLOADED, data);
    }

    private Map<String, Object> camera(Map<String, Object> input) {
        String camera = ThingModelActionSupport.text(input, "camera");
        boolean enable = Boolean.TRUE.equals(input.get("enable"));
        try {
            bodyOps.controlCamera(camera, enable, ThingModelActionSupport.text(input, "url"));
        } catch (IllegalArgumentException exception) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_REQUEST, exception.getMessage());
        }
        log.info("thing model camera.control accepted: camera={} enable={}", camera, enable);
        return Map.of();
    }

    private Map<String, Object> teach(Map<String, Object> input) {
        String template = ThingModelActionSupport.text(input, "template");
        String node = ThingModelActionSupport.text(input, "node");
        String camera = ThingModelActionSupport.text(input, "camera");
        String rejected = teachCollector.submit(0, template, node, camera,
                ThingModelActionSupport.text(input, "upload_url"), this::onTeachFinished);
        if (rejected != null) {
            throw ThingModelProtocolException.rejected(rejected, ThingModelErrorCodes.COLLECTION_BUSY.equals(rejected)
                    ? "已有进行中的采集，请稍后再试" : "采集参数无法执行");
        }
        log.info("thing model teach.capture accepted: template={} node={} camera={} harness={}",
                template, node, camera, ThingModelActionSupport.text(input, "harness"));
        return Map.of();
    }

    private void onTeachFinished(RmsTeachCollector.TeachOutcome outcome) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("template", ThingModelActionSupport.truncate(outcome.template(), 128));
        data.put("node", ThingModelActionSupport.truncate(outcome.node(), 128));
        data.put("camera", outcome.camera());
        if (outcome.success()) {
            data.put("result", "SUCCEEDED");
            data.put("file_name", ThingModelActionSupport.truncate(outcome.fileName(), 256));
            data.put("file_size", outcome.fileSize());
            data.put("sha256", outcome.sha256());
        } else {
            data.put("result", "FAILED");
            data.put("msg", ThingModelActionSupport.truncate(outcome.message(), 512));
        }
        eventPublisher.publish(ThingModelRoutes.EVENT_TEACH_CAPTURE_RESULT, data);
    }

    private Map<String, Object> collectLog(Map<String, Object> input) {
        RmsLogCollector.Command command = new RmsLogCollector.Command(
                ThingModelActionSupport.text(input, "collection_id"),
                ThingModelActionSupport.text(input, "file_name"),
                ThingModelActionSupport.text(input, "upload_url"),
                ThingModelActionSupport.text(input, "content_type"),
                ((Number) input.get("expires_at")).longValue());
        String rejected = logCollector.submit(command, this::onLogFinished);
        if (rejected != null) {
            throw ThingModelProtocolException.rejected(rejected, ThingModelErrorCodes.COLLECTION_BUSY.equals(rejected)
                    ? "已有采集在进行，请稍后再试" : "日志采集参数无法执行");
        }
        log.info("thing model log.collect accepted: collection_id={} file_name={}",
                command.collectionId(), command.fileName());
        return Map.of();
    }

    private void onLogFinished(RmsLogCollector.LogOutcome outcome) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("collection_id", ThingModelActionSupport.truncate(outcome.collectionId(), 64));
        if (outcome.success()) {
            data.put("result", "SUCCEEDED");
            data.put("file_name", ThingModelActionSupport.truncate(outcome.fileName(), 256));
            data.put("file_size", outcome.fileSize());
            data.put("sha256", outcome.sha256());
        } else {
            data.put("result", "FAILED");
            data.put("stage", outcome.stage() == null ? "COLLECT" : outcome.stage().toUpperCase(Locale.ROOT));
            data.put("error_code", ThingModelActionSupport.truncate(outcome.errorCode(), 64));
        }
        eventPublisher.publish(ThingModelRoutes.EVENT_LOG_COLLECT_RESULT, data);
    }

    private Map<String, Object> configGet() {
        BodyReply reply = telemetryService.configGet();
        ThingModelActionSupport.requireSuccess(CONFIG_GET, reply);
        List<Map<String, Object>> modules = new ArrayList<>();
        if (reply.data() instanceof Map<?, ?> config) {
            config.forEach((name, value) -> modules.add(module(String.valueOf(name), value)));
        }
        return Map.of("modules", modules);
    }

    private Map<String, Object> configSet(Map<String, Object> input) {
        if (!(input.get("modules") instanceof List<?> modules) || modules.isEmpty()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_REQUEST, "modules 必填且不能为空");
        }
        Map<String, Object> merged = new LinkedHashMap<>();
        for (Object item : modules) {
            if (!(item instanceof Map<?, ?> module)) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_REQUEST, "modules[] 元素必须是对象");
            }
            String name = module.get("name") == null ? null : String.valueOf(module.get("name")).trim();
            Object configJson = module.get("config_json");
            if (name == null || name.isEmpty() || configJson == null) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_REQUEST, "modules[].name 与 config_json 必填");
            }
            JsonNode parsed;
            try {
                parsed = mapper.readTree(String.valueOf(configJson));
            } catch (Exception exception) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_CONFIG, "模块 " + name + " 的 config_json 不是合法 JSON");
            }
            if (parsed == null || !parsed.isObject()) {
                throw ThingModelProtocolException.rejected(ThingModelErrorCodes.INVALID_CONFIG, "模块 " + name + " 的 config_json 必须是 JSON 对象");
            }
            merged.put(name, mapper.convertValue(parsed, Object.class));
        }
        ThingModelActionSupport.requireSuccess(CONFIG_SET, telemetryService.configEdit(toJson(merged)));
        return Map.of();
    }

    private Map<String, Object> modeSet(Map<String, Object> input) {
        String mode = ThingModelActionSupport.text(input, "mode");
        try {
            bodyOps.switchMode(mode);
        } catch (IllegalStateException exception) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MODE_STATE_NOT_ALLOWED, exception.getMessage());
        }
        log.info("thing model mode.set accepted: mode={} part={}", mode, input.get("part"));
        return Map.of();
    }

    private Map<String, Object> poseQuery() {
        BodyReply reply = telemetryService.poseQuery();
        ThingModelActionSupport.requireSuccess(POSE_QUERY, reply);
        Map<String, Object> output = new LinkedHashMap<>();
        if (reply.data() instanceof Map<?, ?> data) {
            data.forEach((key, value) -> {
                String name = String.valueOf(key);
                if (POSE_KEYS.contains(name)) {
                    output.put(name, poseValues(value));
                }
            });
        }
        // 模型要求 agv_vector 恰好 3 个值，其余分组可为空
        if (output.get(AGV_VECTOR) instanceof List<?> agv && agv.size() != 3) {
            output.remove(AGV_VECTOR);
        }
        return output;
    }

    private static List<Double> poseValues(Object value) {
        List<Double> values = new ArrayList<>();
        if (value instanceof double[] array) {
            for (double item : array) {
                if (Double.isFinite(item)) {
                    values.add(item);
                }
            }
        } else if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Number number && Double.isFinite(number.doubleValue())) {
                    values.add(number.doubleValue());
                }
            }
        }
        return values.size() > MAX_POSE_VALUES ? values.subList(0, MAX_POSE_VALUES) : values;
    }

    private Map<String, Object> module(String name, Object value) {
        Map<String, Object> module = new LinkedHashMap<>();
        module.put("name", ThingModelActionSupport.truncate(name, 64));
        module.put("config_json", value instanceof String text ? text : toJson(value));
        return module;
    }

    private String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception exception) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.INTERNAL_ERROR, "配置序列化失败: " + exception.getMessage(), exception);
        }
    }
}
