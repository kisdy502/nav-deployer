package com.agv.navdeployer.rms.application;

import com.agv.navdeployer.rms.domain.RmsTask;
import com.agv.navdeployer.rms.domain.RmsTaskRegistry;
import com.agv.navdeployer.rms.domain.RmsTaskStatus;
import com.agv.navdeployer.rms.infrastructure.config.RmsProperties;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyStatusData;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.report.BodyFullStatusData;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.report.StatusReportEnvelope;
import org.springframework.stereotype.Component;

import java.lang.management.ManagementFactory;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
public class ThingModelRobotState {

    private final RobotStateView stateView;
    private final RmsTaskRegistry taskRegistry;
    private final RmsMapService mapService;
    private final RmsBodyOpsService bodyOps;
    private final RmsProperties props;

    private volatile String errorCode = "";
    private volatile String errorMessage = "";

    public ThingModelRobotState(RobotStateView stateView, RmsTaskRegistry taskRegistry,
                                RmsMapService mapService, RmsBodyOpsService bodyOps, RmsProperties props) {
        this.stateView = stateView;
        this.taskRegistry = taskRegistry;
        this.mapService = mapService;
        this.bodyOps = bodyOps;
        this.props = props;
    }

    public Map<String, Object> currentProperties() {
        BodyStatusData status = stateView.bodyStatusData();
        BodyFullStatusData full = fullStatus();
        RmsTask active = taskRegistry.activeTask();
        Map<String, Object> values = new LinkedHashMap<>();
        if (status.battery() != null) {
            values.put("battery_level", (int) Math.round(status.battery().soc()));
            values.put("is_charging", status.battery().isCharging());
        }
        values.put("battery_detail", batteryDetail(full));
        Map<String, Object> position = positionProperty(status);
        if (position != null) {
            values.put("position", position);
        }
        values.put("operating_mode", bodyOps.currentMode());
        values.put("task_status", taskStatus(active));
        values.put("active_task_id", active == null ? "" : truncate(active.taskId(), 128));
        values.put("active_action_id", active == null ? "" : truncate(active.actionId(), 128));
        values.put("agv_status", agvStatus(full));
        values.put("error_code", truncate(errorCode, 128));
        values.put("error_message", truncate(errorMessage, 512));
        values.put("uptime_ms", ManagementFactory.getRuntimeMXBean().getUptime());
        values.put("system", system(full));
        values.put("temperatures", temperatures(full));
        // property/get 回包键集合必须与请求一致，已定义的属性不能因取不到值而缺键
        values.put("ip_address", truncate(blankToEmpty(props.getRobot().getIp()), 64));
        values.put("firmware_version", truncate(blankToEmpty(props.getRobot().getFirmwareVersion()), 64));
        return values;
    }

    public Map<String, Object> currentPosition() {
        return positionProperty(stateView.bodyStatusData());
    }

    public void recordFault(String code, String message) {
        this.errorCode = code == null ? "" : code;
        this.errorMessage = message == null ? "" : message;
    }

    public void clearFault() {
        this.errorCode = "";
        this.errorMessage = "";
    }

    public static String taskStatus(RmsTask task) {
        return task == null ? "IDLE" : taskStatus(task.status());
    }

    public static String taskStatus(RmsTaskStatus status) {
        if (status == null) {
            return "IDLE";
        }
        if (status == RmsTaskStatus.CANCELED) {
            return "CANCELLED";
        }
        if (status.terminal()) {
            return status == RmsTaskStatus.COMPLETED ? "COMPLETED" : "FAILED";
        }
        return status.name().toUpperCase(Locale.ROOT);
    }

    // 明细字段与老协议 status/report 取自同一份 BodyFullStatusData，两条协议的上报内容保持一致

    private BodyFullStatusData fullStatus() {
        StatusReportEnvelope envelope = stateView.buildStatusEnvelope();
        return envelope != null && envelope.data() instanceof BodyFullStatusData data ? data : null;
    }

    private static Map<String, Object> batteryDetail(BodyFullStatusData full) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (full == null || full.battery() == null || full.battery().isEmpty()) {
            return detail;
        }
        BodyFullStatusData.Battery battery = full.battery().get(0);
        if (battery.batteryId() != null) {
            detail.put("battery_id", truncate(battery.batteryId(), 128));
        }
        detail.put("voltage_mv", battery.vol());
        detail.put("current_ma", battery.current());
        detail.put("capacity_mah", battery.capacity());
        detail.put("design_capacity_mah", battery.designCapacity());
        if (battery.powerSupplyStatus() != null) {
            detail.put("power_supply_status", battery.powerSupplyStatus());
        }
        if (full.temperature() != null) {
            full.temperature().stream()
                    .filter(item -> item != null && item.temperature() != null && "battery".equals(item.position()))
                    .findFirst()
                    .ifPresent(item -> detail.put("temperature_c", item.temperature()));
        }
        return detail;
    }

    private static Map<String, Object> agvStatus(BodyFullStatusData full) {
        Map<String, Object> status = new LinkedHashMap<>();
        if (full == null || full.agvStatus() == null) {
            status.put("state", "idle");
            status.put("status_code", 0);
            return status;
        }
        status.put("state", truncate(full.agvStatus().status(), 64));
        status.put("status_code", full.agvStatus().statusCode() == null ? 0 : full.agvStatus().statusCode());
        if (full.agvStatus().success() != null) {
            status.put("success", full.agvStatus().success());
        }
        return status;
    }

    private static Map<String, Object> system(BodyFullStatusData full) {
        Map<String, Object> system = new LinkedHashMap<>();
        if (full == null) {
            return system;
        }
        if (full.system() != null) {
            BodyFullStatusData.SystemInfo info = full.system();
            if (info.arch() != null) {
                system.put("arch", info.arch());
            }
            if (info.hostname() != null) {
                system.put("hostname", info.hostname());
            }
            if (info.os() != null) {
                system.put("os", info.os());
            }
            if (info.cpuCount() != null) {
                system.put("cpu_count", info.cpuCount());
            }
            Double cpuUsage = parsePercent(info.cpuUseage());
            if (cpuUsage != null) {
                system.put("cpu_usage_percent", cpuUsage);
            }
        }
        if (full.memory() != null) {
            if (full.memory().totalKb() != null) {
                system.put("memory_total_kb", full.memory().totalKb());
            }
            if (full.memory().usedKb() != null) {
                system.put("memory_used_kb", full.memory().usedKb());
            }
            if (full.memory().availableKb() != null) {
                system.put("memory_available_kb", full.memory().availableKb());
            }
        }
        return system;
    }

    private static java.util.List<Map<String, Object>> temperatures(BodyFullStatusData full) {
        java.util.List<Map<String, Object>> readings = new java.util.ArrayList<>();
        if (full == null || full.temperature() == null) {
            return readings;
        }
        // 老协议按电池块重复输出同一路传感器，物模型里按传感器位置去重
        Set<String> seen = new LinkedHashSet<>();
        for (BodyFullStatusData.Temperature item : full.temperature()) {
            if (item == null || item.temperature() == null || item.position() == null || !seen.add(item.position())) {
                continue;
            }
            Map<String, Object> reading = new LinkedHashMap<>();
            reading.put("sensor", truncate(item.position(), 64));
            reading.put("value_c", item.temperature());
            readings.add(reading);
        }
        return readings;
    }

    // 四元数与老协议 status/report、position/report 用同一公式由 yaw 推出，两条协议、全量与位置两路上报的取值保持一致
    private Map<String, Object> positionProperty(BodyStatusData status) {
        if (status == null || status.position() == null) {
            return null;
        }
        BodyStatusData.PositionReport pose = status.position();
        Map<String, Object> position = new LinkedHashMap<>();
        position.put("x", pose.x());
        position.put("y", pose.y());
        position.put("yaw", pose.yaw());
        String mapName = mapService.effectiveCurrentMapName();
        if (mapName != null && !mapName.isBlank()) {
            position.put("map_name", truncate(mapName, 128));
        }
        position.put("z", 0.0);
        double halfYaw = pose.yaw() / 2.0;
        position.put("qw", Math.round(Math.cos(halfYaw) * 1000.0) / 1000.0);
        position.put("qx", 0.0);
        position.put("qy", 0.0);
        position.put("qz", Math.round(Math.sin(halfYaw) * 1000.0) / 1000.0);
        position.put("timestamp", System.currentTimeMillis());
        return position;
    }

    private static Double parsePercent(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Double.parseDouble(text.trim().replace("%", ""));
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static String truncate(String value, int maxLength) {
        return value != null && value.length() > maxLength ? value.substring(0, maxLength) : value;
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
