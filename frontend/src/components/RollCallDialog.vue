<script setup lang="ts">
import { computed } from 'vue'
import { useRobotStore } from '@/stores/robot'

const robot = useRobotStore()
const visible = computed({
  get: () => robot.rollCall !== null,
  set: (value: boolean) => {
    if (!value) robot.dismissRollCall()
  },
})
const remainingSeconds = computed(() =>
  robot.rollCall ? Math.max(1, Math.ceil(robot.rollCall.remainingMs / 1000)) : 0,
)
const receivedAt = computed(() =>
  robot.rollCall ? new Date(robot.rollCall.receivedAt).toLocaleTimeString() : '',
)
</script>

<template>
  <el-dialog
    v-model="visible"
    title="点名"
    width="400px"
    align-center
    :close-on-click-modal="false"
    append-to-body
  >
    <div v-if="robot.rollCall" class="roll-call">
      <span class="roll-call__lamp" />
      <div>
        <div class="roll-call__title">机器人收到点名</div>
        <div class="roll-call__sub">
          {{ receivedAt }} 受理 · 绿灯闪烁中，{{ remainingSeconds }} 秒后自动关闭
        </div>
      </div>
    </div>
  </el-dialog>
</template>

<style scoped>
.roll-call {
  display: flex;
  align-items: center;
  gap: 18px;
  padding: 8px 4px;
}

.roll-call__lamp {
  flex: none;
  width: 32px;
  height: 32px;
  border-radius: 50%;
  background: var(--el-color-success);
  box-shadow: 0 0 18px var(--el-color-success);
  animation: roll-call-blink 0.5s steps(2, jump-none) infinite;
}

.roll-call__title {
  font-size: 18px;
  font-weight: 600;
}

.roll-call__sub {
  margin-top: 6px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}

@keyframes roll-call-blink {
  to {
    opacity: 0.15;
  }
}
</style>
