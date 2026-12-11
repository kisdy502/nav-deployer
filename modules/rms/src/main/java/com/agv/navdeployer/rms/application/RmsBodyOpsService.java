package com.agv.navdeployer.rms.application;

import com.agv.navdeployer.rms.domain.RmsTaskRegistry;
import com.agv.navdeployer.rms.domain.port.RollCallNotifier;
import com.agv.navdeployer.rms.infrastructure.protocol.dto.command.BodyReply;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Component
public class RmsBodyOpsService {

    private final RmsTaskRegistry taskRegistry;
    private final RmsMapService mapService;
    private final RollCallNotifier rollCallNotifier;
    // 仿真相机的推流状态：camera → 推流地址，不产生真实视频流
    private final Map<String, String> cameraStreams = new ConcurrentHashMap<>();
    private volatile String mode = "AUTO";

    public RmsBodyOpsService(RmsTaskRegistry taskRegistry, RmsMapService mapService,
                             RollCallNotifier rollCallNotifier) {
        this.taskRegistry = taskRegistry;
        this.mapService = mapService;
        this.rollCallNotifier = rollCallNotifier;
    }

    public BodyReply rollCall() {
        rollCallNotifier.wink(System.currentTimeMillis());
        return BodyReply.success("ok", Map.of());
    }

    public String currentMode() {
        return mapService.isMapping() ? "MAPPING" : mode;
    }

    public void switchMode(String mode) {
        if (taskRegistry.activeTask() != null) {
            throw new IllegalStateException("任务进行中，不允许切换模式");
        }
        if (mapService.isMapping()) {
            throw new IllegalStateException("建图进行中，不允许切换模式，请先停止建图");
        }
        this.mode = mode;
    }

    public void controlCamera(String camera, boolean enable, String url) {
        if (enable && (url == null || url.isBlank())) {
            throw new IllegalArgumentException("enable=true 必须携带推流地址 url");
        }
        if ("all".equals(camera)) {
            if (enable) {
                throw new IllegalArgumentException("all 只用于 enable=false（一次关闭全部）");
            }
            cameraStreams.clear();
            return;
        }
        if (enable) {
            cameraStreams.put(camera, url);
        } else {
            cameraStreams.remove(camera);
        }
    }

    public boolean cameraEnabled(String camera) {
        return cameraStreams.containsKey(camera);
    }
}
