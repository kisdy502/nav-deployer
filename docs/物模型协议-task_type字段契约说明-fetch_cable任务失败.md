# fetch_cable 任务失败说明：`task_type` 字段契约不符

> **结论**：taskflow 在 pick / place 阶段下发 `task.add` 时，把模板类型 `fetch_cable` 同时填进了 `task_type`。
> 机器人侧契约要求 **`task_type` = 任务类别（`navigate` / `action`）**，模板类型只放 `task_template_type`。
> 修法：`task_type` 改为 `"action"`。

## 1. 现象

- 质检记录 `263565623550197760`，pick 阶段（`template_code=pickline-step1`，`task_template_type=fetch_cable`，机器人 `RB_20261228_00145`）
- 6 次重试全部失败，机器人回包：

```json
{"action_status": 13, "action_type": "fetch_cable",
 "msg": "no destination for task (template=fetch_cable, home pose 未配置且 parameters.destination 缺失)"}
```

- `action_status=13` = `agv_node_failed`。错误文案里的「home pose 未配置」对 fetch_cable 不适用，真实原因是下面的字段传错。

## 2. 原因

taskflow 侧 `CoordinationTaskDispatcher.taskTypeOf()` 对 pick / place 返回 `fetch_cable`，并把它**同时**写进了两个字段：

```java
String taskType = taskTypeOf(step.getPhase());   // pick/place → "fetch_cable"
addRequest.setTaskTemplateType(taskType);         // 正确
addRequest.setTaskType(taskType);                 // 错：task_type 应为 "action"
...
startRequest.setTaskType(taskType);               // 同样错误
```

**inspect（质检）阶段同样要改成 `action`。** 机器人侧的质检分支条件是 `task_template_type=quality_inspection` **且** `task_type=action`，两者缺一都会落到下面的兜底导航，报一模一样的 `no destination for task (template=quality_inspection, ...)`。质检分支本身是机械臂序列（展开到质检位 → 停留 → 收拢归位），**完全不需要导航 destination**。

> 补充：`CoordinationTaskDispatcher` 当前源码已改为全部环节统一 `taskType = "action"`（模板类型由 `templateTypeOf(phase)` 给出），但旧任务流 `ExecuteInspectionTaskNode.java:388/398` 仍是 `setTaskType(taskTemplateType)`，同样要改。

## 3. 机器人侧契约与分流逻辑

### 3.1 `task.add` 字段

| 字段 | 必填 | 取值 | 说明 |
|---|---|---|---|
| `task_id` / `action_id` | 是 | 字符串 | |
| `task_type` | 是 | `navigate` / `action` | **任务类别**，机器人据此分流；不是模板类型 |
| `task_template_type` | 是 | `quality_inspection` / `fetch_cable` / `charge` / `replace_battery` / `return_home` / … | 模板类型 |
| `template_code` / `template_id` | 是 | | |
| `parameters` | 否 | 对象 | 动作类任务不需要 `destination` |

### 3.2 `task.start` 后的分流（按顺序命中即返回）

| 顺序 | 条件 | 行为 |
|---|---|---|
| 0 | **模板闸门**：`task_type=action` 且模板类型 ∈ charge / replace_battery / quality_inspection / fetch_cable | 引用的模板未通过 `task_template/add` 下发 → `task.start` 拒绝：`status=2`（`TASK_TEMPLATE_MISSING`）+ `action_status=4` |
| 1 | `task_type=action` 且模板 = `quality_inspection` | 质检动作，完成时 `task.result` 带 `result_report`（含 `inspection_result`） |
| 2 | **`task_type=action` 且模板 = `fetch_cable`** | **取放线束动作：机械臂展开到取放线束位（位姿与质检位各自配置）→ 保持 → 收拢归位，各阶段关节闭环到位后 COMPLETED；`task.result` 只回状态，无 `result_report`，`inspection_result` 无内容** |
| 2' | `task_type=action` 且模板不是 charge / replace_battery / return_home / fetch_cable | 通用动作占位：等待动作时长后 COMPLETED |
| 3 | `task_type=navigate` 或模板 = `rmf_navigate` / `navigate` | 导航，需要 `parameters.destination = {x, y, yaw}` |
| 4 | 模板 = charge / replace_battery | 充电 |
| 5 | 兜底 | **按导航处理**，取不到 `destination` 即报 `no destination for task` |

> 闸门按 `template_code` 匹配（缺省回退模板类型）。`task.add` 不校验模板，只在 `task.start` 校验。

本次 `task_type="fetch_cable"`：第 2 步不命中（`task_type ≠ action`），3、4 也不命中，落到第 5 步兜底导航；导航又取不到 `destination`，于是失败。

## 4. 修改建议

```java
addRequest.setTaskTemplateType(templateType);   // "fetch_cable"
addRequest.setTaskType("action");               // 所有 action 类模板统一为 action
startRequest.setTaskType("action");
```

改后 `task.add` 的 `input` 应为：

```json
{
  "task_id": "tf-263565623550197760-20261229082856351",
  "action_id": "tf-263565623550197760-20261229082856351",
  "task_type": "action",
  "task_template_type": "fetch_cable",
  "template_code": "pickline-step1",
  "template_id": "263525346809344000",
  "parameters": {
    "taskflow_id": "263565623550197760",
    "task_template_code": "pickline-step1",
    "nav_start_point": "W1",
    "slot_no": "1",
    "rack_code": "R-SIM-1"
  }
}
```

## 5. 附带说明：`destination` 格式（与本次失败无关，仅提醒）

- taskflow 当前源码已补 `parameters.destination = navStartPoint`（字符串，如 `"W1"`）。机器人侧只认 **对象** `{"x": 1.2, "y": 3.4, "yaw": 0}`，字符串点位编码不识别。
- fetch_cable 改为 `action` 后**不需要** `destination`；只有 `navigate` 类任务需要，且必须是上述坐标对象。
- 本次线上 `coord_step.input_payload` 中没有 `destination` 字段，说明部署版本未包含该改动。

## 6. 验证

前置：先通过 `task_template/add` 下发 `pickline-step1`（`template_id=263525346809344000`）等取放线束模板。未下发时 `task.start` 会被拒绝，机器人日志：`rms task {task_id} failed: ... msg=任务模板不存在：类型 fetch_cable 的任务模板 pickline-step1（template_id=...）未下发，请先通过 task_template/add 下发模板`。

模板已下发后重新触发 pick 步骤，预期（有臂遥测时）：

- 机器人日志依次出现：
  - `rms task {task_id} simulated fetch_cable start: armSequence=true phases=4 hold=6000ms`
  - `phase 1/4: rotate(底座转向取放位 90.0°)` → `phase 2/4: reach(前伸抓取)`（保持 6s）→ `phase 3/4: retract(收回)` → `phase 4/4: rotate(底座回位 -90.0°)`，每段 `arm <阶段名> reached`
- 约 30 秒（4 段运动各 5s + 每段到位后留白 1s + 保持 6s，实测 ≈ 30.0s；`rms.behavior.arm_phase_sec` / `fetch_cable_duration_ms`、`sim_agv.arm_fetch_cable_rotate_rad` / `arm_fetch_cable_pose` 可调）后步骤转 `COMPLETED`
- 无臂遥测（`armSequence=false`）时退回 6 秒定时占位后 `COMPLETED`
- `task.result` 只有状态字段（`action_status=3`），不带 `result_report`，取放线束步骤按状态终态即可消费
- 阶段被拒或到位超时 → `action_status=13`（`agv_node_failed`），msg 形如 `arm reach(前伸抓取) 到位超时（可能被限位截断）`；此时机械臂停在当前位置**不会自动收回**（安全约束），需操作员通过上位机遥控归位后再重试
- 不再出现 `no destination for task`
