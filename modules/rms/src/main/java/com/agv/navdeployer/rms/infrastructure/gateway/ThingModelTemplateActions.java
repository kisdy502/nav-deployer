package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.application.RmsTaskService;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelErrorCodes;
import com.agv.navdeployer.rms.domain.RmsTemplateStore;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelProtocolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class ThingModelTemplateActions implements ThingModelActionHandler {

    private static final Logger log = LoggerFactory.getLogger(ThingModelTemplateActions.class);

    private static final String ADD = "task_template.add";
    private static final String LIST = "task_template.list";
    private static final String DELETE = "task_template.delete";
    private static final int MAX_TEMPLATES = 512;

    private static final Set<String> ACTION_IDS = Set.of(ADD, LIST, DELETE);

    private final RmsTaskService taskService;

    public ThingModelTemplateActions(RmsTaskService taskService) {
        this.taskService = taskService;
    }

    @Override
    public Set<String> actionIds() {
        return ACTION_IDS;
    }

    @Override
    public Object invoke(String actionId, Map<String, Object> input) {
        return switch (actionId) {
            case ADD -> add(input);
            case LIST -> list(input);
            case DELETE -> delete(input);
            default -> throw ThingModelProtocolException.rejected(ThingModelErrorCodes.ACTION_UNDEFINED, "action is not defined: " + actionId);
        };
    }

    private Map<String, Object> add(Map<String, Object> input) {
        String templateId = ThingModelActionSupport.text(input, "template_id");
        String templateCode = ThingModelActionSupport.text(input, "template_code");
        if (taskService.findTemplate(templateId, templateCode).isPresent()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.TEMPLATE_ALREADY_EXISTS, "模板已存在: " + templateCode);
        }
        List<String> captureFilesUrl = input.get("capture_files_url") instanceof List<?> urls
                ? urls.stream().filter(Objects::nonNull).map(String::valueOf).toList() : List.of();
        try {
            RmsTemplateStore.Template saved = taskService.addTemplateFromUrl(templateId, templateCode,
                    ThingModelActionSupport.text(input, "template_file_url"),
                    ThingModelActionSupport.text(input, "template_description"), captureFilesUrl);
            log.info("thing model task_template.add accepted: template_id={} template_code={} captureFiles={}",
                    saved.templateId(), saved.code(), captureFilesUrl.size());
            return Map.of();
        } catch (RmsTaskService.TemplateDownloadException exception) {
            String code = switch (exception.reason()) {
                case HTTP_ERROR -> ThingModelErrorCodes.TEMPLATE_DOWNLOAD_HTTP_ERROR;
                case TIMEOUT -> ThingModelErrorCodes.TEMPLATE_DOWNLOAD_TIMEOUT;
                case TOO_LARGE -> ThingModelErrorCodes.TEMPLATE_DOWNLOAD_TOO_LARGE;
                case FAILED -> ThingModelErrorCodes.TEMPLATE_DOWNLOAD_FAILED;
            };
            throw ThingModelProtocolException.failed(code, exception.getMessage(), exception);
        } catch (RuntimeException exception) {
            throw ThingModelProtocolException.failed(ThingModelErrorCodes.TEMPLATE_SAVE_FAILED,
                    "模板保存失败: " + exception.getMessage(), exception);
        }
    }

    private Map<String, Object> list(Map<String, Object> input) {
        List<Map<String, Object>> templates = new ArrayList<>();
        for (RmsTemplateStore.Template template
                : taskService.templateCatalog(ThingModelActionSupport.text(input, "template_id"))) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("template_id", ThingModelActionSupport.truncate(orEmpty(template.templateId()), 128));
            item.put("template_code", ThingModelActionSupport.truncate(orEmpty(template.code()), 128));
            // RMS 下发的模板不带类型，只有内置模板有，空值不返回
            if (notBlank(template.type())) {
                item.put("template_type", ThingModelActionSupport.truncate(template.type(), 64));
            }
            if (notBlank(template.description())) {
                item.put("template_description", ThingModelActionSupport.truncate(template.description(), 512));
            }
            if (notBlank(template.addedAt())) {
                item.put("template_add_time", ThingModelActionSupport.truncate(template.addedAt(), 64));
            }
            templates.add(item);
        }
        return Map.of("templates", templates.size() > MAX_TEMPLATES ? templates.subList(0, MAX_TEMPLATES) : templates);
    }

    private Map<String, Object> delete(Map<String, Object> input) {
        String templateId = ThingModelActionSupport.text(input, "template_id");
        if (!taskService.deleteTemplateById(templateId)) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.TEMPLATE_NOT_FOUND, "模板不存在或为内置模板: " + templateId);
        }
        return Map.of();
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String orEmpty(String value) {
        return value == null ? "" : value;
    }
}
