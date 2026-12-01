<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { isCancel } from 'axios'
import { ElMessage } from 'element-plus'
import {
  getInstanceAgentConfig,
  toggleInstanceMonitoring,
  updateInstanceAgentConfig,
  type InstanceAgentConfig,
  type InstanceAgentPluginItem,
} from '@/api/ociInstanceAgent'
import { tenantError } from '@/api/tenant'

const props = defineProps<{
  instanceId: string
  instanceState?: string
  compact?: boolean
}>()

const emit = defineEmits<{
  openMonitoring: []
}>()

const config = ref<InstanceAgentConfig | null>(null)
const loading = ref(false)
const savingKey = ref('')
const error = ref('')

let controller: AbortController | undefined
let disposed = false

const isTerminated = computed(() => {
  const st = (config.value?.instanceState || props.instanceState || '').toUpperCase()
  return st === 'TERMINATED' || st === 'TERMINATING'
})

const canToggle = computed(() => Boolean(config.value?.canManage) && !isTerminated.value && !savingKey.value)

function runtimeBadgeClass(status: string): string {
  const upper = (status || '').toUpperCase()
  if (upper === 'RUNNING') return 'ok'
  if (upper === 'STOPPED' || upper === 'NOT_SUPPORTED') return 'neutral'
  if (upper === 'INVALID') return 'warn'
  return 'neutral'
}

function runtimeLabel(status: string): string {
  const upper = (status || '').toUpperCase()
  if (upper === 'RUNNING') return '运行中 (RUNNING)'
  if (upper === 'STOPPED') return '已停止 (STOPPED)'
  if (upper === 'NOT_SUPPORTED') return '镜像不支持'
  if (upper === 'INVALID') return '未检测到云代理 (INVALID)'
  return '待同步'
}

const monitoringInvalidHint = computed(() => {
  if (!config.value) return ''
  const st = (config.value.monitoringRuntimeStatus || '').toUpperCase()
  if (config.value.monitoringEnabled && st === 'INVALID') {
    return '云端监控开关已开启，但实例系统内未上报云端代理心跳（常见原因：实例已 DD 重装精简镜像、系统内停用/卸载了云端代理服务，或刚切换开关尚在 1–3 分钟同步中）。即使未安装代理，仍可在「云监控与告警」查看免代理的网卡流量指标。'
  }
  return ''
})

function pluginChineseDesc(name: string): string {
  if (name === 'Compute Instance Monitoring') return '采集 CPU、内存、磁盘 I/O 与负载等核心指标上报至云监控'
  if (name === 'Compute Instance Run Command') return '免 SSH 密钥在云端直接向实例下发与执行 Shell 命令'
  if (name === 'Custom Logs Monitoring') return '采集系统与自定义日志文件至云端日志服务'
  if (name === 'Bastion') return '支持通过云端堡垒机建立零公网安全会话通道'
  if (name === 'OS Management Service Agent' || name === 'OS Management Hub Agent') return '操作系统补丁与软件包统一托管代理'
  return '云端实例代理扩展插件'
}

async function load() {
  if (!props.instanceId) return
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const data = await getInstanceAgentConfig(props.instanceId, controller.signal)
    if (!disposed) config.value = data
  } catch (cause) {
    if (!disposed && !isCancel(cause)) {
      error.value = tenantError(cause) || '加载实例监控与代理状态失败'
    }
  } finally {
    if (!disposed) loading.value = false
  }
}

async function handleMonitoringSwitch(nextVal: string | number | boolean) {
  const enabled = Boolean(nextVal)
  if (!config.value || !canToggle.value) return
  savingKey.value = 'monitoring'
  error.value = ''
  try {
    const res = await toggleInstanceMonitoring(props.instanceId, enabled)
    if (!disposed) {
      config.value = res.data
      ElMessage.success(res.message)
    }
  } catch (cause) {
    if (!disposed) {
      const msg = tenantError(cause) || '切换实例监控开关失败'
      error.value = msg
      ElMessage.error(msg)
    }
  } finally {
    if (!disposed) savingKey.value = ''
  }
}

async function handleAllPluginsSwitch(nextVal: string | number | boolean) {
  const disableAll = !Boolean(nextVal)
  if (!config.value || !canToggle.value) return
  savingKey.value = 'allPlugins'
  error.value = ''
  try {
    const res = await updateInstanceAgentConfig(props.instanceId, { allPluginsDisabled: disableAll })
    if (!disposed) {
      config.value = res.data
      ElMessage.success(disableAll ? '已停用全部云端代理插件' : '已启用云端代理插件总开关')
    }
  } catch (cause) {
    if (!disposed) {
      const msg = tenantError(cause) || '更新代理总开关失败'
      error.value = msg
      ElMessage.error(msg)
    }
  } finally {
    if (!disposed) savingKey.value = ''
  }
}

async function handlePluginSwitch(plugin: InstanceAgentPluginItem, nextVal: string | number | boolean) {
  const enabled = Boolean(nextVal)
  if (!config.value || !canToggle.value) return
  savingKey.value = `plugin:${plugin.name}`
  error.value = ''
  try {
    const res = await updateInstanceAgentConfig(props.instanceId, {
      pluginName: plugin.name,
      pluginEnabled: enabled,
    })
    if (!disposed) {
      config.value = res.data
      ElMessage.success(`${plugin.name} 已${enabled ? '开启' : '关闭'}`)
    }
  } catch (cause) {
    if (!disposed) {
      const msg = tenantError(cause) || `更新插件 ${plugin.name} 状态失败`
      error.value = msg
      ElMessage.error(msg)
    }
  } finally {
    if (!disposed) savingKey.value = ''
  }
}

watch(
  () => props.instanceId,
  () => {
    config.value = null
    void load()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <section class="rw-card rw-agent-card">
    <div class="rw-card-head">
      <div class="rw-agent-title-wrap">
        <h2>{{ compact ? '实例监控与云端代理 (Cloud Agent)' : '实例监控与云端代理插件 (Cloud Agent)' }}</h2>
        <span v-if="config" class="rw-status" :class="config.monitoringEnabled ? 'ok' : 'neutral'">
          <i :class="config.monitoringEnabled ? 'i-mdi-check-circle-outline' : 'i-mdi-minus-circle-outline'" aria-hidden="true" />
          <span>{{ config.monitoringEnabled ? '监控已开启' : '监控已关闭' }}</span>
        </span>
      </div>
      <div class="rw-head-actions">
        <button type="button" class="rw-btn rw-btn-xs" :disabled="loading || Boolean(savingKey)" @click="load">
          <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
          <span>刷新状态</span>
        </button>
        <button type="button" class="rw-btn rw-btn-xs rw-btn-pine" @click="emit('openMonitoring')">
          <i class="i-mdi-chart-bell-curve-cumulative" aria-hidden="true" />
          <span>查看监控图表 →</span>
        </button>
      </div>
    </div>

    <div class="rw-card-body" v-loading="loading && !config">
      <div v-if="error" class="rw-agent-alert rw-agent-alert-err" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ error }}</span>
      </div>

      <template v-if="config">
        <div class="rw-agent-master-row">
          <div class="rw-agent-master-copy">
            <strong>计算实例监控（Compute Instance Monitoring）</strong>
            <p>
              开启后，云端代理将自动上报实例 CPU、内存、磁盘 I/O 与系统负载指标至「云监控与告警」；关闭后将停止采集上报。
            </p>
            <div class="rw-agent-meta-pills">
              <span class="rw-pill" :class="runtimeBadgeClass(config.monitoringRuntimeStatus)">
                代理运行态：{{ runtimeLabel(config.monitoringRuntimeStatus) }}
              </span>
              <span v-if="!config.canManage" class="rw-pill neutral">
                当前 API 仅只读（需 INSTANCE_UPDATE 权限）
              </span>
            </div>
          </div>
          <div class="rw-agent-switch-box">
            <el-switch
              :model-value="config.monitoringEnabled"
              :loading="savingKey === 'monitoring'"
              :disabled="!canToggle"
              active-text="开启"
              inactive-text="关闭"
              inline-prompt
              @change="handleMonitoringSwitch"
            />
          </div>
        </div>

        <div v-if="monitoringInvalidHint" class="rw-agent-alert rw-agent-alert-warn">
          <i class="i-mdi-alert-outline" aria-hidden="true" />
          <span>{{ monitoringInvalidHint }}</span>
        </div>

        <div v-if="config.warning" class="rw-agent-alert rw-agent-alert-info">
          <i class="i-mdi-information-outline" aria-hidden="true" />
          <span>{{ config.warning }}</span>
        </div>

        <template v-if="!compact">
          <div class="rw-agent-divider" />

          <div class="rw-agent-subhead">
            <div>
              <h3>云端代理插件明细</h3>
              <p>可按需单独开关远程命令、自定义日志或堡垒机等代理插件，或通过总开关一键启用/停用全部插件。</p>
            </div>
            <label class="rw-all-switch">
              <span>代理插件总开关</span>
              <el-switch
                :model-value="!config.allPluginsDisabled"
                :loading="savingKey === 'allPlugins'"
                :disabled="!canToggle"
                @change="handleAllPluginsSwitch"
              />
            </label>
          </div>

          <div class="rw-plugin-table-wrap">
            <table class="rw-plugin-table">
              <thead>
                <tr>
                  <th>插件名称</th>
                  <th>说明</th>
                  <th>运行状态</th>
                  <th>最后同步</th>
                  <th style="text-align: right;">开关</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="plugin in config.plugins" :key="plugin.name">
                  <td>
                    <span class="rw-mono rw-plugin-name">{{ plugin.name }}</span>
                  </td>
                  <td class="rw-plugin-desc">{{ pluginChineseDesc(plugin.name) }}</td>
                  <td>
                    <span class="rw-pill" :class="runtimeBadgeClass(plugin.runtimeStatus)">
                      {{ runtimeLabel(plugin.runtimeStatus) }}
                    </span>
                  </td>
                  <td class="rw-mono rw-muted">{{ plugin.timeLastUpdated || '—' }}</td>
                  <td style="text-align: right;">
                    <el-switch
                      :model-value="plugin.enabled"
                      :loading="savingKey === `plugin:${plugin.name}`"
                      :disabled="!canToggle"
                      @change="(val: string | number | boolean) => handlePluginSwitch(plugin, val)"
                    />
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </template>

      <div v-else-if="!loading && !error" class="rw-agent-empty">
        暂无实例监控配置数据，请点击右上角「刷新状态」。
      </div>
    </div>
  </section>
</template>

<style scoped>
.rw-agent-card {
  display: flex;
  flex-direction: column;
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  overflow: hidden;
}
.rw-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 11px 16px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-border);
}
.rw-agent-title-wrap {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-card-head h2 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
}
.rw-head-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-card-body {
  padding: 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rw-agent-master-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}
.rw-agent-master-copy {
  flex: 1;
  min-width: 240px;
}
.rw-agent-master-copy strong {
  display: block;
  font-size: 14px;
  color: var(--rw-text);
  margin-bottom: 4px;
}
.rw-agent-master-copy p {
  margin: 0 0 8px;
  font-size: 12.5px;
  color: var(--rw-text-2);
  line-height: 1.55;
}
.rw-agent-meta-pills {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-agent-switch-box {
  flex-shrink: 0;
}
.rw-agent-alert {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 4px;
  font-size: 12.5px;
  line-height: 1.5;
}
.rw-agent-alert-err {
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
  border: 1px solid rgba(179, 38, 30, 0.25);
}
.rw-agent-alert-warn {
  background: rgba(180, 106, 4, 0.08);
  color: #8a4f00;
  border: 1px solid rgba(180, 106, 4, 0.24);
}
.rw-agent-alert-info {
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  border: 1px solid var(--rw-border);
}
.rw-agent-divider {
  height: 1px;
  background: var(--rw-divider);
  margin: 4px 0;
}
.rw-agent-subhead {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}
.rw-agent-subhead h3 {
  margin: 0 0 2px;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-agent-subhead p {
  margin: 0;
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-all-switch {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--rw-text-2);
}
.rw-plugin-table-wrap {
  overflow-x: auto;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
}
.rw-plugin-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
  text-align: left;
}
.rw-plugin-table th {
  padding: 8px 12px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-weight: 700;
  border-bottom: 1px solid var(--rw-border);
  white-space: nowrap;
}
.rw-plugin-table td {
  padding: 9px 12px;
  border-bottom: 1px solid var(--rw-divider);
  color: var(--rw-text);
  vertical-align: middle;
}
.rw-plugin-table tbody tr:last-child td {
  border-bottom: 0;
}
.rw-plugin-name {
  font-weight: 600;
  white-space: nowrap;
}
.rw-plugin-desc {
  color: var(--rw-text-2);
  min-width: 220px;
}
.rw-pill {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: 3px;
  font-size: 11.5px;
  font-weight: 600;
  white-space: nowrap;
}
.rw-pill.ok {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-pill.warn {
  background: rgba(180, 106, 4, 0.12);
  color: #9a5700;
}
.rw-pill.danger {
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
}
.rw-pill.neutral {
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
}
.rw-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 3px;
  font-size: 12px;
  font-weight: 600;
}
.rw-status.ok {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-status.neutral {
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
}
.rw-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.rw-btn-xs {
  height: 26px;
  padding: 0 9px;
  font-size: 12px;
}
.rw-btn:hover:not(:disabled) {
  background: var(--rw-surface-hover);
}
.rw-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.rw-btn-pine {
  border-color: var(--rw-pine-border);
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}
.rw-mono {
  font-family: var(--mono);
  font-size: 12px;
}
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-agent-empty {
  font-size: 13px;
  color: var(--rw-text-muted);
  text-align: center;
  padding: 18px 0;
}
.is-spinning {
  animation: rw-spin 900ms linear infinite;
}
@keyframes rw-spin {
  to {
    transform: rotate(360deg);
  }
}
</style>
