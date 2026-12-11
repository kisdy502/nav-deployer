package com.agv.navdeployer.rms.application;

import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.application.dto.RmsTaskDTO;
import com.agv.navdeployer.rms.domain.RmsTaskRegistry;
import com.agv.navdeployer.rms.domain.RmsResultReporter;
import com.agv.navdeployer.rms.domain.RmsTemplateStore;
import com.agv.navdeployer.rms.domain.RmsTaskStatus;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.TaskCommandRequest;
import com.agv.navdeployer.task.application.ChargeService;
import com.agv.navdeployer.task.application.MapAlignmentGuard;
import com.agv.navdeployer.task.application.MoveTaskService;
import com.agv.navdeployer.task.application.RobotOperationalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * RMS 任务指令受理与生命周期编排。执行策略见 RmsTaskExecutor，机械臂质检序列见 RmsArmSequencer。
 */
@Component
public class RmsTaskService {

    private static final Logger log = LoggerFactory.getLogger(RmsTaskService.class);
    private static final int TEMPLATE_MAX_BYTES = 10 * 1024 * 1024;
    private static final int TEMPLATE_DOWNLOAD_TIMEOUT_SEC = 20;
    private static final java.net.http.HttpClient TEMPLATE_HTTP = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofSeconds(5))
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL)
            .build();

    private final RmsTaskRegistry registry;
    private final RmsResultReporter resultReporter;
    private final RobotStateView stateView;
    private final MoveTaskService moveTaskService;
    private final RmsProperties props;
    private final RobotOperationalService operationalService;
    private final MapAlignmentGuard mapAlignmentGuard;
    private final ChargeService chargeService;
    private final RmsTemplateGate templateGate;
    private final RmsTaskExecutor executor;
    private final RmsTemplateStore templateStore;

    public RmsTaskService(RmsTaskRegistry registry,
                          RmsResultReporter resultReporter,
                          RobotStateView stateView,
                          MoveTaskService moveTaskService,
                          RmsProperties props,
                          RobotOperationalService operationalService,
                          MapAlignmentGuard mapAlignmentGuard,
                          ChargeService chargeService,
                          RmsTemplateGate templateGate,
                          RmsTaskExecutor executor,
                          RmsTemplateStore templateStore) {
        this.registry = registry;
        this.resultReporter = resultReporter;
        this.stateView = stateView;
        this.moveTaskService = moveTaskService;
        this.props = props;
        this.operationalService = operationalService;
        this.mapAlignmentGuard = mapAlignmentGuard;
        this.chargeService = chargeService;
        this.templateGate = templateGate;
        this.executor = executor;
        this.templateStore = templateStore;
    }

    private BodyReply mapGate() {
        if (mapAlignmentGuard == null) {
            return null;
        }
        try {
            mapAlignmentGuard.requireAligned();
            return null;
        } catch (IllegalStateException exception) {
            log.warn("rms task rejected by map alignment gate: {}", exception.getMessage());
            return BodyReply.failure(409, exception.getMessage());
        }
    }

    private BodyReply armGate(RmsTask task) {
        if (task.isArmGateExempt()) {
            return null;
        }
        if (executor.armMovementAllowed()) {
            return null;
        }
        String msg = "ARM_NOT_HOMED: arm_state=" + executor.armState()
                + "，机械臂未归位，拒绝移动任务（请先收臂归位后重试）";
        log.warn("rms task {} rejected by arm gate: {}", task.taskId(), msg);
        return BodyReply.failure(409, msg);
    }

    public BodyReply statusQuery() {
        return BodyReply.success("success", stateView.bodyStatusData());
    }

    public BodyReply configQuery() {
        RmsProperties.Robot robot = props.getRobot();
        return BodyReply.success("success", Map.of(
                "robot_code", robot.getRobotCode(),
                "robot_type", robot.getRobotType(),
                "capabilities", robot.getCapabilities()
        ));
    }

    public BodyReply templateQuery() {
        return BodyReply.success("success", allTemplates());
    }

    public BodyReply addTemplate(TaskCommandRequest request) {
        String code = request.templateCode() != null ? request.templateCode()
                : request.parameterText("template_code");
        if (code == null || code.isBlank()) {
            return BodyReply.failure(400, "template_code must not be blank");
        }
        String type = firstNonBlank(request.taskTemplateType(),
                request.parameterText("template_type"),
                request.parameterText("task_template_type"));
        String content = firstNonBlank(request.parameterText("template_content"),
                request.parameterText("content"),
                request.parameterText("template"),
                request.parameterText("xml"));
        RmsTemplateStore.Template saved = templateStore.save(code,
                firstNonBlank(request.templateId(), request.parameterText("template_id")),
                type,
                firstNonBlank(request.parameterText("template_description"), ""),
                content);
        log.info("RMS task_template/add: code={} type={} persisted", saved.code(), saved.type());
        return BodyReply.success("template add success", Map.of("template_code", code));
    }

    public BodyReply deleteTemplate(String templateCode) {
        if (templateCode == null || templateCode.isBlank()) {
            return BodyReply.failure(400, "template_code must not be blank");
        }
        boolean removed = templateStore.delete(templateCode);
        log.info("RMS task_template/delete: code={} removed={}", templateCode, removed);
        return BodyReply.success("template delete " + (removed ? "success" : "not found"),
                Map.of("template_code", templateCode));
    }

    public java.util.Optional<RmsTemplateStore.Template> findTemplate(String templateId, String templateCode) {
        String wantedId = firstNonBlank(templateId);
        String wantedCode = firstNonBlank(templateCode);
        return templateCatalog(null).stream()
                .filter(template -> (wantedId != null && wantedId.equals(template.templateId()))
                        || (wantedCode != null && wantedCode.equals(template.code())))
                .findFirst();
    }

    public RmsTemplateStore.Template addTemplateFromUrl(String templateId, String templateCode, String fileUrl,
                                                        String description, List<String> captureFilesUrl) {
        String content = downloadTemplate(fileUrl);
        templateStore.removeByTemplateId(templateId);
        RmsTemplateStore.Template saved = templateStore.save(templateCode, templateId, null, description, content, captureFilesUrl);
        log.info("RMS task_template/add: id={} code={} persisted from url", templateId, templateCode);
        return saved;
    }

    public static final class TemplateDownloadException extends IllegalStateException {

        public enum Reason {HTTP_ERROR, TIMEOUT, TOO_LARGE, FAILED}

        private final Reason reason;

        public TemplateDownloadException(Reason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    private String downloadTemplate(String fileUrl) {
        java.net.http.HttpResponse<java.io.InputStream> response;
        try {
            var request = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(fileUrl))
                    .timeout(java.time.Duration.ofSeconds(TEMPLATE_DOWNLOAD_TIMEOUT_SEC))
                    .GET()
                    .build();
            response = TEMPLATE_HTTP.send(request, java.net.http.HttpResponse.BodyHandlers.ofInputStream());
        } catch (java.net.http.HttpTimeoutException exception) {
            throw new TemplateDownloadException(TemplateDownloadException.Reason.TIMEOUT, "模板下载超时", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new TemplateDownloadException(TemplateDownloadException.Reason.FAILED, "模板下载被中断", exception);
        } catch (java.io.IOException | RuntimeException exception) {
            throw new TemplateDownloadException(TemplateDownloadException.Reason.FAILED,
                    "模板下载失败: " + exception.getMessage(), exception);
        }
        try (var body = response.body()) {
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new TemplateDownloadException(TemplateDownloadException.Reason.HTTP_ERROR,
                        "模板下载返回 HTTP " + response.statusCode(), null);
            }
            byte[] bytes = body.readNBytes(TEMPLATE_MAX_BYTES + 1);
            if (bytes.length == 0 || bytes.length > TEMPLATE_MAX_BYTES) {
                throw new TemplateDownloadException(TemplateDownloadException.Reason.TOO_LARGE,
                        "模板文件大小无效: " + bytes.length + " bytes", null);
            }
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException exception) {
            throw new TemplateDownloadException(TemplateDownloadException.Reason.FAILED,
                    "模板下载失败: " + exception.getMessage(), exception);
        }
    }

    public List<RmsTemplateStore.Template> templateCatalog(String templateId) {
        // 内置清单与模板库里各有一条 charge，按 template_id 去重，先出现的为准
        Map<String, RmsTemplateStore.Template> unique = new java.util.LinkedHashMap<>();
        for (Map<String, String> builtin : builtinTemplates()) {
            unique.putIfAbsent(builtin.get("templates_id"), new RmsTemplateStore.Template(
                    builtin.get("template_code"), builtin.get("templates_id"), builtin.get("template_type"),
                    builtin.get("template_description"), "", null, List.of()));
        }
        for (RmsTemplateStore.Template template : templateStore.list()) {
            unique.putIfAbsent(template.templateId(), template);
        }
        if (templateId == null || templateId.isBlank()) {
            return new java.util.ArrayList<>(unique.values());
        }
        String wanted = templateId.trim();
        return unique.values().stream().filter(template -> wanted.equals(template.templateId())).toList();
    }

    public boolean deleteTemplateById(String templateId) {
        return templateStore.deleteByTemplateId(templateId).isPresent();
    }

    private List<Map<String, String>> allTemplates() {
        List<Map<String, String>> all = new java.util.ArrayList<>(builtinTemplates());
        templateStore.list().forEach(template -> all.add(new java.util.LinkedHashMap<>(Map.of(
                "templates_id", template.templateId(),
                "template_code", template.code(),
                "template_type", template.type() == null ? "" : template.type(),
                "template_description", template.description() == null ? "" : template.description(),
                "template_add_time", template.addedAt() == null ? "" : template.addedAt()))));
        return all;
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (candidate != null && !candidate.isBlank()) {
                return candidate;
            }
        }
        return null;
    }

    private List<Map<String, String>> builtinTemplates() {
        return List.of(
                template("rmf_navigate", "navigate"),
                template("quality_inspection", "action"),
                template("fetch_cable", "action"),
                template("charge", "action"),
                template("replace_battery", "action"),
                template("return_home", "action"),
                template("pause_task", "action"),
                template("resume_task", "action"));
    }

    private static Map<String, String> template(String code, String type) {
        return Map.of("templates_id", code, "template_code", code,
                "template_type", type, "template_description", code);
    }

    public BodyReply addTask(TaskCommandRequest request) {
        if (request.taskId() == null || request.taskId().isBlank()) {
            return BodyReply.failure(400, "task_id must not be blank");
        }
        RmsTask existing = registry.find(request.taskId()).orElse(null);
        if (existing != null && !existing.status().terminal()) {
            return BodyReply.failure(409, "task_id in flight (status="
                    + existing.status().wireName() + "), stop first");
        }
        RmsTask task = new RmsTask(request);
        registry.put(task);
        logRmsCommand("task/add", task);
        return BodyReply.success("task add success", task.toInfoReport());
    }

    public BodyReply startTask(TaskCommandRequest request) {
        if (request.taskId() == null || request.taskId().isBlank()) {
            return BodyReply.failure(400, "task_id must not be blank");
        }
        if (operationalService.isDecommissioned()) {
            log.warn("rms task {} rejected: robot decommissioned ({})", request.taskId(), operationalService.getReason());
            return BodyReply.failure(503,
                    "robot is decommissioned (" + operationalService.getReason() + "), not accepting tasks");
        }
        RmsTask task = registry.find(request.taskId()).orElse(null);
        if (task == null || task.status().terminal()) {
            if (task != null) {
                log.info("rms task {} reused for next stage: old={} new template={} type={}",
                        task.taskId(), task.status().wireName(),
                        request.taskTemplateType(), request.taskType());
            }
            task = new RmsTask(request);
            registry.put(task);
        }
        if (registry.busyExcept(task.taskId())) {
            return BodyReply.failure(409, "robot busy: 已有在途任务 "
                    + registry.activeTask().taskId() + "，请先 stop/pause");
        }
        if (task.status() == RmsTaskStatus.RUNNING) {
            return BodyReply.failure(409, "task already running");
        }
        BodyReply mapRejected = mapGate();
        if (mapRejected != null) {
            return mapRejected;
        }
        BodyReply armRejected = armGate(task);
        if (armRejected != null) {
            return armRejected;
        }
        if (templateGate.templateMissing(task)) {
            log.warn("rms task {} failed: template not downloaded (type={}, code={})",
                    task.taskId(), task.taskTemplateType(), task.templateCode());
            executor.fail(task, RmsTaskStatus.FAILED, templateGate.templateMissingMessage(task));
            return BodyReply.failure(2, templateGate.templateMissingMessage(task));
        }
        logRmsCommand("task/start", task);
        registry.transition(task.taskId(), RmsTaskStatus.RUNNING);
        resultReporter.notifyStateChanged(task);
        final String startedTaskId = task.taskId();
        executor.execute(startedTaskId);
        return BodyReply.success("started", task.toInfoReport());
    }

    public BodyReply pauseTask(String taskId) {
        RmsTask task = registry.find(taskId).orElse(null);
        if (task == null) {
            return BodyReply.failure(404, "task not found: " + taskId);
        }
        if (task.status() != RmsTaskStatus.RUNNING) {
            return BodyReply.failure(409, "task not running (status=" + task.status().wireName() + ")");
        }
        logRmsCommand("task/pause", task);
        registry.transition(taskId, RmsTaskStatus.PAUSED);
        resultReporter.notifyStateChanged(task);
        pauseInternalTask(task);
        return BodyReply.success("paused", task.toInfoReport());
    }

    /** 真暂停：穿透到内部任务暂停（move 中断当前段就地停 / charge 断充），机械臂序列由 dwell 状态检查自动挂起 */
    private void pauseInternalTask(RmsTask task) {
        Long moveTaskId = task.internalMoveTaskId();
        if (moveTaskId != null) {
            try {
                moveTaskService.pause(moveTaskId);
            } catch (Exception exception) {
                log.warn("pause internal move task {} for rms task {}: {}",
                        moveTaskId, task.taskId(), exception.getMessage());
            }
        }
        Long chargeTaskId = task.internalChargeTaskId();
        if (chargeTaskId != null) {
            try {
                chargeService.pause("rms task pause: " + task.taskId());
            } catch (Exception exception) {
                log.warn("pause internal charge task {} for rms task {}: {}",
                        chargeTaskId, task.taskId(), exception.getMessage());
            }
        }
    }

    public BodyReply resumeTask(String taskId) {
        RmsTask task = registry.find(taskId).orElse(null);
        if (task == null) {
            return BodyReply.failure(404, "task not found: " + taskId);
        }
        if (task.status() != RmsTaskStatus.PAUSED) {
            return BodyReply.failure(409, "task not paused (status=" + task.status().wireName() + ")");
        }
        BodyReply mapRejected = mapGate();
        if (mapRejected != null) {
            return mapRejected;
        }
        BodyReply armRejected = armGate(task);
        if (armRejected != null) {
            return armRejected;
        }
        logRmsCommand("task/resume", task);
        registry.transition(taskId, RmsTaskStatus.RUNNING);
        resultReporter.notifyStateChanged(task);
        try {
            resumeInternalTask(task);
        } catch (Exception exception) {
            task.setMessage("恢复失败: " + exception.getMessage());
            registry.transition(taskId, RmsTaskStatus.FAILED);
            resultReporter.report(registry.find(taskId).orElse(task));
            return BodyReply.failure(500, "resume failed: " + exception.getMessage());
        }
        return BodyReply.success("resumed", task.toInfoReport());
    }

    /**
     * 真恢复：内部任务在（move 从当前位置重规划续走 / charge 重新合闸），无内部任务的
     * （纯机械臂/动作序列）重跑执行链（序列幂等：展开/收拢从头执行，已到位相位很快跳过）。
     */
    private void resumeInternalTask(RmsTask task) {
        Long moveTaskId = task.internalMoveTaskId();
        if (moveTaskId != null) {
            try {
                moveTaskService.resume(moveTaskId);
                return;
            } catch (Exception exception) {
                log.warn("resume internal move task {} for rms task {}: {}",
                        moveTaskId, task.taskId(), exception.getMessage());
                throw exception instanceof RuntimeException runtimeException
                        ? runtimeException : new IllegalStateException(exception);
            }
        }
        Long chargeTaskId = task.internalChargeTaskId();
        if (chargeTaskId != null) {
            try {
                chargeService.resume();
                return;
            } catch (Exception exception) {
                log.warn("resume internal charge task {} for rms task {}: {}",
                        chargeTaskId, task.taskId(), exception.getMessage());
                throw exception instanceof RuntimeException runtimeException
                        ? runtimeException : new IllegalStateException(exception);
            }
        }
        executor.execute(task.taskId());
    }

    public BodyReply stopTask(String taskId) {
        RmsTask task = registry.find(taskId).orElse(null);
        if (task == null) {
            return BodyReply.failure(404, "task not found: " + taskId);
        }
        if (task.status().terminal()) {
            return BodyReply.failure(409, "task already " + task.status().wireName());
        }
        logRmsCommand("task/stop", task);
        registry.transition(taskId, RmsTaskStatus.CANCELED);
        task.setMessage("task cancelled");
        registry.save(task);
        cancelInternalMove(task);
        resultReporter.report(task);
        return BodyReply.success("stopped", task.toInfoReport());
    }

    public RmsTaskDTO activeTaskView() {
        RmsTask active = registry.activeTask();
        return active == null ? null : RmsTaskDTO.from(active);
    }

    public List<RmsTaskDTO> listTasks(int limit) {
        return registry.history(limit).stream()
                .map(record -> new RmsTaskDTO(
                        record.getTaskId(), record.getActionId(), record.getTaskType(),
                        record.getTaskTemplateType(), record.getTemplateCode(), record.getTemplateId(),
                        parseParameters(record.getParameters()), record.getStatus(),
                        RmsTaskStatus.fromWire(record.getStatus()).actionStatusCode(),
                        record.getMessage(), record.getDestX(), record.getDestY(), record.getDestYaw(),
                        record.getTargetLabel(),
                        record.getInternalMoveTaskId(), record.getInternalChargeTaskId(),
                        record.getCreatedAt(), record.getStartedAt(), record.getFinishedAt()))
                .toList();
    }

    public synchronized List<RmsTaskDTO> resetInFlight(String reason) {
        List<RmsTask> inFlight = registry.all().stream()
                .filter(task -> !task.status().terminal())
                .toList();
        for (RmsTask task : inFlight) {
            log.warn("rms task {} manual reset from ops page: status={} reason={}",
                    task.taskId(), task.status(), reason);
            cancelInternalMove(task);
            task.setMessage(reason);
            registry.transition(task.taskId(), RmsTaskStatus.CANCELED);
            try {
                resultReporter.report(task);
            } catch (Exception exception) {
                log.warn("rms task {} reset result_report failed: {}", task.taskId(), exception.getMessage());
            }
        }
        return inFlight.stream().map(RmsTaskDTO::from).toList();
    }

    private Map<String, Object> parseParameters(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {
                    });
        } catch (Exception exception) {
            return Map.of();
        }
    }

    public BodyReply taskStatus(String taskId) {
        RmsTask task = registry.find(taskId).orElse(null);
        if (task == null) {
            return BodyReply.failure(404, "task not found: " + taskId);
        }
        return BodyReply.success("success", task.toInfoReport());
    }

    public java.util.Optional<String> templateMissingMessage(String taskId) {
        return registry.find(taskId).filter(templateGate::templateMissing).map(templateGate::templateMissingMessage);
    }

    public BodyReply deleteTask(String taskId) {
        RmsTask task = registry.find(taskId).orElse(null);
        if (task == null) {
            return BodyReply.success("task deleted", Map.of("task_id", taskId == null ? "" : taskId));
        }
        if (task.status() == RmsTaskStatus.RUNNING || task.status() == RmsTaskStatus.PAUSED) {
            return BodyReply.failure(409, "task in flight, stop first");
        }
        registry.remove(taskId);
        return BodyReply.success("task deleted", task.toInfoReport());
    }

    private void cancelInternalMove(RmsTask task) {
        Long moveTaskId = task.internalMoveTaskId();
        if (moveTaskId != null) {
            try {
                moveTaskService.cancel(moveTaskId);
            } catch (Exception exception) {
                log.debug("cancel internal move task {} for rms task {}: {}",
                        moveTaskId, task.taskId(), exception.getMessage());
            }
        }
        Long chargeTaskId = task.internalChargeTaskId();
        if (chargeTaskId != null) {
            try {
                chargeService.cancel("rms task pause/stop: " + task.taskId());
            } catch (Exception exception) {
                log.debug("cancel internal charge task {} for rms task {}: {}",
                        chargeTaskId, task.taskId(), exception.getMessage());
            }
        }
    }

    private void logRmsCommand(String command, RmsTask task) {
        log.info("RMS 指令 {} task_id={} action_id={} template={} type={} parameters={}",
                command, task.taskId(), task.actionId(),
                task.taskTemplateType(), task.taskType(), task.parameters());
    }
}
