<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { init, use, type ECharts } from 'echarts/core'
import { BarChart, GaugeChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { EChartsOption } from 'echarts'
import type { OciBillingSubscription, OciCreditPool, OciCreditsSummaryStats } from '@/api/ociBilling'
import { theme } from '@/composables/useTheme'
import { chromeRevision } from '@/composables/useChrome'
import { readChartTheme } from '@/utils/chartTheme'

use([BarChart, GaugeChart, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer])

const props = defineProps<{
  credits: OciCreditPool[]
  summary: OciCreditsSummaryStats
  subscription: OciBillingSubscription | null
}>()

const { t, locale } = useI18n()
const gaugeEl = ref<HTMLDivElement | null>(null)
const barsEl = ref<HTMLDivElement | null>(null)

let gaugeChart: ECharts | undefined
let barsChart: ECharts | undefined
let resizeObserver: ResizeObserver | undefined
let disposed = false

interface BarRow {
  label: string
  used: number
  available: number
  granted: number
  currency: string
}

const barRows = computed<BarRow[]>(() => {
  // If a single pool has multiple commitment periods, plot each period for richer insight.
  if (props.credits.length === 1 && props.credits[0]!.commitments?.length > 1) {
    const pool = props.credits[0]!
    return pool.commitments.slice(0, 8).map(c => ({
      label: `${c.timeStart || '—'} ~ ${c.timeEnd || '—'}`,
      used: Math.max(0, Number(c.usedAmount || 0)),
      available: Math.max(0, Number(c.availableAmount || 0)),
      granted: Math.max(0, Number(c.fundedAllocationValue || 0)),
      currency: pool.currencyCode || props.summary.currencyCode || 'USD',
    }))
  }
  return props.credits.slice(0, 8).map(pool => {
    const rawName = pool.productName || pool.serviceName || pool.id || '—'
    const shortName = rawName.length > 24 ? `${rawName.slice(0, 22)}…` : rawName
    return {
      label: shortName,
      used: Math.max(0, Number(pool.usedAmount || 0)),
      available: Math.max(0, Number(pool.availableAmount || 0)),
      granted: Math.max(0, Number(pool.grantedAmount || 0)),
      currency: pool.currencyCode || props.summary.currencyCode || 'USD',
    }
  })
})

const isScheduleMode = computed(() =>
  props.credits.length === 1 && (props.credits[0]?.commitments?.length || 0) > 1,
)

const usedPct = computed(() => {
  const pct = Number(props.summary.usagePercent ?? 0)
  if (!Number.isFinite(pct) || pct < 0) return 0
  return Math.min(100, Math.round(pct * 10) / 10)
})

const remainingPct = computed(() => {
  if (Number(props.summary.totalGranted || 0) <= 0) return 0
  return Math.max(0, Math.round((100 - usedPct.value) * 10) / 10)
})

function formatMoney(amount: number, currencyCode = 'USD'): string {
  const safe = Number.isFinite(amount) ? amount : 0
  const code = (currencyCode || 'USD').trim().toUpperCase()
  try {
    return new Intl.NumberFormat(locale.value === 'en' ? 'en-US' : 'zh-CN', {
      style: 'currency',
      currency: code.length === 3 ? code : 'USD',
      minimumFractionDigits: 2,
      maximumFractionDigits: 2,
    }).format(safe)
  } catch {
    return `${code} ${safe.toFixed(2)}`
  }
}

function drawGauge() {
  if (disposed || !gaugeEl.value) return
  if (!gaugeChart) gaugeChart = init(gaugeEl.value)
  const palette = readChartTheme()
  const hasGranted = Number(props.summary.totalGranted || 0) > 0
  const value = hasGranted ? remainingPct.value : 0
  const arcColor = !hasGranted
    ? palette.border
    : usedPct.value >= 90
      ? palette.danger
      : usedPct.value >= 70
        ? palette.warning
        : palette.info

  const option: EChartsOption = {
    animationDuration: 420,
    backgroundColor: 'transparent',
    series: [
      {
        type: 'gauge',
        startAngle: 210,
        endAngle: -30,
        min: 0,
        max: 100,
        radius: '96%',
        center: ['50%', '62%'],
        progress: {
          show: true,
          roundCap: true,
          width: 14,
          itemStyle: { color: arcColor },
        },
        pointer: { show: false },
        axisLine: {
          roundCap: true,
          lineStyle: { width: 14, color: [[1, palette.border]] },
        },
        axisTick: { show: false },
        splitLine: { show: false },
        axisLabel: { show: false },
        title: { show: false },
        detail: { show: false },
        data: [{ value }],
      },
    ],
  }
  gaugeChart.setOption(option, { notMerge: true })
  gaugeChart.resize()
}

function drawBars() {
  if (disposed || !barsEl.value) return
  if (!barsChart) barsChart = init(barsEl.value)
  const palette = readChartTheme()
  const rows = barRows.value
  const currency = props.summary.currencyCode || 'USD'

  const option: EChartsOption = {
    animationDuration: 360,
    backgroundColor: 'transparent',
    textStyle: { fontFamily: palette.fontFamily, color: palette.text, fontSize: 12 },
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      backgroundColor: palette.surface,
      borderColor: palette.border,
      textStyle: { color: palette.text, fontSize: 12, fontFamily: palette.fontFamily },
      valueFormatter: value => formatMoney(Number(value ?? 0), currency),
    },
    legend: {
      top: 0,
      right: 0,
      itemWidth: 10,
      itemHeight: 10,
      icon: 'roundRect',
      textStyle: { color: palette.secondary, fontSize: 12 },
    },
    grid: { left: 8, right: 16, top: 32, bottom: 8, containLabel: true },
    xAxis: {
      type: 'value',
      axisLabel: { color: palette.muted, fontSize: 11.5 },
      splitLine: { lineStyle: { color: palette.border, type: 'dashed' } },
    },
    yAxis: {
      type: 'category',
      inverse: true,
      data: rows.map(r => r.label),
      axisTick: { show: false },
      axisLine: { lineStyle: { color: palette.border } },
      axisLabel: { color: palette.text, fontSize: 12, width: 150, overflow: 'truncate' },
    },
    series: [
      {
        name: t('redwood.billingCredits.chartUsedBar'),
        type: 'bar',
        stack: 'credit',
        barMaxWidth: 20,
        itemStyle: { color: palette.warning, borderRadius: [0, 0, 0, 0] },
        data: rows.map(r => Number(r.used.toFixed(2))),
      },
      {
        name: t('redwood.billingCredits.chartAvailBar'),
        type: 'bar',
        stack: 'credit',
        barMaxWidth: 20,
        itemStyle: { color: palette.info, borderRadius: [0, 3, 3, 0] },
        data: rows.map(r => Number(r.available.toFixed(2))),
      },
    ],
  }
  barsChart.setOption(option, { notMerge: true })
  barsChart.resize()
}

function drawAll() {
  drawGauge()
  if (barRows.value.length > 0) drawBars()
}

function handleResize() {
  gaugeChart?.resize()
  barsChart?.resize()
}

watch(
  [() => props.credits, () => props.summary, locale, theme, chromeRevision],
  () => {
    drawAll()
  },
  { deep: true, flush: 'post' },
)

onMounted(() => {
  drawAll()
  resizeObserver = new ResizeObserver(handleResize)
  if (gaugeEl.value) resizeObserver.observe(gaugeEl.value)
  if (barsEl.value) resizeObserver.observe(barsEl.value)
})

onBeforeUnmount(() => {
  disposed = true
  resizeObserver?.disconnect()
  gaugeChart?.dispose()
  barsChart?.dispose()
  gaugeChart = undefined
  barsChart = undefined
})
</script>

<template>
  <div class="rw-credit-hero">
    <!-- Left: Semi-Circular Utilization Gauge + Key Totals -->
    <section class="rw-card">
      <div class="rw-card-head">
        <div>
          <h3>{{ t('redwood.billingCredits.chartGaugeTitle') }}</h3>
          <p class="rw-card-desc">{{ t('redwood.billingCredits.chartGaugeDesc') }}</p>
        </div>
        <span class="rw-pill rw-mono">{{ summary.currencyCode || 'USD' }}</span>
      </div>

      <div class="rw-card-body rw-gauge-body">
        <div class="rw-gauge-stage">
          <div ref="gaugeEl" class="rw-gauge-canvas" />
          <div class="rw-gauge-center">
            <span class="rw-gauge-k">{{ t('redwood.billingCredits.kpiAvailable') }}</span>
            <strong class="rw-gauge-val rw-mono">
              {{ formatMoney(summary.totalAvailable, summary.currencyCode) }}
            </strong>
            <span class="rw-gauge-pct rw-mono">
              {{
                Number(summary.totalGranted || 0) > 0
                  ? t('redwood.billingCredits.chartGaugeRemain', { remain: remainingPct, used: usedPct })
                  : t('redwood.billingCredits.chartGaugeNone')
              }}
            </span>
          </div>
        </div>

        <div class="rw-gauge-foot">
          <div class="rw-gf-cell">
            <span>{{ t('redwood.billingCredits.kpiGranted') }}</span>
            <strong class="rw-mono">{{ formatMoney(summary.totalGranted, summary.currencyCode) }}</strong>
          </div>
          <div class="rw-gf-cell">
            <span>{{ t('redwood.billingCredits.kpiUsed') }}</span>
            <strong class="rw-mono">{{ formatMoney(summary.totalUsed, summary.currencyCode) }}</strong>
          </div>
          <div class="rw-gf-cell">
            <span>{{ t('redwood.billingCredits.kpiNearestExpiry') }}</span>
            <strong class="rw-mono">
              <template v-if="summary.nearestExpireDays !== null && summary.nearestExpireDays !== undefined">
                {{
                  summary.nearestExpireDays < 0
                    ? t('redwood.billingCredits.kpiExpired')
                    : t('redwood.billingCredits.kpiDaysLeft', { days: summary.nearestExpireDays })
                }}
              </template>
              <template v-else>—</template>
            </strong>
          </div>
        </div>
      </div>
    </section>

    <!-- Right: Horizontal Pool / Commitment Schedule Bar Chart -->
    <section class="rw-card">
      <div class="rw-card-head">
        <div>
          <h3>
            {{
              isScheduleMode
                ? t('redwood.billingCredits.chartScheduleTitle')
                : t('redwood.billingCredits.chartPoolsTitle')
            }}
          </h3>
          <p class="rw-card-desc">
            {{
              isScheduleMode
                ? t('redwood.billingCredits.chartScheduleDesc')
                : t('redwood.billingCredits.chartPoolsDesc')
            }}
          </p>
        </div>
        <span class="rw-pill rw-mono">{{ barRows.length }}</span>
      </div>

      <div class="rw-card-body rw-bars-body">
        <div v-if="barRows.length" ref="barsEl" class="rw-bars-canvas" />
        <div v-else class="rw-plan-visual">
          <div class="rw-plan-icon" aria-hidden="true">
            <i class="i-mdi-gift-open-outline" />
          </div>
          <strong>{{ t('redwood.billingCredits.chartPoolsEmpty') }}</strong>
          <small>{{ t('redwood.billingCredits.emptyCreditsHint') }}</small>
          <div v-if="subscription" class="rw-plan-chips">
            <span v-if="subscription.planType" class="rw-plan-chip rw-mono">{{ subscription.planType }}</span>
            <span v-if="subscription.upgradeState" class="rw-plan-chip rw-mono">{{ subscription.upgradeState }}</span>
            <span v-if="subscription.currencyCode" class="rw-plan-chip rw-mono">{{ subscription.currencyCode }}</span>
          </div>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.rw-credit-hero {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.45fr);
  gap: 16px;
  align-items: stretch;
}
.rw-card {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-surface);
  overflow: hidden;
}
.rw-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-banner);
}
.rw-card-head h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-card-desc {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pill {
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 700;
}
.rw-card-body {
  padding: 14px 16px;
  flex: 1;
  display: flex;
  flex-direction: column;
}

.rw-gauge-body {
  justify-content: space-between;
  gap: 10px;
}
.rw-gauge-stage {
  position: relative;
  height: 175px;
  width: 100%;
}
.rw-gauge-canvas {
  width: 100%;
  height: 175px;
}
.rw-gauge-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding-top: 28px;
  pointer-events: none;
  text-align: center;
}
.rw-gauge-k {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--rw-text-muted);
}
.rw-gauge-val {
  font-size: 24px;
  font-weight: 700;
  color: var(--rw-ok);
  line-height: 1.25;
  margin-top: 2px;
}
.rw-gauge-pct {
  margin-top: 3px;
  padding: 1px 8px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11px;
  font-weight: 600;
}

.rw-gauge-foot {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  padding-top: 10px;
  border-top: 1px solid var(--rw-divider);
}
.rw-gf-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  text-align: center;
}
.rw-gf-cell span {
  font-size: 11px;
  color: var(--rw-text-muted);
}
.rw-gf-cell strong {
  font-size: 13px;
  font-weight: 700;
  color: var(--rw-text);
}

.rw-bars-body {
  justify-content: center;
}
.rw-bars-canvas {
  width: 100%;
  height: 230px;
}
.rw-plan-visual {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  min-height: 230px;
  text-align: center;
}
.rw-plan-icon {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 48px;
  height: 48px;
  border-radius: 8px;
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
  font-size: 24px;
}
.rw-plan-visual strong {
  font-size: 13.5px;
  color: var(--rw-text);
}
.rw-plan-visual small {
  font-size: 12px;
  color: var(--rw-text-muted);
  max-width: 360px;
}
.rw-plan-chips {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 4px;
}
.rw-plan-chip {
  padding: 2px 8px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 600;
}
.rw-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

@media (max-width: 1120px) {
  .rw-credit-hero {
    grid-template-columns: 1fr;
  }
}
</style>
