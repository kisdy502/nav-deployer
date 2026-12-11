<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { ArrowLeft, CircleCheck, CircleClose, Download, Refresh, Upload } from '@element-plus/icons-vue'
import {
  completeOtaAction,
  failOtaAction,
  getOtaState,
  pullOtaTasks,
  queryOtaDownloadUrl,
  reportOtaManifest,
  type OtaSimulatorState,
} from '@/api/ota'

const router = useRouter()
const state = ref<OtaSimulatorState | null>(null)
const loading = ref(false)
let timer: number | undefined

const current = computed(() => state.value?.current_action ?? null)
const currentType = computed(() => String(current.value?.action_type ?? ''))
const canOperate = computed(() => !!current.value)

async function refresh() {
  try {
    state.value = await getOtaState()
  } catch {
    /* http 层已提示，下一轮重试 */
  }
}

async function run(action: () => Promise<OtaSimulatorState>, success?: string) {
  loading.value = true
  try {
    state.value = await action()
    if (success) ElMessage.success(success)
  } catch (e) {
    ElMessage.error(e instanceof Error ? e.message : '操作失败')
  } finally {
    loading.value = false
  }
}

const doPull = () => run(pullOtaTasks, '已拉取待执行任务')
const doComplete = () => run(completeOtaAction, currentType.value === 'OTA_ACTIVATE' ? '已模拟激活完成' : '已模拟动作完成')
const doReport = () => run(reportOtaManifest, '已上报清单')
const doDownload = () => run(queryOtaDownloadUrl, '已查询下载地址')

async function doFail() {
  try {
    const { value } = await ElMessageBox.prompt('失败原因（failure_detail）', '模拟失败', {
      confirmButtonText: '上报失败',
      cancelButtonText: '取消',
      inputValue: 'SIMULATED_FAILURE',
      inputPattern: /\S+/,
      inputErrorMessage: '请输入失败原因',
    })
    await run(() => failOtaAction(value.trim()), '已上报 FAILED')
  } catch {
    /* 取消 */
  }
}

function typeLabel(type: string) {
  return { OTA_UPGRADE: '升级并生效', OTA_STAGE: '安装到待生效', OTA_ACTIVATE: '激活' }[type] ?? type
}

function statusType(status: string | null) {
  if (status === 'COMPLETED') return 'success'
  if (status === 'FAILED') return 'danger'
  if (status === 'IN_PROGRESS') return 'warning'
  return 'info'
}

function pretty(value: unknown) {
  if (value == null) return '-'
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
}

function packageVersion(action: Record<string, unknown> | null) {
  if (!action) return '-'
  return String(action.version ?? action.package_id ?? '-')
}

onMounted(() => {
  void refresh()
  timer = window.setInterval(refresh, 3000)
})

onUnmounted(() => {
  if (timer) window.clearInterval(timer)
})
</script>

<template>
  <div class="ota-page">
    <header class="ota-header">
      <div class="header-left">
        <el-button :icon="ArrowLeft" text @click="router.push('/')">返回</el-button>
        <div class="title">
          <span class="title-main">OTA 协议模拟</span>
          <span class="title-sub">模拟机器人侧 topic，不执行真实升级</span>
        </div>
      </div>
      <div class="header-right">
        <el-tag :type="state?.channel_open ? 'success' : 'danger'" effect="light">
          {{ state?.channel_open ? '已连接' : '未连接' }}
        </el-tag>
        <el-tag effect="plain">{{ state?.robot_type ?? '-' }} / {{ state?.robot_sn ?? '-' }}</el-tag>
        <el-tag type="primary" effect="light">当前版本 {{ state?.active_version ?? '-' }}</el-tag>
        <el-button :icon="Refresh" :loading="loading" @click="refresh">刷新</el-button>
      </div>
    </header>

    <el-alert
      v-if="state?.last_error"
      type="error"
      :closable="false"
      show-icon
      :title="state.last_error"
      class="error-bar" />

    <el-alert
      type="info"
      :closable="false"
      show-icon
      class="tip-bar"
      title="联调前提：RMS_ROBOT_SN 必须与 RMS 档案里的 robot_sn 一致；rms.robot.robot_type 填产品线（如 qc-robot）。先确保 RMS 的 OTA topic 已启动。" />

    <main class="ota-body">
      <section class="card action-card">
        <div class="card-title">
          <span>当前 Action</span>
          <div class="card-actions">
            <el-button :icon="Upload" :loading="loading" @click="doPull">拉取任务</el-button>
            <el-button :icon="Download" :disabled="!canOperate" :loading="loading" @click="doDownload">下载地址</el-button>
            <el-button type="success" :icon="CircleCheck" :disabled="!canOperate" :loading="loading" @click="doComplete">
              {{ currentType === 'OTA_ACTIVATE' ? '模拟重启并激活' : '模拟执行完成' }}
            </el-button>
            <el-button type="danger" :icon="CircleClose" :disabled="!canOperate" :loading="loading" @click="doFail">模拟失败</el-button>
          </div>
        </div>
        <div v-if="current" class="action-detail">
          <div class="kv"><span>action_id</span><b>{{ current.action_id }}</b></div>
          <div class="kv"><span>action_type</span><b>{{ typeLabel(currentType) }}（{{ currentType }}）</b></div>
          <div class="kv"><span>package / version</span><b>{{ current.name ?? '-' }} / {{ packageVersion(current) }}</b></div>
          <div class="kv"><span>kind</span><b>{{ current.kind ?? '-' }}</b></div>
          <div class="kv">
            <span>状态</span>
            <el-tag :type="statusType(state?.current_action_status ?? null)" effect="light">
              {{ state?.current_action_status ?? '-' }}
            </el-tag>
          </div>
          <div v-if="currentType === 'OTA_ACTIVATE'" class="kv"><span>target</span><b>{{ current.target ?? '-' }}</b></div>
        </div>
        <el-empty v-else description="暂无待执行的 OTA Action；可等自动拉取或点「拉取任务」" :image-size="72" />
      </section>

      <section class="card">
        <div class="card-title"><span>待生效版本</span></div>
        <div v-if="state?.staged_package" class="action-detail">
          <div class="kv"><span>version</span><b>{{ state.staged_package.version ?? '-' }}</b></div>
          <div class="kv"><span>package_id</span><b>{{ state.staged_package.package_id ?? '-' }}</b></div>
          <div class="kv"><span>action_id</span><b>{{ state.staged_action_id ?? '-' }}</b></div>
        </div>
        <el-empty v-else description="没有待生效版本" :image-size="64" />
      </section>

      <section class="card">
        <div class="card-title">
          <span>当前版本清单</span>
          <el-button size="small" :loading="loading" @click="doReport">上报清单</el-button>
        </div>
        <pre class="json">{{ pretty(state?.current_manifest) }}</pre>
      </section>

      <section class="card">
        <div class="card-title"><span>下载地址（最近一次查询）</span></div>
        <pre class="json">{{ pretty(state?.last_download_urls) }}</pre>
      </section>

      <section class="card">
        <div class="card-title"><span>排队中的 Action（{{ state?.queued_actions.length ?? 0 }}）</span></div>
        <pre class="json">{{ pretty(state?.queued_actions) }}</pre>
      </section>

      <section class="card history-card">
        <div class="card-title"><span>事件日志</span></div>
        <div class="history">
          <div v-for="(line, index) in state?.history ?? []" :key="index" class="history-line">{{ line }}</div>
          <el-empty v-if="!state?.history?.length" description="暂无事件" :image-size="64" />
        </div>
      </section>
    </main>
  </div>
</template>

<style scoped>
.ota-page {
  min-height: 100vh;
  background: var(--el-bg-color-page, #f5f7fa);
  color: var(--el-text-color-primary);
}

.ota-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 12px 20px;
  background: var(--el-bg-color);
  border-bottom: 1px solid var(--el-border-color-light);
}

.header-left,
.header-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.title {
  display: flex;
  flex-direction: column;
}

.title-main {
  font-size: 18px;
  font-weight: 600;
}

.title-sub {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.error-bar {
  margin: 12px 20px 0;
}

.ota-body {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  padding: 16px 20px 32px;
}

.card {
  background: var(--el-bg-color);
  border: 1px solid var(--el-border-color-light);
  border-radius: 8px;
  padding: 14px 16px;
  min-height: 120px;
}

.action-card,
.history-card {
  grid-column: 1 / -1;
}

.card-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-weight: 600;
  margin-bottom: 12px;
}

.card-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.card-actions :deep(.el-button + .el-button) {
  margin-left: 0;
}

.action-detail {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px 24px;
}

.kv {
  display: flex;
  justify-content: space-between;
  gap: 12px;
  font-size: 13px;
  padding: 4px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter);
}

.kv > span {
  color: var(--el-text-color-secondary);
}

.json {
  margin: 0;
  max-height: 260px;
  overflow: auto;
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--el-fill-color-light);
  font-size: 12px;
  line-height: 1.5;
}

.history {
  max-height: 240px;
  overflow: auto;
  font-size: 12px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

.history-line {
  padding: 3px 0;
  border-bottom: 1px dashed var(--el-border-color-lighter);
}

@media (max-width: 900px) {
  .ota-body {
    grid-template-columns: 1fr;
  }

  .action-detail {
    grid-template-columns: 1fr;
  }
}
</style>
