package com.agv.navdeployer.rms.infrastructure.gateway;

import com.agv.navdeployer.rms.application.RmsMapService;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelErrorCodes;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.MapNameRequest;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.MapReplyData;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.RelocateRequest;
import com.agv.navdeployer.rms.infrastructure.protocol.thingmodel.ThingModelProtocolException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class ThingModelMapActions implements ThingModelActionHandler {

    private static final Logger log = LoggerFactory.getLogger(ThingModelMapActions.class);

    private static final String START = "mapping.start";
    private static final String STOP = "mapping.stop";
    private static final String STATUS = "mapping.status";
    private static final String LIST = "mapping.list";
    private static final String CURRENT = "mapping.current.get";
    private static final String CHANGE = "mapping.change";
    private static final String DELETE = "mapping.delete";
    private static final String IMPORT = "mapping.import";
    private static final String EXPORT = "mapping.export";
    private static final String RELOCATE = "agv.relocate";

    private static final int MAX_MAP_NAMES = 256;
    private static final int MAX_MAP_NAME_LENGTH = 512;

    private static final Set<String> ACTION_IDS = Set.of(
            START, STOP, STATUS, LIST, CURRENT, CHANGE, DELETE, IMPORT, EXPORT, RELOCATE);

    private final RmsMapService mapService;

    public ThingModelMapActions(RmsMapService mapService) {
        this.mapService = mapService;
    }

    @Override
    public Set<String> actionIds() {
        return ACTION_IDS;
    }

    @Override
    public Object invoke(String actionId, Map<String, Object> input) {
        return switch (actionId) {
            case START -> start(input);
            case STOP -> stop(input);
            case STATUS -> status();
            case LIST -> list();
            case CURRENT -> current();
            case CHANGE -> change(input);
            case DELETE -> delete(input);
            case IMPORT -> importMap(input);
            case EXPORT -> export(input);
            case RELOCATE -> relocate(input);
            default -> throw ThingModelProtocolException.rejected(ThingModelErrorCodes.ACTION_UNDEFINED, "action is not defined: " + actionId);
        };
    }

    private Map<String, Object> start(Map<String, Object> input) {
        if (mapService.isMapping()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MAP_STATE_NOT_ALLOWED, "已在建图中，请先 stop_mapping");
        }
        try {
            mapService.startMappingCore(ThingModelActionSupport.text(input, "map_name"));
            return Map.of();
        } catch (RmsMapService.MapActionException exception) {
            throw failure(exception);
        }
    }

    private Map<String, Object> stop(Map<String, Object> input) {
        try {
            String mapName = mapService.stopMappingCore(ThingModelActionSupport.text(input, "map_name"));
            log.info("thing model mapping.stop accepted: map_name={}", mapName);
            return Map.of();
        } catch (RmsMapService.MapActionException exception) {
            throw failure(exception);
        }
    }

    private Map<String, Object> status() {
        BodyReply reply = mapService.mappingStatus();
        return Map.of("work_mode", reply.status() == 1 ? "MAPPING" : "LOCATE");
    }

    private Map<String, Object> list() {
        BodyReply reply = mapService.listMaps();
        requireSuccess(LIST, reply, Map.of());
        List<String> names = reply.data() instanceof MapReplyData.MapNamesData data && data.mapNames() != null
                ? data.mapNames() : List.of();
        return Map.of("map_names", names.stream()
                .filter(Objects::nonNull)
                .map(name -> ThingModelActionSupport.truncate(name, MAX_MAP_NAME_LENGTH))
                .limit(MAX_MAP_NAMES)
                .toList());
    }

    private Map<String, Object> current() {
        String mapName = mapService.effectiveCurrentMapName();
        if (mapName == null || mapName.isBlank()) {
            throw ThingModelProtocolException.rejected(ThingModelErrorCodes.MAP_NOT_FOUND, "当前无激活地图");
        }
        return Map.of("map_name", ThingModelActionSupport.truncate(mapName, MAX_MAP_NAME_LENGTH));
    }

    private Map<String, Object> change(Map<String, Object> input) {
        try {
            mapService.changeMapAccepted(ThingModelActionSupport.text(input, "map_name"));
            return Map.of();
        } catch (RmsMapService.MapActionException exception) {
            throw failure(exception);
        }
    }

    private Map<String, Object> delete(Map<String, Object> input) {
        BodyReply reply = mapService.deleteMap(new MapNameRequest(ThingModelActionSupport.text(input, "map_name")));
        requireSuccess(DELETE, reply, Map.of(404, ThingModelErrorCodes.MAP_NOT_FOUND, 400, ThingModelErrorCodes.MAP_IN_USE));
        return Map.of();
    }

    private Map<String, Object> importMap(Map<String, Object> input) {
        try {
            RmsMapService.MapImportOutcome outcome =
                    mapService.importMapPackage(ThingModelActionSupport.text(input, "map_name"), ThingModelActionSupport.text(input, "map_url"));
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("map_id", String.valueOf(outcome.mapId()));
            output.put("map_name", outcome.mapName());
            output.put("robot_installed", outcome.robotInstalled());
            return output;
        } catch (RmsMapService.MapActionException exception) {
            throw failure(exception);
        }
    }

    private Map<String, Object> export(Map<String, Object> input) {
        try {
            RmsMapService.MapExportOutcome outcome = mapService.exportMapPackage(
                    ThingModelActionSupport.text(input, "map_name"), ThingModelActionSupport.text(input, "upload_url"), ThingModelActionSupport.text(input, "method"));
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("native_included", outcome.nativeIncluded());
            output.put("file_size", outcome.fileSize());
            return output;
        } catch (RmsMapService.MapActionException exception) {
            throw failure(exception);
        }
    }

    private Map<String, Object> relocate(Map<String, Object> input) {
        BodyReply reply = mapService.relocate(new RelocateRequest(
                ThingModelActionSupport.number(input, "x"), ThingModelActionSupport.number(input, "y"),
                ThingModelActionSupport.number(input, "theta")));
        requireSuccess(RELOCATE, reply, Map.of(400, ThingModelErrorCodes.INVALID_REQUEST,
                409, ThingModelErrorCodes.MODE_TASK_SUPERSEDED, 500, ThingModelErrorCodes.RELOCATE_FAILED,
                504, ThingModelErrorCodes.MODE_TASK_TIMEOUT));
        return Map.of();
    }

    private static ThingModelProtocolException failure(RmsMapService.MapActionException exception) {
        String code = codeOf(exception.reason());
        return exception.rejected()
                ? ThingModelProtocolException.rejected(code, exception.getMessage())
                : ThingModelProtocolException.failed(code, exception.getMessage(), exception);
    }

    private static String codeOf(RmsMapService.FailureReason reason) {
        return switch (reason) {
            case BAD_REQUEST -> ThingModelErrorCodes.INVALID_REQUEST;
            case URL_INVALID -> ThingModelErrorCodes.MAP_URL_INVALID;
            case NOT_FOUND -> ThingModelErrorCodes.MAP_NOT_FOUND;
            case NAME_MISSING -> ThingModelErrorCodes.MAP_NAME_MISSING;
            case NAME_INVALID -> ThingModelErrorCodes.MAP_NAME_INVALID;
            case NAME_CONFLICT -> ThingModelErrorCodes.MAP_NAME_CONFLICT;
            case ROBOT_MAP_CONFLICT -> ThingModelErrorCodes.MAP_ROBOT_MAP_CONFLICT;
            case SESSION_LOST -> ThingModelErrorCodes.MAP_SESSION_LOST;
            case STATE_NOT_ALLOWED -> ThingModelErrorCodes.MAP_STATE_NOT_ALLOWED;
            case ROBOT_REJECTED -> ThingModelErrorCodes.MAP_ROBOT_REJECTED;
            case ROBOT_COMMAND_FAILED -> ThingModelErrorCodes.MAP_ROBOT_COMMAND_FAILED;
            case DOWNLOAD_TIMEOUT -> ThingModelErrorCodes.MAP_DOWNLOAD_TIMEOUT;
            case DOWNLOAD_HTTP_ERROR -> ThingModelErrorCodes.MAP_DOWNLOAD_HTTP_ERROR;
            case DOWNLOAD_TOO_LARGE -> ThingModelErrorCodes.MAP_DOWNLOAD_TOO_LARGE;
            case DOWNLOAD_FAILED -> ThingModelErrorCodes.MAP_DOWNLOAD_FAILED;
            case PACKAGE_INVALID, PACKAGE_UNREADABLE -> ThingModelErrorCodes.MAP_PACKAGE_INVALID;
            case IMPORT_FAILED -> ThingModelErrorCodes.MAP_IMPORT_FAILED;
            case ROBOT_INSTALL_FAILED -> ThingModelErrorCodes.MAP_ROBOT_INSTALL_FAILED;
            case ROBOT_EXPORT_FAILED -> ThingModelErrorCodes.MAP_ROBOT_EXPORT_FAILED;
            case EXPORT_PACKAGE_FAILED -> ThingModelErrorCodes.MAP_EXPORT_PACKAGE_FAILED;
            case PACKAGE_TOO_LARGE -> ThingModelErrorCodes.MAP_PACKAGE_TOO_LARGE;
            case UPLOAD_FAILED -> ThingModelErrorCodes.MAP_UPLOAD_FAILED;
            case SUPERSEDED -> ThingModelErrorCodes.MODE_TASK_SUPERSEDED;
            case TIMEOUT -> ThingModelErrorCodes.MODE_TASK_TIMEOUT;
            case FAILED -> ThingModelErrorCodes.DEVICE_HANDLER_FAILED;
        };
    }

    private static void requireSuccess(String actionId, BodyReply reply, Map<Integer, String> codes) {
        if (reply.status() == 0) {
            return;
        }
        String message = reply.msg() == null || reply.msg().isBlank()
                ? actionId + " failed: status=" + reply.status() : reply.msg();
        String code = codes.getOrDefault(reply.status(), reply.status() >= 500
                ? ThingModelErrorCodes.DEVICE_HANDLER_FAILED : ThingModelErrorCodes.INVALID_REQUEST);
        if (reply.status() >= 500) {
            throw ThingModelProtocolException.failed(code, message, null);
        }
        throw ThingModelProtocolException.rejected(code, message);
    }
}
