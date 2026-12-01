<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import * as echarts from 'echarts'
import {
  createOciAlarm,
  deleteOciAlarm,
  getOciAlarmHistory,
  getOciMonitoringOverview,
  queryOciMetrics,
  suppressOciAlarm,
  toggleOciAlarm,
  unsuppressOciAlarm,
  type OciAlarmHistoryEntry,
  type OciMetricsQueryResult,
  type OciMonitoringAlarmItem,
  type OciMonitoringOverview,
} from '@/api/ociMonitoring'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const tenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const activeAccountLabel = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return tenantId.value ? `#${tenantId.value}` : ''
})

const activeTab = ref<'metrics' | 'alarms'>('metrics')
const loading = ref(false)
const errorMsg = ref('')
const overview = ref<OciMonitoringOverview | null>(null)

// Metrics Explorer
interface MetricPreset {
  key: string
  namespace: 'oci_computeagent' | 'oci_vcn'
  defaultStat: string
  zh: string
  en: string
}

const metricPresets: MetricPreset[] = [
  { key: 'CpuUtilization', namespace: 'oci_computeagent', defaultStat: 'mean', zh: 'CPU 使用率 (%)', en: 'CPU Utilization (%)' },
  { key: 'MemoryUtilization', namespace: 'oci_computeagent', defaultStat: 'mean', zh: '内存使用率 (%)', en: 'Memory Utilization (%)' },
  { key: 'NetworksBytesIn', namespace: 'oci_computeagent', defaultStat: 'mean', zh: '网络入流量 (Bytes)', en: 'Network In (Bytes)' },
  { key: 'NetworksBytesOut', namespace: 'oci_computeagent', defaultStat: 'mean', zh: '网络出流量 (Bytes)', en: 'Network Out (Bytes)' },
  { key: 'DiskBytesRead', namespace: 'oci_computeagent', defaultStat: 'mean', zh: '磁盘读吞吐 (Bytes)', en: 'Disk Read (Bytes)' },
  { key: 'DiskBytesWritten', namespace: 'oci_computeagent', defaultStat: 'mean', zh: '磁盘写吞吐 (Bytes)', en: 'Disk Write (Bytes)' },
  { key: 'VnicFromNetworkBytes', namespace: 'oci_vcn', defaultStat: 'sum', zh: 'VCN 网卡入流量 (免Agent)', en: 'VCN Ingress (Agentless)' },
  { key: 'VnicToNetworkBytes', namespace: 'oci_vcn', defaultStat: 'sum', zh: 'VCN 网卡出流量 (免Agent)', en: 'VCN Egress (Agentless)' },
]
const selectedMetric = ref('CpuUtilization')
const selectedNamespace = computed<'oci_computeagent' | 'oci_vcn'>(
  () => metricPresets.find(p => p.key === selectedMetric.value)?.namespace || 'oci_computeagent',
)
const selectedResourceId = ref('')
const selectedInstance = computed(() =>
  (overview.value?.instances || []).find(item => item.id === selectedResourceId.value) || null,
)
const selectedHours = ref(6)
const selectedStatistic = ref('mean')
const metricsLoading = ref(false)
const metricsError = ref('')
const metricsData = ref<OciMetricsQueryResult | null>(null)
const chartEl = ref<HTMLElement | null>(null)
let chartInst: echarts.ECharts | null = null
let resizeObserver: ResizeObserver | null = null

// Alarms filters & state
const alarmStatusFilter = ref<'all' | 'firing' | 'ok' | 'suppressed' | 'disabled'>('all')
const alarmKeyword = ref('')
const togglingAlarmId = ref('')

// Create Alarm Drawer
const createAlarmOpen = ref(false)
const createAlarmSubmitting = ref(false)
const alarmForm = ref({
  displayName: 'High CPU Utilization',
  namespace: 'oci_computeagent',
  query: 'CpuUtilization[5m].mean() > 85',
  severity: 'WARNING',
  pendingDuration: 'PT5M',
  destinationsText: '',
  body: '',
  isEnabled: true,
})

// History Drawer
const historyDrawerOpen = ref(false)
const historyLoading = ref(false)
const historyAlarmTitle = ref('')
const historyEntries = ref<OciAlarmHistoryEntry[]>([])

let disposed = false
let overviewSeq = 0
let metricsSeq = 0

const filteredAlarms = computed(() => {
  const list = overview.value?.alarms || []
  const kw = alarmKeyword.value.trim().toLowerCase()
  return list.filter(a => {
    if (alarmStatusFilter.value === 'firing' && (a.status !== 'FIRING' || !a.isEnabled)) return false
    if (alarmStatusFilter.value === 'ok' && (a.status !== 'OK' || !a.isEnabled || a.suppressed)) return false
    if (alarmStatusFilter.value === 'suppressed' && !a.suppressed) return false
    if (alarmStatusFilter.value === 'disabled' && a.isEnabled) return false
    if (!kw) return true
    return a.displayName.toLowerCase().includes(kw)
      || (a.query || '').toLowerCase().includes(kw)
      || (a.namespace || '').toLowerCase().includes(kw)
  })
})

function formatDate(value: string | null | undefined) {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return new Intl.DateTimeFormat(locale.value, {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(d)
}

function formatMetricVal(val: number | null | undefined, unit: string | null | undefined) {
  if (val == null || !Number.isFinite(val)) return '—'
  const u = (unit || '').toLowerCase()
  if (u.includes('byte') || selectedMetric.value.includes('Bytes')) {
    if (val >= 1024 * 1024 * 1024) return `${(val / (1024 * 1024 * 1024)).toFixed(2)} GiB`
    if (val >= 1024 * 1024) return `${(val / (1024 * 1024)).toFixed(2)} MiB`
    if (val >= 1024) return `${(val / 1024).toFixed(1)} KiB`
    return `${val.toFixed(0)} B`
  }
  if (u.includes('percent') || selectedMetric.value.includes('Utilization')) {
    return `${val.toFixed(1)}%`
  }
  return val.toFixed(2)
}

function severityTone(sev: string | null | undefined): 'danger' | 'warn' | 'neutral' {
  const s = (sev || '').toUpperCase()
  if (s === 'CRITICAL' || s === 'ERROR') return 'danger'
  if (s === 'WARNING') return 'warn'
  return 'neutral'
}

function alarmStatusTone(alarm: OciMonitoringAlarmItem): 'danger' | 'warn' | 'ok' | 'neutral' {
  if (!alarm.isEnabled) return 'neutral'
  if (alarm.suppressed) return 'warn'
  if ((alarm.status || '').toUpperCase() === 'FIRING') return 'danger'
  return 'ok'
}

function alarmStatusLabel(alarm: OciMonitoringAlarmItem): string {
  if (!alarm.isEnabled) return isEn.value ? 'Disabled' : '已停用'
  if (alarm.suppressed) return isEn.value ? 'Suppressed' : '已静默'
  if ((alarm.status || '').toUpperCase() === 'FIRING') return isEn.value ? 'FIRING' : '触发中'
  return isEn.value ? 'OK' : '正常'
}

function renderChart() {
  if (!chartEl.value) return
  if (!chartInst) {
    chartInst = echarts.init(chartEl.value)
    resizeObserver = new ResizeObserver(() => chartInst?.resize())
    resizeObserver.observe(chartEl.value)
  }
  const seriesList = metricsData.value?.series || []
  if (!seriesList.length) {
    chartInst.clear()
    return
  }

  const palette = ['#00688c', '#c74634', '#1a7f37', '#b45309', '#6d4aff', '#0e7490']
  const ecSeries = seriesList.slice(0, 8).map((s, idx) => ({
    name: s.label || s.name,
    type: 'line',
    smooth: 0.2,
    showSymbol: false,
    lineStyle: { width: 2, color: palette[idx % palette.length] },
    itemStyle: { color: palette[idx % palette.length] },
    areaStyle: idx === 0 ? { color: 'rgba(0, 104, 140, 0.08)' } : undefined,
    data: s.points.map(pt => [new Date(pt.timestamp).getTime(), pt.value]),
  }))

  chartInst.setOption({
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#312d2a',
      borderColor: '#312d2a',
      textStyle: { color: '#f7f5f2', fontSize: 12 },
    },
    legend: {
      bottom: 0,
      type: 'scroll',
      textStyle: { fontSize: 12 },
    },
    grid: { top: 20, right: 20, bottom: 42, left: 56 },
    xAxis: {
      type: 'time',
      axisLine: { lineStyle: { color: '#d4d0ca' } },
      axisLabel: { color: '#6e6a65', fontSize: 11 },
    },
    yAxis: {
      type: 'value',
      splitLine: { lineStyle: { color: '#ece9e4' } },
      axisLabel: { color: '#6e6a65', fontSize: 11 },
    },
    series: ecSeries,
  }, true)
}

async function loadOverview() {
  const tid = tenantId.value
  if (!tid) {
    overview.value = null
    metricsData.value = null
    return
  }
  const current = ++overviewSeq
  loading.value = true
  errorMsg.value = ''
  try {
    const data = await getOciMonitoringOverview(tid)
    if (disposed || current !== overviewSeq) return
    overview.value = data
  } catch (err: unknown) {
    if (disposed || current !== overviewSeq) return
    errorMsg.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to load monitoring overview' : '加载云监控总览失败')
  } finally {
    if (!disposed && current === overviewSeq) loading.value = false
  }
}

function selectMetricPreset(preset: MetricPreset) {
  selectedMetric.value = preset.key
  if (preset.namespace === 'oci_vcn') {
    selectedStatistic.value = 'sum'
  } else if (selectedStatistic.value === 'sum') {
    selectedStatistic.value = preset.defaultStat
  }
  void loadMetrics()
}

function switchToVcnEgress() {
  const vcnPreset = metricPresets.find(p => p.key === 'VnicToNetworkBytes')
  if (vcnPreset) selectMetricPreset(vcnPreset)
}

async function loadMetrics() {
  const tid = tenantId.value
  if (!tid) return
  const current = ++metricsSeq
  metricsLoading.value = true
  metricsError.value = ''
  try {
    const data = await queryOciMetrics({
      tenantId: tid,
      namespace: selectedNamespace.value,
      metricName: selectedMetric.value,
      statistic: selectedStatistic.value,
      resourceId: selectedResourceId.value || undefined,
      compartmentId: selectedInstance.value?.compartmentId || undefined,
      hours: selectedHours.value,
    })
    if (disposed || current !== metricsSeq) return
    metricsData.value = data
    await nextTick()
    renderChart()
  } catch (err: unknown) {
    if (disposed || current !== metricsSeq) return
    metricsError.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to query cloud metrics' : '查询云监控指标失败')
  } finally {
    if (!disposed && current === metricsSeq) metricsLoading.value = false
  }
}

function applyAlarmPreset(preset: 'cpu' | 'mem' | 'net') {
  if (preset === 'cpu') {
    alarmForm.value.displayName = 'High CPU Utilization (>85%)'
    alarmForm.value.namespace = 'oci_computeagent'
    alarmForm.value.query = 'CpuUtilization[5m].mean() > 85'
    alarmForm.value.severity = 'WARNING'
  } else if (preset === 'mem') {
    alarmForm.value.displayName = 'High Memory Utilization (>90%)'
    alarmForm.value.namespace = 'oci_computeagent'
    alarmForm.value.query = 'MemoryUtilization[5m].mean() > 90'
    alarmForm.value.severity = 'CRITICAL'
  } else {
    alarmForm.value.displayName = 'Network Outbound Spike'
    alarmForm.value.namespace = 'oci_computeagent'
    alarmForm.value.query = 'NetworksBytesOut[5m].sum() > 1073741824'
    alarmForm.value.severity = 'WARNING'
  }
}

async function submitCreateAlarm() {
  const tid = tenantId.value
  if (!tid || createAlarmSubmitting.value) return
  const destinations = alarmForm.value.destinationsText
    .split(/[\n,]/)
    .map(s => s.trim())
    .filter(Boolean)
  if (!destinations.length) {
    ElMessage.warning(isEn.value ? 'At least one ONS Topic OCID is required' : '请至少填写一个通知主题 (ONS Topic OCID)')
    return
  }
  createAlarmSubmitting.value = true
  try {
    await createOciAlarm({
      tenantId: tid,
      displayName: alarmForm.value.displayName.trim(),
      namespace: alarmForm.value.namespace.trim() || 'oci_computeagent',
      query: alarmForm.value.query.trim(),
      severity: alarmForm.value.severity,
      pendingDuration: alarmForm.value.pendingDuration,
      body: alarmForm.value.body.trim() || undefined,
      destinations,
      isEnabled: alarmForm.value.isEnabled,
    })
    createAlarmOpen.value = false
    ElMessage.success(isEn.value ? 'Alarm created' : '告警规则已创建')
    void loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Create failed' : '创建告警失败'))
  } finally {
    if (!disposed) createAlarmSubmitting.value = false
  }
}

async function handleToggleAlarm(alarm: OciMonitoringAlarmItem, nextVal: boolean) {
  const tid = tenantId.value
  if (!tid || togglingAlarmId.value) return
  togglingAlarmId.value = alarm.id
  try {
    await toggleOciAlarm({ tenantId: tid, alarmId: alarm.id, isEnabled: nextVal })
    alarm.isEnabled = nextVal
    ElMessage.success(nextVal ? (isEn.value ? 'Alarm enabled' : '告警已启用') : (isEn.value ? 'Alarm disabled' : '告警已停用'))
    void loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Update failed' : '操作失败'))
  } finally {
    if (!disposed) togglingAlarmId.value = ''
  }
}

async function handleSuppress(alarm: OciMonitoringAlarmItem, minutes: number) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await suppressOciAlarm({ tenantId: tid, alarmId: alarm.id, durationMinutes: minutes })
    ElMessage.success(isEn.value ? `Alarm muted for ${minutes} min` : `告警已静默 ${minutes >= 60 ? `${minutes / 60} 小时` : `${minutes} 分钟`}`)
    void loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Mute failed' : '静默失败'))
  }
}

async function handleUnsuppress(alarm: OciMonitoringAlarmItem) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await unsuppressOciAlarm({ tenantId: tid, alarmId: alarm.id })
    ElMessage.success(isEn.value ? 'Suppression removed' : '已解除告警静默')
    void loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Failed' : '解除静默失败'))
  }
}

async function openHistory(alarm: OciMonitoringAlarmItem) {
  const tid = tenantId.value
  if (!tid) return
  historyAlarmTitle.value = alarm.displayName
  historyEntries.value = []
  historyDrawerOpen.value = true
  historyLoading.value = true
  try {
    const res = await getOciAlarmHistory(tid, alarm.id)
    if (!disposed) historyEntries.value = res.entries || []
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Failed to load history' : '加载告警历史失败'))
  } finally {
    if (!disposed) historyLoading.value = false
  }
}

async function handleDeleteAlarm(alarm: OciMonitoringAlarmItem) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete alarm "${alarm.displayName}"?` : `确认删除告警规则「${alarm.displayName}」？`,
      isEn.value ? 'Delete Alarm' : '删除告警规则',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciAlarm({ tenantId: tid, alarmId: alarm.id })
    ElMessage.success(isEn.value ? 'Alarm deleted' : '告警规则已删除')
    void loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除失败'))
  }
}

function handleAlarmMenu(cmd: string, alarm: OciMonitoringAlarmItem) {
  if (cmd === 'mute1h') void handleSuppress(alarm, 60)
  else if (cmd === 'mute24h') void handleSuppress(alarm, 1440)
  else if (cmd === 'unmute') void handleUnsuppress(alarm)
  else if (cmd === 'delete') void handleDeleteAlarm(alarm)
}

watch(tenantId, next => {
  selectedResourceId.value = ''
  if (next) {
    void loadOverview()
    void loadMetrics()
  } else {
    overview.value = null
    metricsData.value = null
  }
}, { immediate: true })

watch(activeTab, async next => {
  if (next === 'metrics') {
    await nextTick()
    renderChart()
  }
})

onBeforeUnmount(() => {
  disposed = true
  resizeObserver?.disconnect()
  chartInst?.dispose()
  chartInst = null
})
</script>

<template>
  <div class="rw-mon-wrap">
    <!-- Top Banner -->
    <header class="rw-mon-banner">
      <div class="rw-mon-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-bell-ring-outline" />
        </div>
        <div>
          <div class="rw-head-title-wrap">
            <h1>{{ t('redwood.nav.cloudMonitoring') }}</h1>
            <span class="rw-pill ok">Always Free · Cloud Telemetry</span>
          </div>
          <p class="rw-mon-sub">
            <span>{{ isEn
              ? 'Agentless cloud-native metrics (CPU, Memory, Network, Disk) and Alarm management with one-click mute and history.'
              : '免安装探针直连云端 Telemetry 监控（每月免费 5 亿数据点），实时查看实例 CPU/内存/网络/磁盘曲线与告警规则状态。' }}</span>
            <span v-if="activeAccountLabel && overview" class="rw-meta-chip rw-mono">
              {{ activeAccountLabel }} · {{ overview.region }}
            </span>
          </p>
        </div>
      </div>

      <div class="rw-mon-actions">
        <button type="button" class="rw-btn rw-btn-sm" :disabled="!tenantId || loading" @click="loadOverview(); loadMetrics()">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': loading || metricsLoading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="!tenantId" @click="createAlarmOpen = true">
          <i class="i-mdi-bell-plus-outline" aria-hidden="true" />
          <span>{{ isEn ? 'Create Alarm' : '创建告警' }}</span>
        </button>
      </div>
    </header>

    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-chart-bell-curve-cumulative rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a Cloud Account & Region in the top bar' : '请先在顶部导航栏选择目标租户与区域' }}</strong>
      <p>{{ isEn ? 'Cloud Telemetry metrics and alarms are scoped per region.' : '切换顶部租户或订阅区域后将自动加载该区域的原生云监控与告警规则。' }}</p>
    </div>

    <template v-else>
      <!-- KPI Strip -->
      <section class="rw-kpi-grid">
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Firing Alarms' : '触发中告警 (FIRING)' }}</div>
          <div class="rw-kpi-value rw-mono" :class="{ 'rw-val-danger': (overview?.summary.firingCount || 0) > 0 }">
            {{ overview ? overview.summary.firingCount : '—' }}
          </div>
          <div class="rw-kpi-sub">{{ isEn ? 'Active alerts requiring attention' : '当前正在告警的规则数' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Healthy Alarms (OK)' : '正常监控中 (OK)' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.okCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? (isEn ? `${overview.summary.totalAlarms} total rules` : `共 ${overview.summary.totalAlarms} 条告警规则`) : '—' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Suppressed / Disabled' : '静默 / 已停用' }}</div>
          <div class="rw-kpi-value rw-mono">
            {{ overview ? `${overview.summary.suppressedCount} / ${overview.summary.disabledCount}` : '—' }}
          </div>
          <div class="rw-kpi-sub">{{ isEn ? 'Muted or paused rules' : '临时静默与暂停评估的规则' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Monitored Instances' : '区域计算实例' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.instanceCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ isEn ? 'Available for agentless metrics' : '可直接按实例筛选云端指标' }}</div>
        </article>
      </section>

      <div v-if="errorMsg" class="rw-err-banner" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ errorMsg }}</span>
        <button type="button" class="rw-btn rw-btn-xs" @click="loadOverview">{{ isEn ? 'Retry' : '重试' }}</button>
      </div>

      <!-- Main Tabbed Workspace -->
      <section class="rw-card">
        <div class="rw-tabs" role="tablist">
          <button type="button" class="rw-tab" :class="{ active: activeTab === 'metrics' }" @click="activeTab = 'metrics'">
            <i class="i-mdi-chart-areaspline" aria-hidden="true" />
            <span>{{ isEn ? 'Cloud Metrics Explorer' : '原生云指标趋势 (Metrics)' }}</span>
          </button>
          <button type="button" class="rw-tab" :class="{ active: activeTab === 'alarms' }" @click="activeTab = 'alarms'">
            <i class="i-mdi-bell-outline" aria-hidden="true" />
            <span>{{ isEn ? 'Alarms & Rules' : '告警规则与状态 (Alarms)' }}</span>
            <span class="rw-tab-cnt rw-mono">{{ overview?.alarms.length || 0 }}</span>
          </button>
        </div>

        <!-- Tab 1: Metrics Explorer -->
        <div v-if="activeTab === 'metrics'" class="rw-metrics-pane" v-loading="metricsLoading">
          <div class="rw-metrics-toolbar">
            <div class="rw-preset-pills">
              <button
                v-for="p in metricPresets"
                :key="p.key"
                type="button"
                class="rw-pill-btn"
                :class="{ active: selectedMetric === p.key }"
                @click="selectMetricPreset(p)"
              >
                {{ isEn ? p.en : p.zh }}
              </button>
            </div>

            <div class="rw-metrics-controls">
              <el-select
                v-model="selectedResourceId"
                clearable
                filterable
                size="small"
                style="width: 220px"
                :placeholder="isEn ? 'All Instances' : '全部实例'"
                @change="loadMetrics"
              >
                <el-option
                  v-for="inst in (overview?.instances || [])"
                  :key="inst.id"
                  :value="inst.id"
                  :label="`${inst.displayName} (${inst.state})`"
                />
              </el-select>

              <el-select v-model="selectedHours" size="small" style="width: 110px" @change="loadMetrics">
                <el-option :value="1" :label="isEn ? 'Last 1h' : '近 1 小时'" />
                <el-option :value="6" :label="isEn ? 'Last 6h' : '近 6 小时'" />
                <el-option :value="24" :label="isEn ? 'Last 24h' : '近 24 小时'" />
                <el-option :value="72" :label="isEn ? 'Last 3d' : '近 3 天'" />
                <el-option :value="168" :label="isEn ? 'Last 7d' : '近 7 天'" />
              </el-select>

              <el-select v-model="selectedStatistic" size="small" style="width: 100px" @change="loadMetrics">
                <el-option value="mean" label="Mean" />
                <el-option value="sum" label="Sum" />
                <el-option value="max" label="Max" />
                <el-option value="p95" label="P95" />
                <el-option value="min" label="Min" />
              </el-select>

              <button type="button" class="rw-btn rw-btn-xs rw-btn-primary" :disabled="metricsLoading" @click="loadMetrics">
                <i class="i-mdi-magnify" aria-hidden="true" />
                <span>{{ isEn ? 'Query' : '查询' }}</span>
              </button>
            </div>
          </div>

          <div v-if="metricsError" class="rw-err-banner rw-pane-err">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ metricsError }}</span>
            <button type="button" class="rw-btn rw-btn-xs" @click="loadMetrics">{{ isEn ? 'Retry' : '重试' }}</button>
          </div>

          <div v-if="metricsData?.query" class="rw-mql-bar">
            <span class="rw-muted">MQL:</span>
            <RedwoodCopyValue :value="metricsData.query" />
          </div>

          <div v-if="!metricsLoading && !(metricsData?.series.length)" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-chart-line-variant rw-empty-ic" aria-hidden="true" />
            <span v-if="selectedInstance?.monitoringDisabled">
              {{ isEn
                ? 'Compute Instance Monitoring is disabled on this instance in cloud settings. Switch to VCN metrics or enable the monitoring agent.'
                : '该实例在云端已关闭计算监控插件（Compute Instance Monitoring），无法采集系统级指标。' }}
            </span>
            <span v-else-if="selectedNamespace === 'oci_computeagent'">
              {{ isEn
                ? 'No compute-agent metrics returned (custom / DD-reinstalled OS without Cloud Agent only emits VCN-layer network telemetry).'
                : '所选时间范围内暂无计算代理监控数据（若实例经过 DD 重装系统或未启用云端监控插件，系统指标将为空，可切换查看免 Agent 的 VCN 网卡流量）。' }}
            </span>
            <span v-else>{{ isEn ? 'No telemetry datapoints returned for this time range.' : '所选时间范围内暂无云端监控数据。' }}</span>
            <button
              v-if="selectedNamespace === 'oci_computeagent'"
              type="button"
              class="rw-btn rw-btn-xs"
              style="margin-top: 6px"
              @click="switchToVcnEgress"
            >
              <i class="i-mdi-swap-horizontal" aria-hidden="true" />
              <span>{{ isEn ? 'Switch to VCN Egress (Agentless)' : '切换到 VCN 网卡出流量（免 Agent）' }}</span>
            </button>
          </div>

          <template v-else>
            <div ref="chartEl" class="rw-chart-box" />

            <div v-if="metricsData?.series.length" class="rw-table-wrap rw-stats-wrap">
              <table class="rw-data-table rw-compact-table">
                <thead>
                  <tr>
                    <th>{{ isEn ? 'Instance / Series' : '实例 / 指标序列' }}</th>
                    <th class="num">{{ isEn ? 'Latest' : '最新值' }}</th>
                    <th class="num">{{ isEn ? 'Average' : '平均值' }}</th>
                    <th class="num">{{ isEn ? 'Peak Max' : '峰值' }}</th>
                    <th class="num">{{ isEn ? 'Datapoints' : '采样点数' }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(s, idx) in metricsData.series" :key="`${s.label}-${idx}`">
                    <td class="rw-mono rw-strong">{{ s.label }}</td>
                    <td class="rw-mono num">{{ formatMetricVal(s.latest, s.unit) }}</td>
                    <td class="rw-mono num">{{ formatMetricVal(s.avg, s.unit) }}</td>
                    <td class="rw-mono num">{{ formatMetricVal(s.max, s.unit) }}</td>
                    <td class="rw-mono num">{{ s.points.length }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>
        </div>

        <!-- Tab 2: Alarms Table -->
        <div v-else class="rw-alarms-pane" v-loading="loading">
          <div class="rw-alarms-toolbar">
            <div class="rw-seg-pills">
              <button type="button" class="rw-seg-btn" :class="{ active: alarmStatusFilter === 'all' }" @click="alarmStatusFilter = 'all'">
                {{ isEn ? 'All' : '全部' }}
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: alarmStatusFilter === 'firing' }" @click="alarmStatusFilter = 'firing'">
                {{ isEn ? 'Firing' : '触发中' }}
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: alarmStatusFilter === 'ok' }" @click="alarmStatusFilter = 'ok'">
                OK
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: alarmStatusFilter === 'suppressed' }" @click="alarmStatusFilter = 'suppressed'">
                {{ isEn ? 'Muted' : '已静默' }}
              </button>
              <button type="button" class="rw-seg-btn" :class="{ active: alarmStatusFilter === 'disabled' }" @click="alarmStatusFilter = 'disabled'">
                {{ isEn ? 'Disabled' : '已停用' }}
              </button>
            </div>

            <div class="rw-search-box">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input v-model="alarmKeyword" type="search" :placeholder="isEn ? 'Search alarm name or MQL…' : '搜索告警名称或 MQL 表达式…'" />
            </div>
          </div>

          <div v-if="!loading && !filteredAlarms.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-bell-off-outline rw-empty-ic" aria-hidden="true" />
            <span>{{ isEn ? 'No alarms match the current filter.' : '当前区域暂无符合条件的告警规则。' }}</span>
          </div>

          <div v-else class="rw-table-wrap">
            <table class="rw-data-table">
              <thead>
                <tr>
                  <th>{{ isEn ? 'Alarm Name / ID' : '告警名称 / OCID' }}</th>
                  <th>{{ isEn ? 'Status' : '实时状态' }}</th>
                  <th>{{ isEn ? 'Severity' : '级别' }}</th>
                  <th>{{ isEn ? 'MQL Condition' : 'MQL 表达式' }}</th>
                  <th>{{ isEn ? 'Enabled' : '启停' }}</th>
                  <th class="act">{{ isEn ? 'Actions' : '操作' }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="alarm in filteredAlarms" :key="alarm.id">
                  <td>
                    <div class="rw-alarm-name-cell">
                      <span class="rw-strong">{{ alarm.displayName }}</span>
                      <RedwoodCopyValue :value="alarm.id" compact :head-chars="12" :tail-chars="6" />
                    </div>
                  </td>
                  <td class="rw-nowrap">
                    <span class="rw-pill" :class="alarmStatusTone(alarm)">{{ alarmStatusLabel(alarm) }}</span>
                    <div v-if="alarm.suppressed && alarm.suppressUntil" class="rw-sub-note rw-mono">
                      → {{ formatDate(alarm.suppressUntil) }}
                    </div>
                  </td>
                  <td class="rw-nowrap">
                    <span class="rw-pill" :class="severityTone(alarm.severity)">{{ alarm.severity }}</span>
                  </td>
                  <td>
                    <div class="rw-mql-cell rw-mono" :title="alarm.query">{{ alarm.query }}</div>
                    <div class="rw-sub-note rw-mono">{{ alarm.namespace }}</div>
                  </td>
                  <td>
                    <el-switch
                      :model-value="alarm.isEnabled"
                      :loading="togglingAlarmId === alarm.id"
                      @change="(val) => handleToggleAlarm(alarm, Boolean(val))"
                    />
                  </td>
                  <td class="act">
                    <div class="rw-row-acts">
                      <button type="button" class="rw-btn rw-btn-xs" @click="openHistory(alarm)">
                        <i class="i-mdi-history" aria-hidden="true" />
                        <span>{{ isEn ? 'History' : '历史' }}</span>
                      </button>
                      <el-dropdown trigger="click" @command="(cmd: string) => handleAlarmMenu(cmd, alarm)">
                        <button type="button" class="rw-btn rw-btn-xs">
                          <span>{{ isEn ? 'More' : '更多' }}</span>
                          <i class="i-mdi-chevron-down" aria-hidden="true" />
                        </button>
                        <template #dropdown>
                          <el-dropdown-menu>
                            <el-dropdown-item command="mute1h">{{ isEn ? 'Mute 1 Hour' : '静默 1 小时' }}</el-dropdown-item>
                            <el-dropdown-item command="mute24h">{{ isEn ? 'Mute 24 Hours' : '静默 24 小时' }}</el-dropdown-item>
                            <el-dropdown-item v-if="alarm.suppressed" command="unmute">{{ isEn ? 'Remove Mute' : '立即解除静默' }}</el-dropdown-item>
                            <el-dropdown-item command="delete" divided>
                              <span class="rw-danger-text">{{ isEn ? 'Delete Alarm' : '删除告警' }}</span>
                            </el-dropdown-item>
                          </el-dropdown-menu>
                        </template>
                      </el-dropdown>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>
    </template>

    <!-- Create Alarm Drawer -->
    <el-drawer v-model="createAlarmOpen" direction="rtl" size="520px" append-to-body :title="isEn ? 'Create Cloud Alarm' : '创建云监控告警规则'">
      <form class="rw-drawer-form" @submit.prevent="submitCreateAlarm">
        <div class="rw-preset-row">
          <span class="rw-muted">{{ isEn ? 'Quick Templates:' : '常用模板：' }}</span>
          <button type="button" class="rw-btn rw-btn-xs" @click="applyAlarmPreset('cpu')">CPU &gt; 85%</button>
          <button type="button" class="rw-btn rw-btn-xs" @click="applyAlarmPreset('mem')">Memory &gt; 90%</button>
          <button type="button" class="rw-btn rw-btn-xs" @click="applyAlarmPreset('net')">Net Out &gt; 1GB/5m</button>
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'Alarm Name *' : '告警名称 *' }}</label>
          <el-input v-model="alarmForm.displayName" :disabled="createAlarmSubmitting" />
        </div>

        <div class="rw-form-row">
          <div class="rw-field">
            <label>{{ isEn ? 'Namespace' : '指标命名空间' }}</label>
            <el-input v-model="alarmForm.namespace" :disabled="createAlarmSubmitting" />
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'Severity' : '告警级别' }}</label>
            <el-select v-model="alarmForm.severity" style="width: 100%">
              <el-option value="CRITICAL" label="CRITICAL" />
              <el-option value="ERROR" label="ERROR" />
              <el-option value="WARNING" label="WARNING" />
              <el-option value="INFO" label="INFO" />
            </el-select>
          </div>
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'MQL Query *' : 'MQL 触发条件表达式 *' }}</label>
          <el-input v-model="alarmForm.query" type="textarea" :rows="2" :disabled="createAlarmSubmitting" />
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'Pending Duration' : '持续触发时长 (ISO-8601)' }}</label>
          <el-select v-model="alarmForm.pendingDuration" style="width: 100%">
            <el-option value="PT1M" :label="isEn ? '1 Minute (PT1M)' : '持续 1 分钟 (PT1M)'" />
            <el-option value="PT5M" :label="isEn ? '5 Minutes (PT5M)' : '持续 5 分钟 (PT5M)'" />
            <el-option value="PT15M" :label="isEn ? '15 Minutes (PT15M)' : '持续 15 分钟 (PT15M)'" />
          </el-select>
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'ONS Notification Topic OCID(s) *' : '通知主题 ONS Topic OCID（必填，多个逗号或换行分隔）*' }}</label>
          <el-input
            v-model="alarmForm.destinationsText"
            type="textarea"
            :rows="2"
            placeholder="ocid1.onstopic.oc1..."
            :disabled="createAlarmSubmitting"
          />
        </div>

        <div class="rw-field">
          <label>{{ isEn ? 'Notification Body (optional)' : '告警正文备注（可选）' }}</label>
          <el-input v-model="alarmForm.body" type="textarea" :rows="2" :disabled="createAlarmSubmitting" />
        </div>

        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="createAlarmSubmitting" @click="createAlarmOpen = false">
            {{ isEn ? 'Cancel' : '取消' }}
          </button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="createAlarmSubmitting">
            {{ createAlarmSubmitting ? (isEn ? 'Creating…' : '创建中…') : (isEn ? 'Create Alarm' : '确认创建') }}
          </button>
        </div>
      </form>
    </el-drawer>

    <!-- Alarm History Drawer -->
    <el-drawer v-model="historyDrawerOpen" direction="rtl" size="500px" append-to-body :title="`${isEn ? 'Alarm History' : '告警触发历史'} · ${historyAlarmTitle}`">
      <div class="rw-history-body" v-loading="historyLoading">
        <div v-if="!historyLoading && !historyEntries.length" class="rw-sub-empty">
          {{ isEn ? 'No state transition history recorded yet.' : '暂无告警状态变更记录。' }}
        </div>
        <ul v-else class="rw-history-list">
          <li v-for="(entry, idx) in historyEntries" :key="idx" class="rw-history-item">
            <div class="rw-history-time rw-mono">{{ formatDate(entry.timestamp) }}</div>
            <div class="rw-history-summary">{{ entry.summary || entry.alarmSummary || '—' }}</div>
          </li>
        </ul>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-mon-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-mon-banner {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
}
.rw-mon-title-group { display: flex; align-items: flex-start; gap: 14px; min-width: 0; flex: 1; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-mon-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-mon-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; line-height: 1.5; }
.rw-meta-chip {
  display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-mon-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card { padding: 14px 16px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface); display: flex; flex-direction: column; gap: 6px; }
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-val-danger { color: #c43625; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); }

.rw-err-banner {
  display: flex; align-items: center; gap: 8px; padding: 10px 14px; border-radius: 4px;
  border: 1px solid rgba(196, 54, 37, 0.3); background: rgba(196, 54, 37, 0.06); color: #c43625; font-size: 13px;
}
.rw-err-banner > span { flex: 1; }
.rw-pane-err { margin: 12px 16px; }

.rw-card { border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface); display: flex; flex-direction: column; min-width: 0; overflow: hidden; }
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 48px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); }

.rw-tabs { display: flex; align-items: center; gap: 4px; padding: 0 16px; border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); }
.rw-tab {
  display: inline-flex; align-items: center; gap: 6px; padding: 11px 14px; border: 0; border-bottom: 2px solid transparent;
  background: transparent; color: var(--rw-text-2); font: inherit; font-size: 13px; font-weight: 600; cursor: pointer;
}
.rw-tab.active { color: var(--rw-pine); border-bottom-color: var(--rw-pine); }
.rw-tab-cnt { padding: 0 6px; border-radius: 999px; font-size: 11px; line-height: 18px; background: var(--rw-surface); border: 1px solid var(--rw-border); }

.rw-metrics-pane { display: flex; flex-direction: column; min-height: 420px; }
.rw-metrics-toolbar {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider);
}
.rw-preset-pills { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-pill-btn {
  padding: 4px 10px; border-radius: 4px; border: 1px solid var(--rw-border); background: var(--rw-surface);
  color: var(--rw-text-2); font: inherit; font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-pill-btn.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-metrics-controls { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-mql-bar {
  display: flex; align-items: center; gap: 8px; padding: 8px 16px; font-size: 12px;
  border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-chart-box { width: 100%; height: 320px; padding: 12px 16px 4px; box-sizing: border-box; }
.rw-stats-wrap { border-top: 1px solid var(--rw-divider); }

.rw-alarms-pane { display: flex; flex-direction: column; min-height: 360px; }
.rw-alarms-toolbar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider);
}
.rw-seg-pills { display: inline-flex; border: 1px solid var(--rw-border); border-radius: 4px; overflow: hidden; }
.rw-seg-btn { border: 0; background: transparent; color: var(--rw-text-2); padding: 4px 10px; font: inherit; font-size: 12px; font-weight: 600; cursor: pointer; }
.rw-seg-btn.active { background: var(--rw-pine); color: #fff; }
.rw-search-box { display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); }
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 200px; outline: none; }

.rw-table-wrap { flex: 1; overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th { text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-2); border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap; }
.rw-data-table td { padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle; }
.rw-data-table .num { text-align: right; white-space: nowrap; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-compact-table th, .rw-compact-table td { padding: 8px 14px; font-size: 12.5px; }
.rw-alarm-name-cell { display: flex; flex-direction: column; gap: 3px; }
.rw-mql-cell { max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-size: 12px; }
.rw-sub-note { font-size: 11px; color: var(--rw-text-muted); margin-top: 2px; }
.rw-strong { font-weight: 600; }
.rw-nowrap { white-space: nowrap; }
.rw-row-acts { display: inline-flex; align-items: center; gap: 6px; }

.rw-pill { display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600; white-space: nowrap; border: 1px solid var(--rw-border); background: var(--rw-surface); color: var(--rw-text-2); }
.rw-pill.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-pill.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-pill.danger { border-color: rgba(196, 54, 37, 0.35); background: rgba(196, 54, 37, 0.1); color: #c43625; }
.rw-danger-text { color: #c43625; }

.rw-btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text); font: inherit; font-weight: 600; cursor: pointer; white-space: nowrap; }
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 32px; padding: 0 12px; font-size: 13px; }
.rw-btn-xs { height: 26px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 36px 16px; color: var(--rw-text-muted); font-size: 13px; }
.rw-sub-empty-col { flex-direction: column; gap: 10px; text-align: center; }
.rw-empty-lg { padding: 52px 18px; }
.rw-empty-ic { font-size: 32px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-drawer-form { display: flex; flex-direction: column; gap: 14px; }
.rw-preset-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; font-size: 12px; }
.rw-form-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field label { font-size: 13px; font-weight: 600; color: var(--rw-text); }
.rw-drawer-foot { display: flex; align-items: center; justify-content: flex-end; gap: 8px; padding-top: 12px; border-top: 1px solid var(--rw-divider); }

.rw-history-body { min-height: 200px; }
.rw-history-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 10px; }
.rw-history-item { padding: 10px 12px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-banner); display: flex; flex-direction: column; gap: 4px; }
.rw-history-time { font-size: 11.5px; color: var(--rw-text-muted); }
.rw-history-summary { font-size: 13px; color: var(--rw-text); line-height: 1.5; }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
