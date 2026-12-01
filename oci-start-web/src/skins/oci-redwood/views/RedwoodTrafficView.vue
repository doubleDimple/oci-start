<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { isAxiosError, isCancel } from 'axios'
import * as echarts from 'echarts'
import {
  aggregateTraffic,
  getTrafficAlert,
  getTrafficRegions,
  queryTenantTraffic,
  TrafficResponseError,
  type TrafficAlert,
  type TrafficPoint,
  type TrafficQuery,
  type TrafficRegion,
  type TrafficSample,
} from '@/api/tenantTraffic'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type Preset = 'today' | '7d' | 'month' | 'custom'

interface InstanceTrafficSummary {
  id: string
  name: string
  publicIp: string
  ingressBytes: number
  egressBytes: number
  totalBytes: number
  points: TrafficPoint[]
}

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')
const language = computed(() => (isEn.value ? 'en-US' : 'zh-CN'))
const numFmt = computed(() => new Intl.NumberFormat(language.value, { maximumFractionDigits: 2 }))

// Resolve parent account ID (for listing all subscribed regions) and exact target region ID from topbar/route
const routeTenantId = computed(() => (typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''))
const parentAccountId = computed(() => scope.activeAccountId || routeTenantId.value)
const effectiveTargetId = computed(() => scope.effectiveTenantId || routeTenantId.value)

const activeAccountTitle = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return parentAccountId.value ? `#${parentAccountId.value}` : ''
})

const regions = ref<TrafficRegion[]>([])
const selectedRegions = ref<string[]>([])
const preset = ref<Preset>('month')
const customDates = ref<[string, string] | null>(null)
const chartType = ref<'line' | 'bar'>('line')

const regionsLoading = ref(false)
const loading = ref(false)
const errorMsg = ref('')
const validationMsg = ref('')
const samples = ref<TrafficSample[]>([])
const resultQuery = ref<TrafficQuery | null>(null)
const updatedAt = ref<Date | null>(null)
const alertConfig = ref<TrafficAlert | null>(null)
const thresholdGB = ref(10240)
const thresholdSource = ref<'configured' | 'default' | 'failed'>('default')

// Instance trend drawer
const instanceDrawerOpen = ref(false)
const activeInstance = ref<InstanceTrafficSummary | null>(null)
const mainChartEl = ref<HTMLElement | null>(null)
const drawerChartEl = ref<HTMLElement | null>(null)
let mainChart: echarts.ECharts | null = null
let drawerChart: echarts.ECharts | null = null
let mainResizeObs: ResizeObserver | null = null
let drawerResizeObs: ResizeObserver | null = null

let contextCtrl: AbortController | null = null
let queryCtrl: AbortController | null = null
let contextSeq = 0
let querySeq = 0
let disposed = false

const sortedRegions = computed(() =>
  [...regions.value].sort((a, b) => regionLabel(a).localeCompare(regionLabel(b), language.value)),
)

const allPoints = computed(() => aggregateTraffic(samples.value))
const hasTraffic = computed(() => resultQuery.value !== null && samples.value.length > 0)
const ingressBytes = computed(() => samples.value.reduce((sum, r) => sum + r.ingressBytes, 0))
const egressBytes = computed(() => samples.value.reduce((sum, r) => sum + r.egressBytes, 0))
const totalBytes = computed(() => ingressBytes.value + egressBytes.value)

const thresholdBytes = computed(() => thresholdGB.value * 1024 ** 3)
const egressRatio = computed(() => (thresholdBytes.value > 0 ? egressBytes.value / thresholdBytes.value : 0))
const egressPercent = computed(() => Math.min(100, Math.round(egressRatio.value * 1000) / 10))
const totalRatio = computed(() => (thresholdBytes.value > 0 ? totalBytes.value / thresholdBytes.value : 0))
const remainingEgressBytes = computed(() => Math.max(thresholdBytes.value - egressBytes.value, 0))

const dailyAvgBytes = computed(() => {
  const days = Math.max(1, allPoints.value.length)
  return totalBytes.value / days
})

const thresholdLabel = computed(() =>
  thresholdGB.value >= 1024
    ? `${numFmt.value.format(thresholdGB.value / 1024)} TB`
    : `${numFmt.value.format(thresholdGB.value)} GB`,
)

const instanceSummaries = computed<InstanceTrafficSummary[]>(() => {
  const grouped = new Map<string, TrafficSample[]>()
  for (const s of samples.value) {
    const arr = grouped.get(s.instanceId) ?? []
    arr.push(s)
    grouped.set(s.instanceId, arr)
  }
  return [...grouped.entries()]
    .map(([id, items]) => {
      const ing = items.reduce((acc, i) => acc + i.ingressBytes, 0)
      const eg = items.reduce((acc, i) => acc + i.egressBytes, 0)
      return {
        id,
        name: items.find(i => i.instanceName)?.instanceName || t('tenantTraffic.unknownInstance'),
        publicIp: items.find(i => i.publicIp)?.publicIp || '',
        ingressBytes: ing,
        egressBytes: eg,
        totalBytes: ing + eg,
        points: aggregateTraffic(items),
      }
    })
    .sort((a, b) => b.totalBytes - a.totalBytes)
})

const maxInstanceTotal = computed(() => Math.max(1, ...instanceSummaries.value.map(i => i.totalBytes)))

const allRegionsSelected = computed(
  () => regions.value.length > 0 && selectedRegions.value.length === regions.value.length,
)

function regionLabel(region: TrafficRegion) {
  return region.region || t('tenantTraffic.regionFallback', { id: region.id })
}

function localDate(date: Date) {
  return `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}-${String(date.getDate()).padStart(2, '0')}`
}

function parseUtcDate(value: string) {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return NaN
  const [y, m, d] = value.split('-').map(Number)
  const ts = Date.UTC(y!, m! - 1, d!)
  return new Date(ts).toISOString().slice(0, 10) === value ? ts : NaN
}

function formatSmartBytes(bytesVal: number | null | undefined) {
  if (bytesVal == null || !Number.isFinite(bytesVal) || bytesVal < 0) return '—'
  if (bytesVal === 0) return '0 GB'
  const tb = 1024 ** 4
  const gb = 1024 ** 3
  const mb = 1024 ** 2
  if (bytesVal >= tb) return `${numFmt.value.format(bytesVal / tb)} TB`
  if (bytesVal >= gb) return `${numFmt.value.format(bytesVal / gb)} GB`
  return `${numFmt.value.format(bytesVal / mb)} MB`
}

function formatPercent(ratioVal: number) {
  return `${(ratioVal * 100).toFixed(1)}%`
}

function formatShortDate(tp: string) {
  const day = tp.slice(0, 10)
  return day.length === 10 ? day.slice(5) : tp
}

function errorMessage(cause: unknown): string {
  if (cause instanceof TrafficResponseError) return t('tenantTraffic.responseInvalid')
  const err = cause as { message?: string; msg?: string; response?: { data?: { message?: string; msg?: string } } }
  return err?.response?.data?.message
    || err?.response?.data?.msg
    || err?.msg
    || (!isAxiosError(cause) && err?.message ? err.message : '')
    || t('tenantTraffic.requestFailed')
}

function applyAlert(alert: TrafficAlert | null) {
  alertConfig.value = alert
  const th = Number(alert?.threshold)
  const valid = Number.isFinite(th) && th > 0
  thresholdGB.value = valid ? th : 10240
  thresholdSource.value = valid ? 'configured' : 'default'
}

function selectPreset(next: Preset) {
  preset.value = next
  validationMsg.value = ''
  if (next === 'custom') {
    if (!customDates.value) {
      const now = new Date()
      const start = new Date(now.getFullYear(), now.getMonth(), 1)
      customDates.value = [localDate(start), localDate(now)]
    }
    return
  }
  if (selectedRegions.value.length > 0) {
    void runQuery()
  }
}

function toggleRegionChip(id: string) {
  validationMsg.value = ''
  const idx = selectedRegions.value.indexOf(id)
  if (idx >= 0) {
    if (selectedRegions.value.length === 1) return // Keep at least 1 selected
    selectedRegions.value = selectedRegions.value.filter(r => r !== id)
  } else {
    selectedRegions.value = [...selectedRegions.value, id]
  }
  void runQuery()
}

function selectAllRegions() {
  if (!regions.value.length) return
  validationMsg.value = ''
  selectedRegions.value = regions.value.map(r => r.id)
  void runQuery()
}

function buildQuery(): TrafficQuery | null {
  validationMsg.value = ''
  if (!selectedRegions.value.length) {
    validationMsg.value = t('tenantTraffic.selectRequired')
    return null
  }
  const today = new Date()
  const endDate = localDate(today)
  let startDate = endDate
  if (preset.value === 'today') {
    startDate = endDate
  } else if (preset.value === '7d') {
    const start = new Date(today.getTime() - 6 * 86400_000)
    startDate = localDate(start)
  } else if (preset.value === 'month') {
    startDate = localDate(new Date(today.getFullYear(), today.getMonth(), 1))
  } else {
    if (!customDates.value?.[0] || !customDates.value?.[1]) {
      validationMsg.value = t('tenantTraffic.dateRequired')
      return null
    }
    startDate = customDates.value[0]
    const customEnd = customDates.value[1]
    const sTs = parseUtcDate(startDate)
    const eTs = parseUtcDate(customEnd)
    if (!Number.isFinite(sTs) || !Number.isFinite(eTs)) {
      validationMsg.value = t('tenantTraffic.dateRequired')
      return null
    }
    if (sTs > eTs) {
      validationMsg.value = t('tenantTraffic.dateOrder')
      return null
    }
    if ((eTs - sTs) / 86400_000 > 90) {
      validationMsg.value = t('tenantTraffic.dateRange')
      return null
    }
    return { tenantIds: [...selectedRegions.value], startDate, endDate: customEnd, period: '1d' }
  }
  return { tenantIds: [...selectedRegions.value], startDate, endDate, period: '1d' }
}

function renderEChart(
  el: HTMLElement | null,
  existing: echarts.ECharts | null,
  points: TrafficPoint[],
  unitMode: 'GB' | 'MB',
  mode: 'line' | 'bar',
): echarts.ECharts | null {
  if (!el) return existing
  const chart = existing || echarts.init(el)
  if (!points.length) {
    chart.clear()
    return chart
  }
  const divisor = unitMode === 'GB' ? 1024 ** 3 : 1024 ** 2
  const labels = points.map(p => formatShortDate(p.timePoint))
  const inSeries = points.map(p => Number((p.ingressBytes / divisor).toFixed(2)))
  const outSeries = points.map(p => Number((p.egressBytes / divisor).toFixed(2)))
  const totSeries = points.map(p => Number(((p.ingressBytes + p.egressBytes) / divisor).toFixed(2)))

  chart.setOption({
    tooltip: {
      trigger: 'axis',
      backgroundColor: '#312d2a',
      borderColor: '#312d2a',
      textStyle: { color: '#f7f5f2', fontSize: 12 },
      valueFormatter: (val: unknown) => `${val} ${unitMode}`,
    },
    legend: {
      bottom: 0,
      icon: 'roundRect',
      itemWidth: 12,
      itemHeight: 8,
      textStyle: { color: '#5c5853', fontSize: 12 },
    },
    grid: { top: 24, right: 20, bottom: 38, left: 16, containLabel: true },
    xAxis: {
      type: 'category',
      data: labels,
      axisLine: { lineStyle: { color: '#d4d0ca' } },
      axisLabel: { color: '#6e6a65', fontSize: 11.5 },
    },
    yAxis: {
      type: 'value',
      name: unitMode,
      nameTextStyle: { color: '#6e6a65', fontSize: 11.5, padding: [0, 0, 0, 4] },
      splitLine: { lineStyle: { color: '#ece9e4' } },
      axisLabel: { color: '#6e6a65', fontSize: 11.5 },
    },
    series: mode === 'bar'
      ? [
          {
            name: isEn.value ? 'Egress (Outbound)' : '出站流量',
            type: 'bar',
            stack: 'io',
            barMaxWidth: 28,
            itemStyle: { color: '#00688c', borderRadius: [0, 0, 0, 0] },
            data: outSeries,
          },
          {
            name: isEn.value ? 'Ingress (Inbound)' : '入站流量',
            type: 'bar',
            stack: 'io',
            barMaxWidth: 28,
            itemStyle: { color: '#2b8a6d', borderRadius: [3, 3, 0, 0] },
            data: inSeries,
          },
        ]
      : [
          {
            name: isEn.value ? 'Egress (Outbound)' : '出站流量',
            type: 'line',
            smooth: 0.25,
            showSymbol: points.length <= 15,
            lineStyle: { width: 2.2, color: '#00688c' },
            itemStyle: { color: '#00688c' },
            areaStyle: { color: 'rgba(0, 104, 140, 0.12)' },
            data: outSeries,
          },
          {
            name: isEn.value ? 'Ingress (Inbound)' : '入站流量',
            type: 'line',
            smooth: 0.25,
            showSymbol: points.length <= 15,
            lineStyle: { width: 2, color: '#2b8a6d' },
            itemStyle: { color: '#2b8a6d' },
            areaStyle: { color: 'rgba(43, 138, 109, 0.08)' },
            data: inSeries,
          },
          {
            name: isEn.value ? 'Total Traffic' : '总流量',
            type: 'line',
            smooth: 0.25,
            showSymbol: false,
            lineStyle: { width: 1.5, type: 'dashed', color: '#7a746e' },
            itemStyle: { color: '#7a746e' },
            data: totSeries,
          },
        ],
  }, true)
  return chart
}

async function syncMainChart() {
  await nextTick()
  if (!mainChartEl.value) return
  if (!mainResizeObs) {
    mainResizeObs = new ResizeObserver(() => mainChart?.resize())
    mainResizeObs.observe(mainChartEl.value)
  }
  mainChart = renderEChart(mainChartEl.value, mainChart, allPoints.value, 'GB', chartType.value)
}

async function openInstanceTrend(inst: InstanceTrafficSummary) {
  activeInstance.value = inst
  instanceDrawerOpen.value = true
  await nextTick()
  if (!drawerChartEl.value) return
  if (!drawerResizeObs) {
    drawerResizeObs = new ResizeObserver(() => drawerChart?.resize())
    drawerResizeObs.observe(drawerChartEl.value)
  }
  const useGb = inst.totalBytes >= 2 * 1024 ** 3
  drawerChart = renderEChart(drawerChartEl.value, drawerChart, inst.points, useGb ? 'GB' : 'MB', 'bar')
}

async function runQuery() {
  const req = buildQuery()
  if (!req) return
  const myQuerySeq = ++querySeq
  const myCtxSeq = contextSeq
  queryCtrl?.abort()
  queryCtrl = new AbortController()
  loading.value = true
  errorMsg.value = ''
  try {
    const data = await queryTenantTraffic(req, queryCtrl.signal)
    if (disposed || myQuerySeq !== querySeq || myCtxSeq !== contextSeq) return
    samples.value = data
    resultQuery.value = req
    updatedAt.value = new Date()
    await syncMainChart()
  } catch (err) {
    if (disposed || myQuerySeq !== querySeq || myCtxSeq !== contextSeq || isCancel(err)) return
    errorMsg.value = errorMessage(err)
  } finally {
    if (!disposed && myQuerySeq === querySeq && myCtxSeq === contextSeq) {
      loading.value = false
    }
  }
}

function applyScopeRegionSelection() {
  if (!regions.value.length) {
    selectedRegions.value = []
    return
  }
  const target = effectiveTargetId.value
  const activeRegionId = scope.activeRegionId
  if (activeRegionId && regions.value.some(r => r.id === activeRegionId)) {
    selectedRegions.value = [activeRegionId]
  } else if (target && regions.value.some(r => r.id === target)) {
    // When topbar is on "All Subscribed Regions" (activeRegionId is null), query all regions cleanly
    selectedRegions.value = scope.activeAccountId && !scope.activeRegionId
      ? regions.value.map(r => r.id)
      : [target]
  } else {
    selectedRegions.value = regions.value.map(r => r.id)
  }
}

async function initializeAccount() {
  const pid = parentAccountId.value
  const myCtx = ++contextSeq
  ++querySeq
  contextCtrl?.abort()
  queryCtrl?.abort()
  contextCtrl = new AbortController()

  regions.value = []
  selectedRegions.value = []
  samples.value = []
  resultQuery.value = null
  updatedAt.value = null
  errorMsg.value = ''
  validationMsg.value = ''
  loading.value = false

  if (!pid) {
    regionsLoading.value = false
    return
  }

  regionsLoading.value = true
  try {
    const [regRes, alertRes] = await Promise.allSettled([
      getTrafficRegions(pid, contextCtrl.signal),
      getTrafficAlert(pid, contextCtrl.signal),
    ])
    if (disposed || myCtx !== contextSeq) return

    if (alertRes.status === 'fulfilled') {
      applyAlert(alertRes.value)
    } else if (!isCancel(alertRes.reason)) {
      thresholdGB.value = 10240
      thresholdSource.value = 'failed'
    }

    if (regRes.status === 'fulfilled') {
      regions.value = regRes.value
      applyScopeRegionSelection()
    } else if (!isCancel(regRes.reason)) {
      errorMsg.value = errorMessage(regRes.reason)
    }
  } finally {
    if (!disposed && myCtx === contextSeq) {
      regionsLoading.value = false
    }
  }

  if (!disposed && myCtx === contextSeq && selectedRegions.value.length > 0) {
    void runQuery()
  }
}

function goInstanceDetail(inst: InstanceTrafficSummary) {
  const tid = effectiveTargetId.value || parentAccountId.value
  void router.push({
    path: `/redwood/instance/${encodeURIComponent(inst.id)}`,
    query: tid ? { tenantId: tid, cloudType: '1' } : undefined,
  })
}

watch(parentAccountId, () => {
  void initializeAccount()
}, { immediate: true })

// Smoothly react when user switches region in topbar within the same account
watch(
  () => scope.activeRegionId,
  () => {
    if (!regions.value.length || regionsLoading.value) return
    applyScopeRegionSelection()
    if (selectedRegions.value.length > 0) {
      void runQuery()
    }
  },
)

watch(chartType, () => {
  void syncMainChart()
})

onBeforeUnmount(() => {
  disposed = true
  contextCtrl?.abort()
  queryCtrl?.abort()
  mainResizeObs?.disconnect()
  drawerResizeObs?.disconnect()
  mainChart?.dispose()
  drawerChart?.dispose()
})
</script>

<template>
  <div class="rw-trf-wrap">
    <!-- Top Redwood Resource Banner -->
    <header class="rw-trf-banner">
      <div class="rw-trf-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-chart-bar" />
        </div>
        <div>
          <div class="rw-head-title-wrap">
            <h1>{{ t('redwood.nav.tenantTraffic') }}</h1>
            <span class="rw-pill ok">Always Free · 10 TB/月出站</span>
          </div>
          <p class="rw-trf-sub">
            <span>{{ isEn
              ? 'Aggregated UTC inbound/outbound bandwidth metrics across subscribed regions and instances with threshold tracking.'
              : '按 UTC 日期统计当前账号与区域的公网入站/出站流量趋势及实例用量排行，实时对照 10 TB 免费出站额度与预警阈值。' }}</span>
            <span v-if="activeAccountTitle" class="rw-meta-chip rw-mono">
              {{ activeAccountTitle }}
              <template v-if="scope.activeRegion?.region"> · {{ scope.activeRegion.region }}</template>
              <template v-else-if="regions.length"> · {{ isEn ? `All ${regions.length} Regions` : `全部 ${regions.length} 个区域` }}</template>
            </span>
          </p>
        </div>
      </div>

      <div class="rw-trf-actions">
        <div class="rw-seg-pills" role="group" :aria-label="t('tenantTraffic.range')">
          <button type="button" class="rw-seg-btn" :class="{ active: preset === 'today' }" :disabled="loading" @click="selectPreset('today')">
            {{ isEn ? 'Today' : '今天' }}
          </button>
          <button type="button" class="rw-seg-btn" :class="{ active: preset === '7d' }" :disabled="loading" @click="selectPreset('7d')">
            {{ isEn ? '7 Days' : '近 7 天' }}
          </button>
          <button type="button" class="rw-seg-btn" :class="{ active: preset === 'month' }" :disabled="loading" @click="selectPreset('month')">
            {{ isEn ? 'This Month' : '本月' }}
          </button>
          <button type="button" class="rw-seg-btn" :class="{ active: preset === 'custom' }" :disabled="loading" @click="selectPreset('custom')">
            {{ isEn ? 'Custom' : '自定义' }}
          </button>
        </div>

        <el-date-picker
          v-if="preset === 'custom'"
          v-model="customDates"
          type="daterange"
          size="small"
          value-format="YYYY-MM-DD"
          :start-placeholder="t('tenantTraffic.startDate')"
          :end-placeholder="t('tenantTraffic.endDate')"
          style="width: 240px"
          :disabled="loading"
        />

        <button
          type="button"
          class="rw-btn rw-btn-sm rw-btn-primary"
          :disabled="!parentAccountId || loading || regionsLoading"
          @click="runQuery"
        >
          <i class="i-mdi-refresh" :class="{ 'rw-spin': loading || regionsLoading }" aria-hidden="true" />
          <span>{{ loading ? (isEn ? 'Loading…' : '查询中…') : (isEn ? 'Query' : '查询刷新') }}</span>
        </button>
      </div>
    </header>

    <!-- No Account Selected Prompt -->
    <div v-if="!parentAccountId" class="rw-card rw-empty-card">
      <i class="i-mdi-chart-timeline-variant rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a Cloud Account in the top bar' : '请先在顶部导航栏选择目标租户' }}</strong>
      <p>{{ isEn ? 'Switching the account or region in the top bar automatically queries its bandwidth usage.' : '在顶栏选定账号或区域后，此处将自动联动拉取该区域的出站与入站流量数据。' }}</p>
    </div>

    <template v-else>
      <!-- Region Quick-Filter Strip -->
      <section class="rw-region-strip" v-loading="regionsLoading">
        <span class="rw-strip-label">{{ isEn ? 'Regions:' : '统计区域：' }}</span>
        <div class="rw-region-chips">
          <button
            v-if="regions.length > 1"
            type="button"
            class="rw-chip-btn"
            :class="{ active: allRegionsSelected }"
            :disabled="loading"
            @click="selectAllRegions"
          >
            {{ isEn ? `All (${regions.length})` : `全部区域 (${regions.length})` }}
          </button>
          <button
            v-for="reg in sortedRegions"
            :key="reg.id"
            type="button"
            class="rw-chip-btn"
            :class="{ active: selectedRegions.includes(reg.id) }"
            :disabled="loading"
            @click="toggleRegionChip(reg.id)"
          >
            {{ regionLabel(reg) }}
          </button>
        </div>
        <div v-if="resultQuery" class="rw-strip-meta rw-mono">
          <span>{{ resultQuery.startDate }} ~ {{ resultQuery.endDate }} UTC</span>
          <span v-if="updatedAt">· {{ updatedAt.toLocaleTimeString(language) }}</span>
        </div>
      </section>

      <div v-if="validationMsg || errorMsg" class="rw-err-banner" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ validationMsg || errorMsg }}</span>
        <button type="button" class="rw-btn rw-btn-xs" @click="runQuery">{{ isEn ? 'Retry' : '重试' }}</button>
      </div>

      <!-- 4-Card KPI + Quota Progress Strip -->
      <section class="rw-kpi-grid" v-loading="loading">
        <article class="rw-kpi-card">
          <div class="rw-kpi-top">
            <span class="rw-kpi-label">{{ isEn ? 'Outbound Egress' : '出站流量 (Egress)' }}</span>
            <span class="rw-pill" :class="egressRatio >= 1 ? 'danger' : egressRatio >= 0.8 ? 'warn' : 'ok'">
              {{ hasTraffic ? formatPercent(egressRatio) : '0%' }}
            </span>
          </div>
          <div class="rw-kpi-value rw-mono">{{ hasTraffic ? formatSmartBytes(egressBytes) : '0 GB' }}</div>
          <div class="rw-quota-track">
            <div
              class="rw-quota-fill"
              :class="{ warn: egressRatio >= 0.8 && egressRatio < 1, danger: egressRatio >= 1 }"
              :style="{ width: `${hasTraffic ? egressPercent : 0}%` }"
            />
          </div>
          <div class="rw-kpi-sub rw-mono">
            {{ isEn ? `Remaining ${formatSmartBytes(remainingEgressBytes)}` : `剩余额度 ${formatSmartBytes(remainingEgressBytes)}` }}
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-top">
            <span class="rw-kpi-label">{{ isEn ? 'Inbound Ingress' : '入站流量 (Ingress)' }}</span>
            <span class="rw-pill ok">{{ isEn ? 'Free' : '免费' }}</span>
          </div>
          <div class="rw-kpi-value rw-mono">{{ hasTraffic ? formatSmartBytes(ingressBytes) : '0 GB' }}</div>
          <div class="rw-kpi-sub">
            {{ hasTraffic && totalBytes > 0
              ? (isEn ? `${formatPercent(ingressBytes / totalBytes)} of total traffic` : `占总流量 ${formatPercent(ingressBytes / totalBytes)} · 入站不计费`)
              : (isEn ? 'Inbound traffic is always free' : '入站公网流量永久免费') }}
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-top">
            <span class="rw-kpi-label">{{ isEn ? 'Total Bandwidth' : '双向总流量' }}</span>
            <span class="rw-pill neutral">{{ hasTraffic ? formatPercent(totalRatio) : '0%' }}</span>
          </div>
          <div class="rw-kpi-value rw-mono">{{ hasTraffic ? formatSmartBytes(totalBytes) : '0 GB' }}</div>
          <div class="rw-kpi-sub rw-mono">
            {{ hasTraffic ? (isEn ? `Daily avg ${formatSmartBytes(dailyAvgBytes)}` : `日均 ${formatSmartBytes(dailyAvgBytes)}`) : (isEn ? 'No datapoints in range' : '所选区间暂无流量记录') }}
          </div>
        </article>

        <article class="rw-kpi-card">
          <div class="rw-kpi-top">
            <span class="rw-kpi-label">{{ isEn ? 'Alert Threshold' : '月度预警阈值' }}</span>
            <span class="rw-pill" :class="alertConfig?.autoShutdown ? 'warn' : 'neutral'">
              {{ alertConfig?.autoShutdown ? (isEn ? 'Auto-Stop ON' : '超限关机已开') : (thresholdSource === 'configured' ? (isEn ? 'Configured' : '已自定义') : (isEn ? 'Default' : '默认')) }}
            </span>
          </div>
          <div class="rw-kpi-value rw-mono">{{ thresholdLabel }}</div>
          <div class="rw-kpi-sub">
            {{ isEn ? `${instanceSummaries.length} active instance(s) reported` : `当前区间共 ${instanceSummaries.length} 台实例有流量上报` }}
          </div>
        </article>
      </section>

      <!-- Main Trend Chart Card -->
      <section class="rw-card" v-loading="loading">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ isEn ? 'Daily Bandwidth Trend (UTC)' : '每日流量趋势 (UTC)' }}</h3>
            <span class="rw-count-badge rw-mono">{{ allPoints.length }} {{ isEn ? 'days' : '天' }}</span>
          </div>
          <div class="rw-seg-pills">
            <button type="button" class="rw-seg-btn" :class="{ active: chartType === 'line' }" @click="chartType = 'line'">
              <i class="i-mdi-chart-areaspline" aria-hidden="true" />
              <span>{{ isEn ? 'Area' : '曲线' }}</span>
            </button>
            <button type="button" class="rw-seg-btn" :class="{ active: chartType === 'bar' }" @click="chartType = 'bar'">
              <i class="i-mdi-chart-bar" aria-hidden="true" />
              <span>{{ isEn ? 'Stacked Bar' : '柱状' }}</span>
            </button>
          </div>
        </div>

        <div v-if="!loading && !hasTraffic" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-chart-line-variant rw-empty-ic" aria-hidden="true" />
          <span>{{ isEn ? 'No traffic metrics reported for the selected regions and dates.' : '所选区域与时间范围内暂无流量统计数据（仅展示已产生公网流量的实例）。' }}</span>
        </div>
        <div v-show="hasTraffic || loading" ref="mainChartEl" class="rw-chart-box" />
      </section>

      <!-- Per-Instance Traffic Breakdown Table -->
      <section class="rw-card" v-loading="loading">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ isEn ? 'Traffic by Instance' : '实例流量明细与排行' }}</h3>
            <span class="rw-count-badge rw-mono">{{ instanceSummaries.length }}</span>
          </div>
          <span class="rw-muted rw-head-note">{{ isEn ? 'Sorted by total volume descending' : '按总流量从高到低排序 · 点击实例名查看详情' }}</span>
        </div>

        <div v-if="!loading && !instanceSummaries.length" class="rw-sub-empty rw-empty-lg">
          {{ isEn ? 'No instance traffic data in this time window.' : '该时间段内暂无实例流量记录。' }}
        </div>

        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th>{{ isEn ? 'Instance' : '实例名称' }}</th>
                <th>{{ isEn ? 'Public IP' : '公网 IP' }}</th>
                <th class="num">{{ isEn ? 'Outbound (Egress)' : '出站流量' }}</th>
                <th class="num">{{ isEn ? 'Inbound (Ingress)' : '入站流量' }}</th>
                <th class="num">{{ isEn ? 'Total & Share' : '总流量与占比' }}</th>
                <th class="act">{{ isEn ? 'Actions' : '操作' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="inst in instanceSummaries" :key="inst.id">
                <td>
                  <div class="rw-inst-cell">
                    <button type="button" class="rw-entity-link" @click="goInstanceDetail(inst)">
                      {{ inst.name }}
                    </button>
                    <RedwoodCopyValue :value="inst.id" compact :head-chars="12" :tail-chars="6" />
                  </div>
                </td>
                <td class="rw-nowrap">
                  <RedwoodCopyValue v-if="inst.publicIp" :value="inst.publicIp" compact :head-chars="20" :tail-chars="6" />
                  <span v-else class="rw-muted">—</span>
                </td>
                <td class="rw-mono num rw-strong">{{ formatSmartBytes(inst.egressBytes) }}</td>
                <td class="rw-mono num">{{ formatSmartBytes(inst.ingressBytes) }}</td>
                <td class="num">
                  <div class="rw-share-cell">
                    <span class="rw-mono rw-strong">{{ formatSmartBytes(inst.totalBytes) }}</span>
                    <div class="rw-mini-track">
                      <div class="rw-mini-fill" :style="{ width: `${Math.max(4, Math.round((inst.totalBytes / maxInstanceTotal) * 100))}%` }" />
                    </div>
                  </div>
                </td>
                <td class="act">
                  <button type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="openInstanceTrend(inst)">
                    <i class="i-mdi-chart-bar" aria-hidden="true" />
                    <span>{{ isEn ? 'Trend' : '明细曲线' }}</span>
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- Right Slide-Over Drawer: Single Instance Daily Trend -->
    <el-drawer
      v-model="instanceDrawerOpen"
      direction="rtl"
      size="560px"
      append-to-body
      :title="activeInstance ? `${isEn ? 'Instance Traffic' : '实例流量明细'} · ${activeInstance.name}` : ''"
    >
      <div v-if="activeInstance" class="rw-drawer-body">
        <div class="rw-drawer-kpis">
          <div class="rw-drawer-kpi">
            <span>{{ isEn ? 'Outbound' : '出站流量' }}</span>
            <strong class="rw-mono">{{ formatSmartBytes(activeInstance.egressBytes) }}</strong>
          </div>
          <div class="rw-drawer-kpi">
            <span>{{ isEn ? 'Inbound' : '入站流量' }}</span>
            <strong class="rw-mono">{{ formatSmartBytes(activeInstance.ingressBytes) }}</strong>
          </div>
          <div class="rw-drawer-kpi">
            <span>{{ isEn ? 'Total' : '双向总计' }}</span>
            <strong class="rw-mono">{{ formatSmartBytes(activeInstance.totalBytes) }}</strong>
          </div>
        </div>
        <div ref="drawerChartEl" class="rw-drawer-chart" />
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-trf-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-trf-banner {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
}
.rw-trf-title-group { display: flex; align-items: flex-start; gap: 14px; min-width: 0; flex: 1; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-trf-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-trf-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; line-height: 1.5; }
.rw-meta-chip {
  display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-trf-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-region-strip {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 10px 16px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
}
.rw-strip-label { font-size: 12.5px; font-weight: 600; color: var(--rw-text-2); flex: none; }
.rw-region-chips { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; flex: 1; }
.rw-chip-btn {
  padding: 4px 10px; border-radius: 4px; border: 1px solid var(--rw-border); background: var(--rw-surface);
  color: var(--rw-text-2); font: inherit; font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-chip-btn:hover:not(:disabled) { border-color: var(--rw-pine); color: var(--rw-pine); }
.rw-chip-btn.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-strip-meta { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--rw-text-muted); }

.rw-err-banner {
  display: flex; align-items: center; gap: 8px; padding: 10px 14px; border-radius: 4px;
  border: 1px solid rgba(196, 54, 37, 0.3); background: rgba(196, 54, 37, 0.06); color: #c43625; font-size: 13px;
}
.rw-err-banner > span { flex: 1; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card {
  padding: 14px 16px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
  display: flex; flex-direction: column; gap: 7px;
}
.rw-kpi-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.rw-quota-track { height: 6px; border-radius: 3px; background: var(--rw-banner); border: 1px solid var(--rw-border); overflow: hidden; }
.rw-quota-fill { height: 100%; background: var(--rw-pine); transition: width 260ms ease; }
.rw-quota-fill.warn { background: #b45309; }
.rw-quota-fill.danger { background: #c43625; }

.rw-card { border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface); display: flex; flex-direction: column; min-width: 0; overflow: hidden; }
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 48px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); }
.rw-card-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner); }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-head-note { font-size: 12px; }
.rw-count-badge { padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600; }

.rw-chart-box { width: 100%; height: 320px; padding: 12px 16px 8px; box-sizing: border-box; }

.rw-table-wrap { overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th { text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-2); border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap; }
.rw-data-table td { padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle; }
.rw-data-table tbody tr:hover { background: var(--rw-hover); }
.rw-data-table .num { text-align: right; white-space: nowrap; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-inst-cell { display: flex; flex-direction: column; gap: 3px; align-items: flex-start; }
.rw-entity-link { border: 0; background: transparent; padding: 0; color: var(--rw-pine); font: inherit; font-weight: 600; cursor: pointer; text-align: left; }
.rw-entity-link:hover { text-decoration: underline; }
.rw-share-cell { display: inline-flex; flex-direction: column; align-items: flex-end; gap: 4px; min-width: 110px; }
.rw-mini-track { width: 100px; height: 5px; border-radius: 3px; background: var(--rw-banner); border: 1px solid var(--rw-border); overflow: hidden; }
.rw-mini-fill { height: 100%; background: var(--rw-pine); }

.rw-seg-pills { display: inline-flex; border: 1px solid var(--rw-border); border-radius: 4px; overflow: hidden; background: var(--rw-surface); }
.rw-seg-btn {
  display: inline-flex; align-items: center; gap: 4px; border: 0; background: transparent;
  color: var(--rw-text-2); padding: 5px 10px; font: inherit; font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-seg-btn.active { background: var(--rw-pine); color: #fff; }

.rw-pill { display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600; white-space: nowrap; border: 1px solid var(--rw-border); background: var(--rw-surface); color: var(--rw-text-2); }
.rw-pill.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-pill.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-pill.danger { border-color: rgba(196, 54, 37, 0.35); background: rgba(196, 54, 37, 0.1); color: #c43625; }

.rw-btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text); font: inherit; font-weight: 600; cursor: pointer; white-space: nowrap; }
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 30px; padding: 0 12px; font-size: 12.5px; }
.rw-btn-xs { height: 26px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }
.rw-btn-pine-outline { border-color: var(--rw-pine-border); color: var(--rw-pine); background: var(--rw-pine-bg); }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 36px 16px; color: var(--rw-text-muted); font-size: 13px; }
.rw-sub-empty-col { flex-direction: column; gap: 10px; text-align: center; }
.rw-empty-lg { padding: 52px 18px; }
.rw-empty-ic { font-size: 32px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-strong { font-weight: 600; }
.rw-nowrap { white-space: nowrap; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-drawer-body { display: flex; flex-direction: column; gap: 16px; }
.rw-drawer-kpis { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.rw-drawer-kpi { padding: 10px 12px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-banner); display: flex; flex-direction: column; gap: 4px; }
.rw-drawer-kpi span { font-size: 12px; color: var(--rw-text-muted); }
.rw-drawer-kpi strong { font-size: 16px; color: var(--rw-text); }
.rw-drawer-chart { width: 100%; height: 320px; }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
