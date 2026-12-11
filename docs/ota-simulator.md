# OTA 协议模拟（仿真机器人）

仿真机器人不执行真实升级，只模拟 OTA topic：接收 Action、上报状态、维护“当前版本 / 待生效版本 / 清单”，用于和质检 RMS 联调全部 OTA 接口。

前端入口：首页「OTA 模拟」按钮，或路由 `/ota`；后端接口在 `/api/v1/rms/ota/*`。

## 1. 配置

仿真侧不依赖物模型会话，legacy / thing-model 两种 `rms.protocol` 都能用；OTA 由独立会话 `OtaSimulatorSession` 负责。

```yaml
rms:
  enabled: true
  protocol: legacy            # 不影响 OTA
  robot:
    robot_type: qc-robot      # 必须是产品线（与 RMS 档案一致）
    robot_sn: ${RMS_ROBOT_SN} # 必须与 RMS 档案里的 robot_sn 一致
  ota:
    enabled: true
    initial-version: 1.0.0
    initial-manifest-key: mecha-workbase
    pull-interval-ms: 15000
```

关键前提：

1. 机器人已在 RMS 有档案，且 `robot_sn` 与这里一致；`robot_type` 与档案一致（默认 `qc-robot`）。
2. RMS 的 OTA 路由已启动（`robot.zenoh` 正常、`ota/**` 已注册）。

## 2. 页面功能

| 区域 / 按钮 | 作用 |
|---|---|
| 当前 Action | 显示收到的 Action（`action_id / action_type / package / version / 状态`） |
| 拉取任务 | 手动调用 `ota/task/get`，拉取 PENDING 安装/激活指令（后台每 15s 也会自动拉） |
| 下载地址 | 调 `ota/package/download-url` 查询当前包的预签名地址（只记录，不下载） |
| 模拟执行完成 | `OTA_UPGRADE`：安装并生效；`OTA_STAGE`：只进入待生效；`OTA_ACTIVATE`：模拟重启后切换生效 |
| 模拟失败 | 上报 `FAILED`，可填 `failure_detail` |
| 上报清单 | 调 `ota/manifest/report` 上报当前版本清单 |
| 待生效版本 | `OTA_STAGE` 完成后显示，激活前不会被替换成当前版本 |
| 当前版本清单 / 下载地址 / 排队 Action / 事件日志 | 联调观察用 |

后台还会响应云端的 `ota/manifest/get` 查询，并在启动、升级/激活完成时上报清单。

## 3. 联调流程

1. 启动仿真机器人（`RMS_ROBOT_SN` 与 RMS 档案一致），首页进入「OTA 模拟」，确认顶部「已连接」。
2. RMS 登记安装包（`FILE`，对象存储 object key），创建发布：
   - 立即生效：`activationMode=IMMEDIATE`；
   - 待激活：`activationMode=MANUAL`。
3. 页面自动/手动「拉取任务」：
   - `IMMEDIATE` → 收到 `OTA_UPGRADE`，点「模拟执行完成」，任务完成；
   - `MANUAL` → 收到 `OTA_STAGE`，点「模拟执行完成」，页面出现「待生效版本」，RMS 任务进入待激活；
4. 在 RMS 点「确认激活」（`POST /api/v1/robot-management/ota/upgrade-tasks/{id}/activate`）→ 页面收到 `OTA_ACTIVATE`；
5. 点「模拟重启并激活」→ 当前版本切换为目标版本、上报清单，RMS 任务完成。
6. 想测兜底：机器人离线时云端下发，重新上线后点「拉取任务」，应能拿到 PENDING 安装/激活指令。

## 4. 排障

- 一直连不上/拉不到：先看页面「事件日志」和 `last_error`，确认 RMS 的 OTA topic 是否启动、key 是否为 `{robot_type}/{robot_sn}/ota/...`。
- 云端下发但页面收不到：检查 `RMS_ROBOT_SN`/`robot_type` 是否与 RMS 档案一致（RMS 按 `robot_sn` 关联机器人，用档案里的 `robot_type` 拼 key）。
- 收到 `OTA_ACTIVATE` 但没有待生效版本：页面会自动回 `FAILED / STAGED_VERSION_NOT_AVAILABLE`，说明当前没有先完成 `OTA_STAGE`。
- 页面报 15000/权限错误：这是 RMS HTTP 接口问题（路径、菜单权限、表结构），与 OTA topic 无关。
