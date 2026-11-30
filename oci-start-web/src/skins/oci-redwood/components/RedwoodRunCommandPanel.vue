<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { isCancel } from 'axios'
import { ElMessage } from 'element-plus'
import {
  cancelOciRunCommand,
  executeOciRunCommand,
  getOciRunCommandExecution,
  listOciRunCommandExecutions,
  type OciRunCommandExecution,
} from '@/api/ociRunCommand'
import { tenantError } from '@/api/tenant'
import RedwoodCopyValue from './RedwoodCopyValue.vue'

const props = defineProps<{
  instanceId: string
  instanceState?: string
}>()

const { locale } = useI18n()
const isEn = computed(() => locale.value.startsWith('en'))

const loading = ref(false)
const submitting = ref(false)
const polling = ref(false)
const error = ref('')
const canExecute = ref(false)
const executions = ref<OciRunCommandExecution[]>([])
const activeExecution = ref<OciRunCommandExecution | null>(null)

const form = reactive({
  displayName: 'quick-diagnostics',
  scriptText: 'uname -a\nuptime\ndf -h\nfree -h',
  timeoutSeconds: 120,
})

const presets = computed(() => [
  {
    id: 'sysinfo',
    label: isEn.value ? 'System & Disk' : '系统 / 磁盘 / 内存',
    name: 'sys-disk-mem',
    script: 'uname -a\nuptime\ndf -h\nfree -h',
  },
  {
    id: 'network',
    label: isEn.value ? 'Ports & Network' : '监听端口与网络',
    name: 'net-ports',
    script: 'ip -brief addr\nss -tulpn | head -n 40',
  },
  {
    id: 'docker',
    label: isEn.value ? 'Docker Containers' : 'Docker 容器状态',
    name: 'docker-ps',
    script: 'command -v docker >/dev/null 2>&1 && docker ps -a --format "table {{.Names}}\\t{{.Status}}\\t{{.Ports}}" || echo "Docker not installed"',
  },
  {
    id: 'firewall',
    label: isEn.value ? 'Firewall / iptables' : '防火墙规则查看',
    name: 'firewall-check',
    script: 'if command -v ufw >/dev/null 2>&1; then ufw status verbose; fi\niptables -S INPUT | head -n 40',
  },
])

let listController: AbortController | undefined
let pollTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false

function isTerminalState(state: string): boolean {
  const s = (state || '').toUpperCase()
  return ['SUCCEEDED', 'FAILED', 'TIMED_OUT', 'CANCELED'].includes(s)
}

function stateTone(state: string): 'ok' | 'warn' | 'danger' | 'neutral' {
  const s = (state || '').toUpperCase()
  if (s === 'SUCCEEDED') return 'ok'
  if (s === 'ACCEPTED' || s === 'IN_PROGRESS') return 'warn'
  if (s === 'FAILED' || s === 'TIMED_OUT') return 'danger'
  return 'neutral'
}

function applyPreset(preset: { name: string; script: string }) {
  form.displayName = preset.name
  form.scriptText = preset.script
}

function stopPolling() {
  if (pollTimer) {
    clearTimeout(pollTimer)
    pollTimer = undefined
  }
  polling.value = false
}

async function loadHistory() {
  if (!props.instanceId) return
  listController?.abort()
  listController = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const res = await listOciRunCommandExecutions(props.instanceId, 20, listController.signal)
    if (disposed) return
    canExecute.value = Boolean(res.canExecute)
    executions.value = res.executions || []
    if (activeExecution.value) {
      const updated = executions.value.find(e => e.commandId === activeExecution.value?.commandId)
      if (updated) activeExecution.value = updated
    } else if (executions.value.length) {
      activeExecution.value = executions.value[0]!
    }
  } catch (err) {
    if (disposed || isCancel(err)) return
    error.value = tenantError(err, isEn.value ? 'Failed to load remote command history' : '加载远程命令历史失败')
  } finally {
    if (!disposed) loading.value = false
  }
}

async function inspectExecution(item: OciRunCommandExecution) {
  activeExecution.value = item
  await refreshExecution(item.commandId)
}

async function refreshExecution(commandId: string, continuePoll = false) {
  if (!props.instanceId || !commandId) return
  try {
    const detail = await getOciRunCommandExecution(props.instanceId, commandId)
    if (disposed) return
    activeExecution.value = detail
    const idx = executions.value.findIndex(e => e.commandId === detail.commandId)
    if (idx >= 0) executions.value.splice(idx, 1, detail)
    else executions.value.unshift(detail)

    if (continuePoll && !isTerminalState(detail.lifecycleState)) {
      polling.value = true
      pollTimer = setTimeout(() => {
        void refreshExecution(commandId, true)
      }, 3000)
    } else {
      stopPolling()
    }
  } catch (err) {
    stopPolling()
    if (!disposed && !isCancel(err)) {
      ElMessage.error(tenantError(err, isEn.value ? 'Failed to poll command status' : '获取命令输出失败'))
    }
  }
}

async function submitCommand() {
  if (!props.instanceId) return
  if (!form.scriptText.trim()) {
    ElMessage.warning(isEn.value ? 'Enter a shell script to execute' : '请输入要执行的 Shell 脚本')
    return
  }
  stopPolling()
  submitting.value = true
  try {
    const created = await executeOciRunCommand({
      instanceId: props.instanceId,
      displayName: form.displayName.trim() || 'remote-cmd',
      scriptText: form.scriptText,
      timeoutSeconds: Number(form.timeoutSeconds) || 120,
    })
    ElMessage.success(isEn.value ? 'Command dispatched to Cloud Agent' : '命令已下发至云端 Agent')
    const placeholder: OciRunCommandExecution = {
      commandId: created.commandId,
      instanceId: created.instanceId,
      displayName: created.displayName,
      deliveryState: 'VISIBLE',
      lifecycleState: 'ACCEPTED',
      exitCode: null,
      message: '',
      outputText: '',
      timeCreated: created.timeCreated,
      timeUpdated: created.timeCreated,
    }
    activeExecution.value = placeholder
    executions.value.unshift(placeholder)
    polling.value = true
    pollTimer = setTimeout(() => {
      void refreshExecution(created.commandId, true)
    }, 2500)
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Failed to dispatch command' : '下发远程命令失败'))
  } finally {
    submitting.value = false
  }
}

async function handleCancelActive() {
  const cmdId = activeExecution.value?.commandId
  if (!props.instanceId || !cmdId) return
  try {
    await cancelOciRunCommand({ instanceId: props.instanceId, commandId: cmdId })
    ElMessage.success(isEn.value ? 'Cancel request submitted' : '已提交取消命令请求')
    await refreshExecution(cmdId, false)
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Cancel failed' : '取消命令失败'))
  }
}

async function copyOutput() {
  const text = activeExecution.value?.outputText || activeExecution.value?.message || ''
  if (!text) return
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success(isEn.value ? 'Output copied' : '已复制输出内容')
  } catch {
    ElMessage.error(isEn.value ? 'Copy failed' : '复制失败')
  }
}

watch(() => props.instanceId, () => {
  stopPolling()
  activeExecution.value = null
  void loadHistory()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  stopPolling()
  listController?.abort()
})
</script>

<template>
  <div class="rw-rc-wrap" v-loading="loading" :element-loading-text="isEn ? 'Loading remote commands…' : '正在加载远程命令…'">
    <!-- Composer Card -->
    <section class="rw-card">
      <div class="rw-card-head">
        <div>
          <h2>{{ isEn ? 'Cloud Run Command (No SSH Needed)' : '云端远程命令 (Run Command · 免 SSH)' }}</h2>
          <p class="rw-rc-sub">
            {{
              isEn
                ? 'Executes shell scripts via the Cloud Agent plugin without opening port 22 or configuring SSH keys. Free of charge.'
                : '通过实例内置 Cloud Agent 插件直接下发脚本，无需开放 22 端口或配置 SSH 密钥，完全免费。'
            }}
          </p>
        </div>
        <button type="button" class="rw-btn rw-btn-xs" :disabled="loading" @click="loadHistory">
          <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新记录' }}</span>
        </button>
      </div>

      <div class="rw-card-body rw-rc-body">
        <div v-if="error" class="rw-rc-alert">{{ error }}</div>

        <div class="rw-rc-presets">
          <span class="rw-rc-presets-lbl">{{ isEn ? 'Quick presets:' : '常用诊断脚本：' }}</span>
          <button
            v-for="p in presets"
            :key="p.id"
            type="button"
            class="rw-chip"
            @click="applyPreset(p)"
          >
            {{ p.label }}
          </button>
        </div>

        <div class="rw-rc-form-row">
          <label class="rw-field rw-field-grow">
            <span class="rw-label">{{ isEn ? 'Command Name' : '任务名称' }}</span>
            <input v-model="form.displayName" type="text" class="rw-field-input" :disabled="!canExecute || submitting" />
          </label>
          <label class="rw-field rw-field-timeout">
            <span class="rw-label">{{ isEn ? 'Timeout (sec)' : '超时 (秒)' }}</span>
            <input v-model.number="form.timeoutSeconds" type="number" min="10" max="3600" class="rw-field-input rw-mono" :disabled="!canExecute || submitting" />
          </label>
        </div>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Shell Script (bash / sh)' : 'Shell 脚本内容' }}</span>
          <textarea
            v-model="form.scriptText"
            rows="5"
            class="rw-script-area rw-mono"
            :placeholder="isEn ? '#!/bin/bash\nuptime' : '# 输入要执行的 Shell 命令，例如：\ndf -h && free -h'"
            :disabled="!canExecute || submitting"
          />
        </label>

        <div class="rw-rc-actions">
          <span class="rw-rc-hint">
            {{
              canExecute
                ? (isEn ? 'Requires Cloud Agent "Compute Instance Run Command" plugin enabled on the instance.' : '需确保实例已启用 Cloud Agent 的「运行命令」插件（默认镜像已开启）。')
                : (isEn ? 'Current tenant API permissions do not include remote execution.' : '当前租户权限未授权远程命令执行。')
            }}
          </span>
          <button
            v-if="canExecute"
            type="button"
            class="rw-btn rw-btn-primary"
            :disabled="submitting"
            @click="submitCommand"
          >
            <i class="i-mdi-play" aria-hidden="true" />
            <span>{{ submitting ? (isEn ? 'Dispatching…' : '下发中…') : (isEn ? 'Run Command' : '立即执行') }}</span>
          </button>
        </div>
      </div>
    </section>

    <!-- Active Output Console -->
    <section v-if="activeExecution" class="rw-card">
      <div class="rw-card-head">
        <div class="rw-out-head-left">
          <h2>{{ activeExecution.displayName || (isEn ? 'Execution Output' : '执行输出') }}</h2>
          <span class="rw-status-tag" :class="stateTone(activeExecution.lifecycleState)">
            <span class="rw-dot" aria-hidden="true" />
            {{ activeExecution.lifecycleState || '—' }}
          </span>
          <span v-if="activeExecution.exitCode != null" class="rw-pill rw-mono">
            Exit {{ activeExecution.exitCode }}
          </span>
        </div>
        <div class="rw-out-head-acts">
          <button
            v-if="canExecute && !isTerminalState(activeExecution.lifecycleState)"
            type="button"
            class="rw-btn rw-btn-xs"
            @click="handleCancelActive"
          >
            {{ isEn ? 'Cancel' : '取消执行' }}
          </button>
          <button
            type="button"
            class="rw-btn rw-btn-xs"
            @click="refreshExecution(activeExecution.commandId, false)"
          >
            <i class="i-mdi-refresh" :class="{ 'is-spinning': polling }" aria-hidden="true" />
            <span>{{ isEn ? 'Poll' : '刷新输出' }}</span>
          </button>
          <button
            v-if="activeExecution.outputText"
            type="button"
            class="rw-btn rw-btn-xs"
            @click="copyOutput"
          >
            <i class="i-mdi-content-copy" aria-hidden="true" />
            <span>{{ isEn ? 'Copy' : '复制输出' }}</span>
          </button>
        </div>
      </div>
      <div class="rw-card-body">
        <div class="rw-out-meta">
          <RedwoodCopyValue :value="activeExecution.commandId" compact />
          <span class="rw-mono rw-muted">{{ activeExecution.timeUpdated || activeExecution.timeCreated || '—' }}</span>
          <span v-if="activeExecution.message" class="rw-muted">{{ activeExecution.message }}</span>
        </div>
        <pre class="rw-terminal-out rw-mono">{{
          activeExecution.outputText
            || (polling
              ? (isEn ? 'Waiting for Cloud Agent to report output…' : '等待云端 Agent 回传执行结果…')
              : (isEn ? '(No text output)' : '（无标准文本输出）'))
        }}</pre>
      </div>
    </section>

    <!-- Recent Execution History -->
    <section class="rw-card">
      <div class="rw-card-head">
        <h2>{{ isEn ? 'Recent Executions' : '最近执行历史' }} ({{ executions.length }})</h2>
      </div>
      <div class="rw-table-wrap">
        <table class="rw-table">
          <thead>
            <tr>
              <th>{{ isEn ? 'Name' : '任务名称' }}</th>
              <th>{{ isEn ? 'Command ID' : '命令 OCID' }}</th>
              <th>{{ isEn ? 'State' : '状态' }}</th>
              <th>{{ isEn ? 'Exit Code' : '退出码' }}</th>
              <th>{{ isEn ? 'Created' : '下发时间' }}</th>
              <th class="rw-col-act">{{ isEn ? 'Action' : '操作' }}</th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="item in executions"
              :key="item.commandId"
              :class="{ 'is-active-row': activeExecution?.commandId === item.commandId }"
            >
              <td class="rw-cell-name">{{ item.displayName || '—' }}</td>
              <td><RedwoodCopyValue :value="item.commandId" compact /></td>
              <td>
                <span class="rw-status-tag" :class="stateTone(item.lifecycleState)">
                  <span class="rw-dot" aria-hidden="true" />
                  {{ item.lifecycleState || '—' }}
                </span>
              </td>
              <td class="rw-mono">{{ item.exitCode != null ? item.exitCode : '—' }}</td>
              <td class="rw-mono rw-muted rw-nowrap">{{ item.timeCreated || '—' }}</td>
              <td class="rw-col-act">
                <button type="button" class="rw-btn rw-btn-xs" @click="inspectExecution(item)">
                  {{ isEn ? 'View Output' : '查看输出' }}
                </button>
              </td>
            </tr>
            <tr v-if="!executions.length">
              <td colspan="6" class="rw-empty-cell">
                {{ isEn ? 'No remote commands have been executed on this instance yet.' : '该实例暂无远程命令执行记录。' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </section>
  </div>
</template>

<style scoped lang="scss">
.rw-rc-wrap {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 240px;
}

.rw-card {
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  overflow: hidden;
}

.rw-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--rw-border);
  flex-wrap: wrap;

  h2 {
    margin: 0;
    font-size: 14px;
    font-weight: 600;
    color: var(--rw-ink);
  }
}

.rw-rc-sub {
  margin: 3px 0 0;
  font-size: 12px;
  color: var(--rw-muted);
}

.rw-card-body {
  padding: 14px 16px;
}

.rw-rc-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.rw-rc-alert {
  padding: 8px 12px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  color: #b42318;
  font-size: 12.5px;
}

.rw-rc-presets {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.rw-rc-presets-lbl {
  font-size: 12px;
  color: var(--rw-muted);
}

.rw-chip {
  height: 26px;
  padding: 0 10px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 12px;
  cursor: pointer;
  &:hover {
    background: var(--rw-banner);
    border-color: var(--rw-pine);
    color: var(--rw-pine);
  }
}

.rw-rc-form-row {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}

.rw-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.rw-field-grow {
  flex: 1 1 240px;
}

.rw-field-timeout {
  width: 140px;
}

.rw-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-ink);
}

.rw-field-input {
  height: 32px;
  padding: 0 10px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 12.5px;
  &:focus {
    outline: none;
    border-color: var(--rw-pine);
  }
}

.rw-script-area {
  width: 100%;
  padding: 10px 12px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-banner);
  color: var(--rw-ink);
  font-size: 12.5px;
  line-height: 1.5;
  resize: vertical;
  &:focus {
    outline: none;
    border-color: var(--rw-pine);
    background: var(--rw-surface);
  }
}

.rw-rc-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.rw-rc-hint {
  font-size: 12px;
  color: var(--rw-muted);
}

.rw-out-head-left,
.rw-out-head-acts {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.rw-out-meta {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
  font-size: 12px;
  flex-wrap: wrap;
}

.rw-terminal-out {
  margin: 0;
  padding: 12px 14px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  color: var(--rw-ink);
  font-size: 12px;
  line-height: 1.55;
  max-height: 360px;
  overflow: auto;
  white-space: pre-wrap;
  word-break: break-word;
}

.rw-table-wrap {
  width: 100%;
  overflow-x: auto;
}

.rw-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
  th,
  td {
    padding: 9px 12px;
    text-align: left;
    border-bottom: 1px solid var(--rw-border);
    vertical-align: middle;
  }
  thead th {
    background: var(--rw-banner);
    color: var(--rw-muted);
    font-weight: 600;
    font-size: 11.5px;
    white-space: nowrap;
  }
  tbody tr:last-child td {
    border-bottom: none;
  }
  tbody tr.is-active-row {
    background: var(--rw-pine-tint, rgba(44, 89, 103, 0.06));
  }
}

.rw-cell-name {
  font-weight: 600;
  color: var(--rw-ink);
}

.rw-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.rw-muted {
  color: var(--rw-muted);
}

.rw-nowrap {
  white-space: nowrap;
}

.rw-col-act {
  text-align: right;
  white-space: nowrap;
}

.rw-empty-cell {
  padding: 28px 16px !important;
  text-align: center !important;
  color: var(--rw-muted);
}

.rw-status-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 500;
  background: var(--rw-banner);
  color: var(--rw-muted);
  white-space: nowrap;
  .rw-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: currentColor;
  }
  &.ok {
    color: #1f6f43;
    background: rgba(31, 111, 67, 0.1);
  }
  &.warn {
    color: #9a6700;
    background: rgba(154, 103, 0, 0.1);
  }
  &.danger {
    color: #b42318;
    background: rgba(180, 35, 24, 0.1);
  }
}

.rw-pill {
  padding: 2px 7px;
  border-radius: 3px;
  background: var(--rw-banner);
  color: var(--rw-ink);
  font-size: 11px;
  font-weight: 500;
}

.rw-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 32px;
  padding: 0 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  &:hover:not(:disabled) {
    background: var(--rw-banner);
  }
  &:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.rw-btn-xs {
  height: 26px;
  padding: 0 9px;
  font-size: 12px;
}

.rw-btn-primary {
  background: var(--rw-pine);
  border-color: var(--rw-pine);
  color: #fff;
  &:hover:not(:disabled) {
    opacity: 0.92;
    background: var(--rw-pine);
  }
}

.is-spinning {
  animation: rw-spin 0.9s linear infinite;
}

@keyframes rw-spin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}
</style>
