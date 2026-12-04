package com.agv.navdeployer.rms.application;

import com.agv.navdeployer.map.application.MapMetaService;
import com.agv.navdeployer.map.application.MapPackageService;
import com.agv.navdeployer.map.application.dto.MapV2DTO;
import com.agv.navdeployer.map.domain.MapMeta;
import com.agv.navdeployer.rms.domain.RmsMapState;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.MapNameRequest;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.MapReplyData;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.RelocateRequest;
import com.agv.navdeployer.robot.domain.SimAgvTelemetry;
import com.agv.navdeployer.robot.infrastructure.NativeMapClient;
import com.agv.navdeployer.task.application.MapModeTaskService;
import com.agv.navdeployer.task.application.dto.MapModeTaskDTO;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.List;
import java.util.Map;

public class RmsMapService {

    private static final Logger log = LoggerFactory.getLogger(RmsMapService.class);

    private static final String MODE_MAPPING = "MAPPING";
    private static final String SWITCH_MAP_TASK = "SWITCH_MAP";
    private static final int MAX_MAP_NAME_LENGTH = 512;
    private static final int MAX_URL_LENGTH = 2048;
    private static final int MAX_DOWNLOAD_BYTES = 160 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final String LEGACY_IMPORT_FAILURE = "地图导入失败，请检查包格式或同名地图";
    private static final String LEGACY_DOWNLOAD_FAILURE = "地图 ZIP 下载失败，请检查地址、有效期和包大小";

    private static final long STALE_GRACE_MS = 5_000L;

    private final MapModeTaskService mapTaskService;
    private final SimAgvTelemetry telemetry;
    private final RmsMapState mapState;
    private final MapMetaService mapMetaService;
    private final MapPackageService mapPackageService;
    private final NativeMapClient nativeMaps;
    private final Map<String, String> rmsNameByRobotMap = new java.util.concurrent.ConcurrentHashMap<>();

    public RmsMapService(MapModeTaskService mapTaskService,
                         SimAgvTelemetry telemetry,
                         RmsMapState mapState,
                         MapMetaService mapMetaService,
                         MapPackageService mapPackageService,
                         NativeMapClient nativeMaps) {
        this.mapTaskService = mapTaskService;
        this.telemetry = telemetry;
        this.mapState = mapState;
        this.mapMetaService = mapMetaService;
        this.mapPackageService = mapPackageService;
        this.nativeMaps = nativeMaps;
    }

    public record MapImportOutcome(Long mapId, String mapName, boolean robotInstalled) {
    }

    public record MapExportOutcome(boolean nativeIncluded, long fileSize) {
    }

    // rejection=true 的原因回 status=2（请求未执行），其余回 status=1（执行失败）
    public enum FailureReason {
        BAD_REQUEST(true), URL_INVALID(true), NOT_FOUND(true), NAME_MISSING(true), NAME_INVALID(true), NAME_CONFLICT(true),
        ROBOT_MAP_CONFLICT(true), SESSION_LOST(true), STATE_NOT_ALLOWED(true), ROBOT_REJECTED(true), SUPERSEDED(true),
        DOWNLOAD_TIMEOUT(false), DOWNLOAD_HTTP_ERROR(false), DOWNLOAD_TOO_LARGE(false), DOWNLOAD_FAILED(false),
        PACKAGE_INVALID(false), PACKAGE_UNREADABLE(false), IMPORT_FAILED(false), ROBOT_INSTALL_FAILED(false),
        ROBOT_EXPORT_FAILED(false), EXPORT_PACKAGE_FAILED(false), PACKAGE_TOO_LARGE(false), UPLOAD_FAILED(false),
        ROBOT_COMMAND_FAILED(false), TIMEOUT(false), FAILED(false);

        private final boolean rejection;

        FailureReason(boolean rejection) {
            this.rejection = rejection;
        }

        public boolean rejection() {
            return rejection;
        }
    }

    public static final class MapActionException extends RuntimeException {

        private final FailureReason reason;
        private final int legacyStatus;
        private final String legacyMessage;

        public MapActionException(FailureReason reason, int legacyStatus, String message, Throwable cause) {
            this(reason, legacyStatus, message, message, cause);
        }

        public MapActionException(FailureReason reason, int legacyStatus,
                                  String legacyMessage, String detail, Throwable cause) {
            super(detail == null ? legacyMessage : detail, cause);
            this.reason = reason;
            this.legacyStatus = legacyStatus;
            this.legacyMessage = legacyMessage;
        }

        public FailureReason reason() {
            return reason;
        }

        public boolean rejected() {
            return reason.rejection();
        }

        public int legacyStatus() {
            return legacyStatus;
        }

        public String legacyMessage() {
            return legacyMessage;
        }
    }

    public BodyReply startMapping(MapNameRequest request) {
        try {
            startMappingCore(request == null ? null : request.mapName());
            return BodyReply.success("start mapping accepted", null);
        } catch (MapActionException exception) {
            return BodyReply.failure(exception.legacyStatus(), exception.legacyMessage());
        }
    }

    public void startMappingCore(String mapName) {
        try {
            mapTaskService.startMapping();
        } catch (RuntimeException exception) {
            throw mapTaskFailure("start mapping failed", exception);
        }
        mapState.setPendingMapName(mapName);
        log.info("RMS start_mapping accepted, pendingMapName={}", mapName);
    }

    public BodyReply stopMapping(MapNameRequest request) {
        try {
            String mapName = stopMappingCore(request == null ? null : request.mapName());
            return BodyReply.success("save map accepted: " + mapName, null);
        } catch (MapActionException exception) {
            return BodyReply.failure(exception.legacyStatus(), exception.legacyMessage());
        }
    }

    public String stopMappingCore(String requested) {
        if (cleanupStalePending()) {
            throw new MapActionException(FailureReason.SESSION_LOST, 409,
                    "建图会话已不存在（机器人可能已重启或建图被终止），暂存地图名已清理，请重新 start_mapping", null);
        }
        String mapName = requested != null ? requested : mapState.getPendingMapName();
        if (mapName == null) {
            throw new MapActionException(FailureReason.NAME_MISSING, 400,
                    "缺少地图名：stop_mapping 未携带且 start_mapping 未预置 map_name", null);
        }
        try {
            mapTaskService.saveMap(mapName);
        } catch (RuntimeException exception) {
            throw mapTaskFailure("save map failed", exception);
        }
        mapState.clearPendingMapName();
        log.info("RMS stop_mapping accepted, mapName={}", mapName);
        return mapName;
    }

    public boolean isMapping() {
        return MODE_MAPPING.equals(currentMode());
    }

    public BodyReply mappingStatus() {
        cleanupStalePending();
        boolean mapping = isMapping();
        return new BodyReply(mapping ? 1 : 0,
                mapping ? "is mapping" : "no mapping",
                System.currentTimeMillis(),
                new MapReplyData.WorkModeData(mapping ? 1 : 0));
    }

    public BodyReply listMaps() {
        try {
            List<String> mapNames = mapTaskService.listRobotMaps();
            return BodyReply.success("ok", new MapReplyData.MapNamesData(mapNames));
        } catch (Exception exception) {
            return failure("list maps failed", exception);
        }
    }

    public BodyReply changeMap(MapNameRequest request) {
        String mapName = request == null ? null : request.mapName();
        if (mapName == null) {
            return BodyReply.failure(400, "缺少地图名：mapping/change 未携带 map_name");
        }
        try {
            var v2Map = mapMetaService.findByUploadName(mapName);
            if (v2Map == null || v2Map.getRobotMapName() == null) {
                return BodyReply.failure(404, "找不到可切换的机器人地图: " + mapName);
            }
            com.agv.navdeployer.task.application.dto.MapModeTaskDTO task =
                    mapTaskService.switchNativeMap(v2Map.getMapName(), v2Map.getRobotMapName());
            BodyReply finalReply = awaitMapTaskTerminal(task.id(), 100_000L, "change map");
            if (finalReply.status() == 0 && v2Map != null && v2Map.getRobotMapName() != null
                    && !com.agv.navdeployer.map.domain.MapMeta.STATUS_PUBLISHED.equals(v2Map.getStatus())) {
                mapMetaService.publish(v2Map.getId(), "RMS");
            }
            log.info("RMS mapping/change 终态回包: map={} taskId={} status={} msg={}",
                    mapName, task.id(), finalReply.status(), finalReply.msg());
            return finalReply;
        } catch (Exception exception) {
            return failure("change map failed", exception);
        }
    }

    public void changeMapAccepted(String mapName) {
        if (mapName == null || mapName.isBlank()) {
            throw new MapActionException(FailureReason.BAD_REQUEST, 400, "缺少地图名：mapping/change 未携带 map_name", null);
        }
        MapMeta v2Map = mapMetaService.findByUploadName(mapName);
        if (v2Map == null || v2Map.getRobotMapName() == null) {
            throw new MapActionException(FailureReason.NOT_FOUND, 404, "找不到可切换的机器人地图: " + mapName, null);
        }
        try {
            mapTaskService.switchV2Map(v2Map.getId(), v2Map.getRobotMapName());
        } catch (RuntimeException exception) {
            throw mapTaskFailure("change map failed", exception);
        }
        log.info("RMS mapping/change accepted: map={} v2MapId={}", mapName, v2Map.getId());
    }

    public String effectiveCurrentMapName() {
        MapModeTaskDTO task = mapTaskService.currentTask();
        if (task != null && SWITCH_MAP_TASK.equals(task.type())
                && !"SUCCEEDED".equals(task.status()) && !"FAILED".equals(task.status())) {
            MapMeta published = mapMetaService.findPublished();
            if (published != null && published.getMapName() != null && !published.getMapName().isBlank()) {
                return published.getMapName();
            }
        }
        String robotMap = robotMapName();
        if (robotMap == null) {
            return null;
        }
        // 属性每秒上报都会取地图名，机器人地图名到上位机地图名的对应基本不变，查一次后缓存
        String cached = rmsNameByRobotMap.get(robotMap);
        if (cached != null) {
            return cached;
        }
        String resolved = robotMap;
        try {
            MapMeta meta = mapMetaService.findByUploadName(robotMap);
            if (meta != null && meta.getMapName() != null) {
                resolved = meta.getMapName();
            }
            rmsNameByRobotMap.put(robotMap, resolved);
        } catch (RuntimeException exception) {
            log.warn("resolve rms map name failed, fallback to robot map name: {} msg={}", robotMap, exception.getMessage());
        }
        return resolved;
    }

    private BodyReply awaitMapTaskTerminal(Long taskId, long timeoutMs, String action)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(500);
            var current = mapTaskService.currentTask();
            if (current == null || current.id() == null) {
                continue;
            }
            if (!current.id().equals(taskId)) {
                return BodyReply.failure(409, action + " 任务被其他模式任务取代: task="
                        + current.id() + " (" + current.type() + ")");
            }
            switch (current.status()) {
                case "SUCCEEDED" -> {
                    return BodyReply.success(
                            action + " ok" + (current.robotMapName() == null ? "" : ": " + current.robotMapName()),
                            null);
                }
                case "FAILED" -> {
                    return BodyReply.failure(500, action + " failed: "
                            + (current.errorMessage() == null ? "未知原因" : current.errorMessage()));
                }
                default -> {
                }
            }
        }
        return BodyReply.failure(504, action + " timeout: 任务未在时限内到达终态（机器人仍在执行或结论未送达）");
    }

    public BodyReply getCurrentMap() {
        String mapName = robotMapName();
        if (mapName == null) {
            return BodyReply.failure(404, "当前无激活地图");
        }
        return BodyReply.success("ok", new MapReplyData.MapNameData(mapName));
    }

    public BodyReply deleteMap(MapNameRequest request) {
        String mapName = request == null ? null : request.mapName();
        if (mapName == null) {
            return BodyReply.failure(400, "缺少地图名：mapping/delete 未携带 map_name");
        }
        try {
            var v2Map = mapMetaService.findByUploadName(mapName);
            if (v2Map == null) {
                return BodyReply.failure(404, "地图不存在: " + mapName);
            }
            try {
                mapMetaService.delete(v2Map.getId());
            } catch (IllegalStateException conflict) {
                return BodyReply.failure(400, conflict.getMessage());
            }
            log.info("RMS mapping/delete done, mapName={} mapId={}(v2)", mapName, v2Map.getId());
            return BodyReply.success("delete map accepted: " + mapName, null);
        } catch (Exception exception) {
            return failure("delete map failed", exception);
        }
    }

    public BodyReply relocate(RelocateRequest request) {
        if (request == null || request.incomplete()) {
            return BodyReply.failure(400, "重定位参数不完整：需要 x / y / theta");
        }
        try {
            com.agv.navdeployer.task.application.dto.MapModeTaskDTO task =
                    mapTaskService.relocalize(null, request.x(), request.y(), request.theta());
            BodyReply finalReply = awaitMapTaskTerminal(task.id(), 120_000L, "relocate");
            log.info("RMS relocate 终态回包: taskId={} status={} msg={}",
                    task.id(), finalReply.status(), finalReply.msg());
            return finalReply;
        } catch (Exception exception) {
            return failure("relocate failed", exception);
        }
    }

    public BodyReply modeSet() {
        return BodyReply.failure(501, "仿真机器人不支持模式切换");
    }

    public BodyReply modeGet() {
        return BodyReply.success("auto mode", new MapReplyData.ModeData("auto"));
    }

    public BodyReply exportMap(String rawPayload, ObjectMapper mapper) {
        String mapName;
        String uploadUrl;
        try {
            var root = mapper.readTree(rawPayload == null || rawPayload.isBlank() ? "{}" : rawPayload);
            mapName = text(root, "map_name");
            uploadUrl = text(root, "upload_url");
        } catch (Exception exception) {
            return BodyReply.failure(500, "map export failed: " + rootMessage(exception));
        }
        try {
            MapExportOutcome outcome = exportMapPackage(mapName, uploadUrl, "POST");
            return BodyReply.success("map exported: " + mapName, Map.of("native_included", outcome.nativeIncluded()));
        } catch (MapActionException exception) {
            return BodyReply.failure(exception.legacyStatus(), exception.legacyMessage());
        }
    }

    public MapExportOutcome exportMapPackage(String mapName, String uploadUrl, String method) {
        if (mapName == null || uploadUrl == null) {
            throw new MapActionException(FailureReason.BAD_REQUEST, 400, "map_name 和 upload_url 必填", null);
        }
        try {
            MapMeta v2Map = mapMetaService.findByUploadName(mapName);
            if (v2Map == null) {
                throw new MapActionException(FailureReason.NOT_FOUND, 404, "地图不存在: " + mapName, null);
            }
            byte[] nativePackage;
            try {
                nativePackage = nativeMaps.exportIfConfigured(v2Map.getMapName(), v2Map.getRobotMapName());
            } catch (RuntimeException exception) {
                throw exportFailure(FailureReason.ROBOT_EXPORT_FAILED, "原生地图导出失败", exception);
            }
            byte[] zip;
            try {
                zip = mapPackageService.exportZip(v2Map.getId(), nativePackage);
            } catch (RuntimeException exception) {
                throw exportFailure(FailureReason.EXPORT_PACKAGE_FAILED, "地图打包失败", exception);
            }
            if (nativePackage != null && zip.length > MAX_DOWNLOAD_BYTES) {
                throw new MapActionException(FailureReason.PACKAGE_TOO_LARGE, 413, "整机地图 ZIP 超过 160 MiB", null);
            }
            try {
                uploadZipToUrl(uploadUrl, v2Map.getMapName(), zip, method);
            } catch (Exception exception) {
                throw exportFailure(FailureReason.UPLOAD_FAILED, "地图包上传失败", exception);
            }
            log.info("RMS map export uploaded: map={} size={}bytes native={}",
                    mapName, zip.length, nativePackage != null);
            return new MapExportOutcome(nativePackage != null, zip.length);
        } catch (MapActionException exception) {
            throw exception;
        } catch (Exception exception) {
            throw exportFailure(FailureReason.FAILED, "map export failed", exception);
        }
    }

    private static MapActionException exportFailure(FailureReason reason, String detail, Throwable exception) {
        String root = rootMessage(exception);
        log.warn("RMS map export failed: reason={} {}", reason, root, exception);
        return new MapActionException(reason, 500, "map export failed: " + root, detail + ": " + root, exception);
    }

    /** 异常摘要：message 为 null 的异常（超时/TLS 等）回退异常类名，避免日志只剩 "null" */
    private static String rootMessage(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }

    private void uploadZipToUrl(String url, String mapName, byte[] body, String method) throws Exception {
        String boundary = "----NavDeployerBoundary" + System.currentTimeMillis();
        String prefix = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"map_name\"\r\n\r\n"
                + mapName + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"" + mapName + ".zip\"\r\n"
                + "Content-Type: application/zip\r\n\r\n";
        var multipart = java.net.http.HttpRequest.BodyPublishers.concat(
                java.net.http.HttpRequest.BodyPublishers.ofString(prefix),
                java.net.http.HttpRequest.BodyPublishers.ofByteArray(body),
                java.net.http.HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));

        var request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .method("PUT".equalsIgnoreCase(method) ? "PUT" : "POST", multipart)
                .timeout(java.time.Duration.ofSeconds(nativeMaps.enabled() ? 90 : 30))
                .build();
        var response = java.net.http.HttpClient.newHttpClient().send(
                request, java.net.http.HttpResponse.BodyHandlers.ofString());
        log.info("map export upload response: status={}\nbody={}", response.statusCode(), response.body());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException("HTTP " + response.statusCode() + ": " + response.body());
        }
    }

    public BodyReply downloadMap(String payload, ObjectMapper mapper) {
        String mapName;
        String mapUrl;
        try {
            var request = mapper.readTree(payload);
            if (request == null || !request.path("map_name").isTextual() || !request.path("map_url").isTextual()) {
                return BodyReply.failure(400, "map_name 和 map_url 必须为字符串");
            }
            mapName = text(request, "map_name");
            mapUrl = text(request, "map_url");
        } catch (IOException | IllegalArgumentException exception) {
            return BodyReply.failure(400, "地图下发请求格式无效");
        }
        try {
            MapImportOutcome outcome = importMapPackage(mapName, mapUrl);
            return BodyReply.success(outcome.robotInstalled() ? "map imported and installed" : "map imported on host",
                    Map.of("map_id", outcome.mapId(),
                            "map_name", outcome.mapName(),
                            "robot_installed", outcome.robotInstalled()));
        } catch (MapActionException exception) {
            return BodyReply.failure(exception.legacyStatus(), exception.legacyMessage());
        }
    }

    public MapImportOutcome importMapPackage(String mapName, String mapUrl) {
        if (mapName == null || mapUrl == null
                || mapName.length() > MAX_MAP_NAME_LENGTH || mapUrl.length() > MAX_URL_LENGTH) {
            throw new MapActionException(FailureReason.BAD_REQUEST, 400,
                    "map_name 和 map_url 必填且 map_name 最长 512 字符、map_url 最长 2048 字符", null);
        }
        URI uri;
        try {
            uri = URI.create(mapUrl);
        } catch (IllegalArgumentException exception) {
            throw new MapActionException(FailureReason.BAD_REQUEST, 400, "地图下发请求格式无效", exception);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new MapActionException(FailureReason.URL_INVALID, 400, "map_url 必须是有效的 HTTP(S) 下载地址", null);
        }
        if (mapMetaService.findByUploadName(mapName) != null) {
            throw new MapActionException(FailureReason.NAME_CONFLICT, 500, LEGACY_IMPORT_FAILURE,
                    "同名地图已存在: " + mapName, null);
        }
        byte[] zip;
        try {
            zip = fetchMapZip(uri);
        } catch (DownloadException exception) {
            throw downloadFailure(exception.reason(), exception.getMessage(), exception);
        } catch (IOException exception) {
            throw downloadFailure(FailureReason.DOWNLOAD_FAILED, rootMessage(exception), exception);
        }
        try {
            MapV2DTO imported = mapPackageService.importZip(zip, mapName, "RMS", nativeMaps::installMap);
            return new MapImportOutcome(imported.id(), mapName, imported.robotMapName() != null);
        } catch (NativeMapClient.TransferException exception) {
            if (exception.conflict()) {
                throw new MapActionException(FailureReason.ROBOT_MAP_CONFLICT, 409, exception.getMessage(), null, exception);
            }
            throw new MapActionException(FailureReason.ROBOT_INSTALL_FAILED, 502, exception.getMessage(), exception);
        } catch (IllegalArgumentException exception) {
            // 原生地图安装前的地图名校验也走 IllegalArgumentException，按文案和包格式错误分开
            String message = exception.getMessage();
            throw new MapActionException(message != null && message.contains("地图名格式无效")
                    ? FailureReason.NAME_INVALID : FailureReason.PACKAGE_INVALID, 422, message, exception);
        } catch (IllegalStateException exception) {
            String message = exception.getMessage();
            if (message != null && message.startsWith("地图名称已存在")) {
                throw new MapActionException(FailureReason.NAME_CONFLICT, 500, LEGACY_IMPORT_FAILURE,
                        "同名地图已存在: " + mapName, exception);
            }
            throw importFailure(message != null && message.startsWith("地图包导入失败")
                    ? FailureReason.PACKAGE_UNREADABLE : FailureReason.IMPORT_FAILED, message, exception);
        } catch (RuntimeException exception) {
            throw importFailure(FailureReason.IMPORT_FAILED, null, exception);
        }
    }

    private static MapActionException downloadFailure(FailureReason reason, String detail, Throwable exception) {
        log.warn("RMS map import download failed: reason={} {}", reason, detail);
        return new MapActionException(reason, 502, LEGACY_DOWNLOAD_FAILURE,
                "地图下载失败: " + detail, exception);
    }

    private static MapActionException importFailure(FailureReason reason, String detail, Throwable exception) {
        String root = detail == null ? rootMessage(exception) : detail;
        log.warn("RMS map import failed: reason={} {}", reason, root, exception);
        return new MapActionException(reason, 500, LEGACY_IMPORT_FAILURE, "地图导入失败: " + root, exception);
    }

    private static final class DownloadException extends IOException {

        private final FailureReason reason;

        DownloadException(FailureReason reason, String message, Throwable cause) {
            super(message, cause);
            this.reason = reason;
        }

        FailureReason reason() {
            return reason;
        }
    }

    private static byte[] fetchMapZip(URI uri) throws IOException {
        var connection = (HttpURLConnection) uri.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
        connection.setReadTimeout(READ_TIMEOUT_MS);
        try {
            int responseCode = connection.getResponseCode();
            if (responseCode != HttpURLConnection.HTTP_OK) {
                String hint = responseCode >= 300 && responseCode < 400 ? "（地址发生了重定向，需要直链）" : "";
                throw new DownloadException(FailureReason.DOWNLOAD_HTTP_ERROR, "HTTP " + responseCode + hint, null);
            }
            if (connection.getContentLengthLong() > MAX_DOWNLOAD_BYTES) {
                throw new DownloadException(FailureReason.DOWNLOAD_TOO_LARGE, "地图包超过 160 MiB", null);
            }
            try (var input = connection.getInputStream()) {
                byte[] zip = input.readNBytes(MAX_DOWNLOAD_BYTES + 1);
                if (zip.length > MAX_DOWNLOAD_BYTES) {
                    throw new DownloadException(FailureReason.DOWNLOAD_TOO_LARGE, "地图包超过 160 MiB", null);
                }
                if (zip.length == 0) {
                    throw new DownloadException(FailureReason.DOWNLOAD_FAILED, "下载内容为空", null);
                }
                return zip;
            }
        } catch (SocketTimeoutException exception) {
            throw new DownloadException(FailureReason.DOWNLOAD_TIMEOUT, "连接或读取超时", exception);
        } finally {
            connection.disconnect();
        }
    }

    private String text(JsonNode node, String field) {
        String value = node.path(field).asText(null);
        return value == null || value.isBlank() ? null : value.trim();
    }

    private BodyReply failure(String action, Throwable exception) {
        log.warn("RMS {} failed: {}", action, exception.getMessage());
        return BodyReply.failure(500, action + ": " + exception.getMessage());
    }

    private static MapActionException mapTaskFailure(String action, RuntimeException exception) {
        String message = action + ": " + exception.getMessage();
        FailureReason reason = FailureReason.FAILED;
        if (exception instanceof IllegalStateException) {
            String detail = exception.getMessage();
            if (stateNotAllowed(detail)) {
                reason = FailureReason.STATE_NOT_ALLOWED;
            } else if (detail != null && detail.contains("机器人拒绝")) {
                reason = FailureReason.ROBOT_REJECTED;
            } else if (detail != null && detail.contains("调用失败")) {
                reason = FailureReason.ROBOT_COMMAND_FAILED;
            }
        }
        return new MapActionException(reason, 500, message, message, exception);
    }

    // MapModeTaskService 的闸门拒绝与指令失败都是 IllegalStateException，只能按文案区分
    private static boolean stateNotAllowed(String message) {
        return message != null && (message.contains("机器人当前 mode=") || message.contains("已有模式任务在途")
                || message.contains("存在在途移动任务") || message.contains("机器人连接未就绪")
                || message.contains("未上报 mode"));
    }

    private String currentMode() {
        SimAgvTelemetry.StatusSnapshot status = telemetry.getStatus();
        return status == null ? null : status.mode();
    }

    private String robotMapName() {
        SimAgvTelemetry.StatusSnapshot status = telemetry.getStatus();
        String mapName = status == null ? null : status.mapName();
        return mapName == null || mapName.isBlank() ? null : mapName;
    }

    private boolean cleanupStalePending() {
        String pending = mapState.getPendingMapName();
        if (pending == null) {
            return false;
        }
        long since = mapState.getPendingSinceEpochMs();
        if (since > 0 && System.currentTimeMillis() - since < STALE_GRACE_MS) {
            return false;
        }
        String mode = currentMode();
        if (mode == null || MODE_MAPPING.equals(mode)) {
            return false;
        }
        mapState.clearPendingMapName();
        log.info("暂存地图名已清理（建图会话不存在）: name={} currentMode={} pendingSince={}",
                pending, mode, since);
        return true;
    }
}
