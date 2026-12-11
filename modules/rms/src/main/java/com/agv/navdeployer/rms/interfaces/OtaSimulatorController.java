package com.agv.navdeployer.rms.interfaces;

import com.agv.navdeployer.common.ApiResponse;
import com.agv.navdeployer.rms.infrastructure.ota.OtaSimulatorSession;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Tag(name = "OTA 协议模拟", description = "模拟机器人 OTA topic：拉取任务、完成/失败动作、上报清单、查询下载地址")
@RestController
@RequestMapping("/api/v1/rms/ota")
public class OtaSimulatorController {

    private final OtaSimulatorSession session;

    public OtaSimulatorController(OtaSimulatorSession session) {
        this.session = session;
    }

    @Operation(summary = "当前模拟状态")
    @GetMapping("/state")
    public ApiResponse<Map<String, Object>> state() {
        return ApiResponse.ok(session.snapshot());
    }

    @Operation(summary = "立即拉取待执行 OTA Action")
    @PostMapping("/pull")
    public ApiResponse<Map<String, Object>> pull() {
        return ApiResponse.ok(session.pullTasks());
    }

    @Operation(summary = "完成当前 Action", description = "OTA_STAGE=安装完成；OTA_UPGRADE=安装生效；OTA_ACTIVATE=切换重启后生效")
    @PostMapping("/complete")
    public ApiResponse<Map<String, Object>> complete() {
        try {
            return ApiResponse.ok(session.completeCurrent());
        } catch (IllegalStateException exception) {
            return ApiResponse.error(400, exception.getMessage());
        }
    }

    @Operation(summary = "当前 Action 模拟失败")
    @PostMapping("/fail")
    public ApiResponse<Map<String, Object>> fail(@RequestParam(required = false) String detail) {
        try {
            return ApiResponse.ok(session.failCurrent(detail));
        } catch (IllegalStateException exception) {
            return ApiResponse.error(400, exception.getMessage());
        }
    }

    @Operation(summary = "上报当前版本清单")
    @PostMapping("/manifest/report")
    public ApiResponse<Map<String, Object>> reportManifest() {
        return ApiResponse.ok(session.reportManifest());
    }

    @Operation(summary = "查询当前 Action 安装包下载地址")
    @PostMapping("/download-url")
    public ApiResponse<Map<String, Object>> downloadUrl() {
        try {
            return ApiResponse.ok(session.queryDownloadUrls());
        } catch (IllegalStateException exception) {
            return ApiResponse.error(400, exception.getMessage());
        }
    }
}
