# 机器人物模型（Thing Model）协议：机器人侧开发指南（按协议分层）

> 契约以同目录《物模型质检机器人接口文档.md》为准，本指南只讲怎么在本仓库分层落地，两者冲突以接口文档为准。
> 本地模型：`modules/rms/src/main/resources/thing-model/qc-robot-1.0.0.model.json`，是云端种子文件的 `model` 段，云端改模型后同步复制。
> 当前模型 `1.0.0`：16 个属性、7 个事件、28 个 Action（任务 8、地图与重定位 10、任务模板 3、本体运维 7）。

## 1. 分层与职责

| 层 | 包 | 职责 | 现有参考 |
|---|---|---|---|
| 协议层 | `infrastructure/protocol/thingmodel/` | 路由与 key、Envelope 编解码、本地模型加载与自检、按模型校验 input / output、ACK 等待表、过期判断用的云端时钟偏差估计 | `ThingModelRoutes`、`ThingModelEnvelopeCodec`、`ThingModelRobotModel`、`ThingModelReplyAwaiter`、`ThingModelClock` |
| 会话层 | `infrastructure/session/` | 启停顺序：`init` → 订阅 reply → 注册 Queryable → 心跳、全量属性、位置快通道定时；名单内事件的 ACK 等待、重发、断线暂存与补发；ACK 丢失或定时触发重新 `init` | `ThingModelRobotSession`、`ThingModelEventPublisher` |
| 网关层（下行） | `infrastructure/gateway/ThingModelCommandGateway` | 解 Envelope → 过期检查 → 模型校验 input → 按 `action_id` 分发 → 模型校验 output；Action 在工作线程执行，同步 Action 不占 Zenoh 回调线程 | `ThingModelMapActions`、`ThingModelTemplateActions`、`ThingModelOpsActions`（任务类 Action 在网关内） |
| 网关层（上行） | `infrastructure/gateway/ThingModelReportGateway` | `property/report`：全量默认 5 秒一次（`rms.thing_model.property_interval_ms`）；位置快通道只含 `position`，按 `rms.thing_model.position_interval_ms` 检查，位移 / 角度超阈值立即发、否则最久 1 秒发一次，日志每 5 秒最多 1 条；两路共用严格递增的 `timestamp`。`event/report`（名单内事件等 ACK，超时换 `message_id` 重发）、`capability/report` | |
| 应用层 | `application/Rms*Service`、`infrastructure/log/RmsLogCollector`、`infrastructure/teach/RmsTeachCollector`、`infrastructure/inspection/RmsInspectionUploader`、`domain/RmsTemplateStore` | 业务逻辑，老协议与物模型共用 | |

原则：

- 协议层不含业务，应用层不感知 Envelope。
- 同一业务只有一个实现：老协议 `RmsCommandGateway` 与物模型 `ThingModelCommandGateway` 调用同一个应用层服务。
- 校验是模型驱动的：新增 Action 只需要更新本地模型 JSON 并在下行网关加分发分支，协议层不用改代码。

## 2. 本次新增（21 个 Action + 4 个 Event）各层改动

| 层 | 改动 |
|---|---|
| 协议层 | 替换本地模型 JSON；新增 `ThingModelClock`（按下行消息 `timestamp` 估计云端时钟偏差，过期判断不用本机时钟硬比） |
| 会话层 | 事件发布抽到 `ThingModelEventPublisher`：四个名单内事件共用 ACK / 重发 / 暂存补发；ACK 丢失触发重新 `init`，另有定时重新 `init` 兜底（`rms.thing_model.reinit_interval_ms`） |
| 下行网关 | Action 改到工作线程执行，先做过期检查；新增的 `action_id` 按领域拆到 `ThingModelMapActions` / `ThingModelTemplateActions` / `ThingModelOpsActions`（见 §3） |
| 上行网关 | 新增事件 `log.collect.result`、`task.result_files.uploaded`、`teach.capture.result`（都等 ACK）；`task.result` 在质检任务 COMPLETED 时补 `result_report`（见 §4） |
| 应用层 | 按 §3 补缺：相机开关、模式切换用 `RmsBodyOpsService` 仿真实现；日志采集、结果文件上传、示教采集的结果改走事件 |

任务流服务（taskflow-management-service）在老协议下直接订阅机器人：任务结果、结果文件上传结果、示教采集结果，并直连机器人下发结果文件上传地址。物模型下这四样分别对应 `task.result`（质检任务 COMPLETED 带 `result_report`）、`task.result_files.uploaded`、`teach.capture.result`、`task.result_files.upload_start`，字段必须按接口文档 §8.2、§9.1 给全。

## 3. Action → 应用层对照

| Action | 复用的老协议实现 | 要点 |
|---|---|---|
| `task.result_files.upload_start` | `RmsInspectionUploader.handleUploadStart` | 入参字段 `path_url` 改名为 `upload_url`；受理即回，上传完成后改发事件 `task.result_files.uploaded`（不再 pub 老 key） |
| `mapping.start` / `mapping.stop` | `RmsMapService.startMapping` / `stopMapping` | 入参 `MapNameRequest(map_name)`；都是受理即回，停止后的保存结果靠 `mapping.status` / `mapping.list` 感知 |
| `mapping.status` | `RmsMapService.mappingStatus` | 老回包 `status=1` 表示建图中、`data.work_mode`；翻译成 `work_mode`：`MAPPING` / `LOCATE` |
| `mapping.list` | `RmsMapService.listMaps` | 老回包 `data.map_name[]` → `map_names` |
| `mapping.current.get` | `RmsMapService.getCurrentMap` | 无激活地图（老回包 404）→ `status=2` |
| `mapping.change` | `RmsMapService.changeMap` | 受理即回：老实现同步等终态（最多 100 s），物模型下校验地图存在并提交切图后即回 `status=0`；切图结果云端看 `mapping.current.get`（与 `position.map_name` 同口径，成功才变、失败保持原图）；切图在途时派单回 `status=2`；切图任务超时 90 s，云端轮询上限 120 s |
| `mapping.delete` | `RmsMapService.deleteMap` | 地图不存在 → `status=2` |
| `mapping.import` | `RmsMapService.downloadMap` | 入参序列化成 `{map_name, map_url}`；回包 `map_id` 转字符串 |
| `mapping.export` | `RmsMapService.exportMap` | 入参序列化成 `{map_name, upload_url}`，按 `method` 发（云端目前固定下发 `POST`）；回包 `native_included` |
| `agv.relocate` | `RmsMapService.relocate` | 入参 `RelocateRequest(x, y, theta)`；同步 |
| `task_template.add` | `RmsTaskService.addTemplate` | 老协议仿真实现读的是内联模板内容；接口文档要求按 `template_file_url` 下载落盘，需要补 |
| `task_template.list` | `RmsTaskService.templateQuery` | 按 `template_id` 过滤；键名对齐模型（`template_id`、`template_code`、`template_type`、`template_description`、`template_add_time`） |
| `task_template.delete` | `RmsTaskService.deleteTemplate` | 老实现按 `template_code` 删，先按 `template_id` 找到 code |
| `camera.control` | 无（老协议仿真返回不支持） | 新增实现；`enable=true` 缺 `url` → `status=2`；`all` 只用于 `enable=false`，`enable=true` + `all` → `status=2` |
| `teach.capture` | `RmsTeachCollector.handleCapture` | 受理即回 `status=0`，老实现自己 PUT 上传；上传完成后改发事件 `teach.capture.result`（不再 pub 老 key） |
| `log.collect` | `RmsLogCollector.handleCollect` | 老实现读的字段名是 `url`，模型是 `upload_url`，需要适配；受理即回 |
| `config.get` | `RmsTelemetryService.configGet` | 老回包 `data` 是 `{模块名: {...}}`，拆成 `modules[{name, config_json}]` |
| `config.set` | `RmsTelemetryService.configEdit` | `modules[]` 还原成 `{name: JSON.parse(config_json)}` |
| `mode.set` | 与 `property/set operating_mode` 是同一个内部切换 | 任务进行中回 `status=2`；验收要求返回 `status=0`（接口文档 §14.2） |
| `pose.query` | `RmsTelemetryService.poseQuery` | 老回包 `data` 的键名与模型一致，原样返回 |

## 4. Event → 应用层对照

| Event | 复用的老协议实现 | 要点 |
|---|---|---|
| `task.result` | `RmsResultReporter`（老 `task/result_report`） | 开始执行、暂停 / 恢复、终态时上报，`task.add` 后不报 IDLE；质检任务 COMPLETED 必须把 `result_report` 对象序列化成 JSON 文本放进 `result_report` 且含 `inspection_result`（`OK` / `NG`），FAILED / CANCELLED 不写质检结论；`action_status` 用枚举值（`COMPLETED` 等） |
| `task.result_files.uploaded` | `RmsInspectionUploader.publishUploadedNotification` | 老 `result` 的 `success/failed` 改为 `SUCCEEDED/FAILED`；成功带 `file_name`、`file_size`、`sha256` |
| `teach.capture.result` | `RmsTeachCollector.publishResult` | 老 `status` 0/1 改为 `result` `SUCCEEDED/FAILED`；`template`、`node`、`camera` 原样回传，`msg_id` 不再需要 |
| `log.collect.result` | `RmsLogCollector.publishSuccess` / `publishFailure` | 老的 `stage`（`collect` / `compress` / `upload`）改为大写枚举，`error_code` 不变 |

## 5. 校验顺序（下行 Query 处理）

1. 解 Envelope（失败 → `status=2 PAYLOAD_INVALID`，此时拿不到 `message_id` 可省略 `correlation_id`）。
2. 看 `timestamp + ttl_ms`：已过期直接 `status=2 COMMAND_EXPIRED`，不得执行。过期判断以云端时钟为基准：用最近收到的下行消息（`init` 回包、`action/invoke` 请求等）的 `timestamp` 与本机接收时间之差估计时钟偏差（取近期最小值），不要用本机时钟直接比较。
3. 按路由取 payload 形态（`property/get` 是数组，其余是 Object）。
4. 按本地模型校验：元素是否存在、是否可写、值是否符合 Schema（失败 → `status=2` + `PROPERTY_*` / `ACTION_INPUT_INVALID`，`error_message` 带字段路径）。
5. 执行；业务拒绝 → `status=2`，执行失败 → `status=1 DEVICE_HANDLER_FAILED`。

`error_code` 分两类（都集中在 `ThingModelErrorCodes`）：接口文档指定了取值的码原样使用（协议级 `PAYLOAD_INVALID` / `COMMAND_EXPIRED`，校验类 `PROPERTY_*` / `ACTION_*` / `CAPABILITY_*`，`log.collect` 拒绝的四个码），RMS 会按值判断；其余业务码是本机自定义的，RMS 不解析，只把 `error_code` / `error_message` 透传给前端显示，所以码要稳定、说明用中文并带关键标识。完整清单见 `docs/物模型协议-机器人错误码约定.md`，真机可以直接拿去用。
6. 回包 output 再按模型校验一次。

受理即回原则：下层 SLAM 的建图启停、切图，以及结果靠事件通知的上传（示教采集、日志采集、结果文件上传），一律校验并提交执行后立即回 `status=0`，不等待做完，结果由事件或状态查询感知。地图导入、导出、模板文件下载、重定位保持同步，做完再回包，不另设完成事件。权威清单 6 个：`mapping.start`、`mapping.stop`、`mapping.change`、`teach.capture`、`log.collect`、`task.result_files.upload_start`；清单之外的 Action（重定位、导入、导出、相机开关、地图删除等）是同步语义，必须在时限内做完再回包。各 Action 的云端等待时限见接口文档 §9.1。

## 6. 启动顺序

1. 加载本地模型，用共享校验器 `ThingModelValidator` 自检，不合法直接拒绝启动。
2. 打开 Zenoh 会话（与云端同 router、同 `namespace`）。
3. 订阅 `event/report/reply`、`capability/report/reply`（ACK 通道）。
4. 发 `init` Query；失败则 5 秒后重试，成功前不注册 Queryable、不处理下行命令。
5. 注册 `property/get|set`、`action/invoke`、`capability/get|invoke` Queryable。
6. 启动心跳、全量属性上报与位置快通道定时器。
7. 上报 capability 快照（等 ACK）和初始属性。
8. 之后任务状态变化发 `task.result`（质检任务 COMPLETED 带 `result_report`，FAILED / CANCELLED 不带），结果文件、示教采集文件、日志上传到终态发对应事件，都等 ACK。

## 7. 常见坑

| 现象 | 原因 |
|---|---|
| `init` 回 `ROBOT_TYPE_NOT_FOUND` | 路由第一段不是 `qc-robot`（检查 `rms.robot.robot_type`） |
| `init` 回 `ROBOT_PRODUCT_LINE_AMBIGUOUS` | 该 SN 未登记且产品线下有多个型号：先在 RMS 机器人管理页给这台机器人分配型号 |
| `init` 回 `ROBOT_REGISTRATION_IDENTITY_CONFLICT` | 该 SN 已登记在别的产品线或型号下，路由段写错了，不要改型号 |
| `init` 回 `MODEL_VERSION_NOT_FOUND` | 云端没有发布该 `model_version`，联系平台，不要改版本号 |
| `Unable to create key expression ... $ is only allowed` | yaml 占位符没解析：Spring 占位符默认值用冒号 `${RMS_ROBOT_SN:xxx}`，不是等号 |
| `init` 收到多条 reply | 云端多个实例都在应答，取第一条 `status=0` |
| `event/report` 没人回 ACK | 事件不在云端 ACK 名单（`task.result`、`log.collect.result`、`task.result_files.uploaded`、`teach.capture.result`），或事件 / data 不符合模型（云端只 WARN 后丢弃） |
| 重发收不到 ACK | 重发必须换新的 `message_id` |
| RMS 日志出现 `ROBOT_PROPERTY_TIMESTAMP_CONFLICT`，该条属性上报被丢弃 | 同一机器人两条 `property/report` 的 `timestamp` 相同但取值不同；全量与位置两路的时间戳由 `ThingModelReportGateway.propertyTimestamp()` 统一分配（取当前时间与上次加 1 毫秒的较大值），新增上报入口必须走它，不要直接取系统时间 |
| 位置更新慢 | 位置快通道关闭（`rms.thing_model.position_interval_ms` 为 0）或位移、角度未超过 `rms.report.position_move_threshold_m` / `position_yaw_threshold_rad`，此时只按基线周期更新：全量上报每 `rms.thing_model.property_interval_ms` 一次，快通道每 `rms.report.position_interval_ms` 一次（默认都是 1 秒） |
| 地图类 Action 回 `ACTION_INPUT_INVALID` | 地图只认 `map_name`；地址字段名是 `map_url`（导入）、`upload_url`（导出、示教、日志），老 `log/collect` 的 `url` 已改名 |
| 云端调用超时 | 同步类 Action 没在云端 ttl 内回包（重定位 150 s、导入 300 s、导出 120 s） |

## 8. 切换与配置

```yaml
rms:
  protocol: thing-model            # 或环境变量 RMS_PROTOCOL=thing-model（legacy = 老协议）
  robot:
    robot_type: qc-robot           # 路由第一段，固定值
  thing_model:
    model_version: 1.0.0
    model_location: classpath:thing-model/qc-robot-1.0.0.model.json
```

接入协议是机器人级的：同一 SN 用老协议 `register` 登记就是 legacy，用 `init` 登记就是 thing_model，以最后一次登记为准；两种协议同一时刻只启用一种。

## 9. 开发与联调顺序

1. 替换本地模型，启动自检通过，`init` 回 `status=0`。
2. 用云端调试接口逐个 Action 调通：`POST /api/v1/robot-management/robots/{robot_code}/actions/{action_id}/invoke`，body `{"input": {…}}`，返回机器人回包。
3. 再走 RMS 页面的老入口（地图管理、任务模板下发、日志采集、视频流），验证云端翻译。
4. 按接口文档 §14.2 验收清单逐项确认。
