<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { init, use, type ECharts } from 'echarts/core'
import { BarChart, PieChart } from 'echarts/charts'
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import type { EChartsOption } from 'echarts'
import type { OciInvoiceSummary, OciInvoicesSummaryStats } from '@/api/ociBilling'
import { theme } from '@/composables/useTheme'
import { chromeRevision } from '@/composables/useChrome'
import { readChartTheme } from '@/utils/chartTheme'

use([BarChart, PieChart, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer])

const props = defineProps<{
  invoices: OciInvoiceSummary[]
  summary: OciInvoicesSummaryStats
  loading?: boolean
}>()

const { t, locale } = useI18n()
const trendEl = ref<HTMLDivElement | null>(null)
const donutEl = ref<HTMLDivElement | null>(null)

let trendChart: ECharts | undefined
let donutChart: ECharts | undefined
let resizeObserver: ResizeObserver | undefined
let disposed = false

interface MonthBucket {
  month: string
  settled: number
  credited: number
  due: number
  total: number
  count: number
}

const monthlyBuckets = computed<MonthBucket[]>(() => {
  const map = new Map<string, MonthBucket>()
  for (const inv of props.invoices) {
    const rawDate = (inv.timeInvoice || inv.timeInvoiceDue || '').trim()
    const month = rawDate.length >= 7 ? rawDate.slice(0, 7) : 'N/A'
    let bucket = map.get(month)
    if (!bucket) {
      bucket = { month, settled: 0, credited: 0, due: 0, total: 0, count: 0 }
      map.set(month, bucket)
    }
    const amt = Math.max(0, Number(inv.invoiceAmount || 0))
    const cred = Math.max(0, Number(inv.invoiceAmountCredited || 0))
    const due = Math.max(0, Number(inv.invoiceAmountDue || 0))
    const settled = Math.max(0, amt - cred - due)
    bucket.settled += settled
    bucket.credited += cred
    bucket.due += due
    bucket.total += amt
    bucket.count += 1
  }
  return Array.from(map.values())
    .sort((a, b) => a.month.localeCompare(b.month))
    .slice(-12)
})

const statusBreakdown = computed(() => {
  let closed = 0
  let open = 0
  let pastDue = 0
  let submitted = 0
  for (const inv of props.invoices) {
    const st = (inv.invoiceStatus || '').toUpperCase()
    if (st === 'PAST_DUE') pastDue += 1
    else if (st === 'OPEN') open += 1
    else if (st === 'PAYMENT_SUBMITTED') submitted += 1
    else if (st === 'CLOSED' || inv.isPaid) closed += 1
    else closed += 1
  }
  return { closed, open, pastDue, submitted }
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

function drawTrend() {
  if (disposed || !trendEl.value) return
  if (!trendChart) trendChart = init(trendEl.value)
  const palette = readChartTheme()
  const buckets = monthlyBuckets.value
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
    grid: { left: 8, right: 12, top: 34, bottom: 8, containLabel: true },
    xAxis: {
      type: 'category',
      data: buckets.map(b => b.month),
      axisTick: { show: false },
      axisLine: { lineStyle: { color: palette.border } },
      axisLabel: { color: palette.muted, fontSize: 11.5 },
    },
    yAxis: {
      type: 'value',
      axisLabel: {
        color: palette.muted,
        fontSize: 11.5,
        formatter: (val: number) => (val === 0 ? '0' : `${props.summary.currencySymbol || '$'}${val}`),
      },
      splitLine: { lineStyle: { color: palette.border, type: 'dashed' } },
    },
    series: [
      {
        name: t('redwood.billingInvoices.chartSettled'),
        type: 'bar',
        stack: 'billing',
        barMaxWidth: 28,
        itemStyle: { color: palette.brand, borderRadius: [0, 0, 0, 0] },
        data: buckets.map(b => Number(b.settled.toFixed(2))),
      },
      {
        name: t('redwood.billingInvoices.chartCredited'),
        type: 'bar',
        stack: 'billing',
        barMaxWidth: 28,
        itemStyle: { color: palette.info, borderRadius: [0, 0, 0, 0] },
        data: buckets.map(b => Number(b.credited.toFixed(2))),
      },
      {
        name: t('redwood.billingInvoices.chartDue'),
        type: 'bar',
        stack: 'billing',
        barMaxWidth: 28,
        itemStyle: { color: palette.danger, borderRadius: [3, 3, 0, 0] },
        data: buckets.map(b => Number(b.due.toFixed(2))),
      },
    ],
  }
  trendChart.setOption(option, { notMerge: true })
  trendChart.resize()
}

function drawDonut() {
  if (disposed || !donutEl.value) return
  if (!donutChart) donutChart = init(donutEl.value)
  const palette = readChartTheme()
  const bd = statusBreakdown.value
  const total = props.invoices.length
  const hasInvoices = total > 0

  const slices = hasInvoices
    ? [
        { value: bd.closed, name: t('redwood.billingInvoices.statusClosed'), itemStyle: { color: palette.info } },
        { value: bd.open, name: t('redwood.billingInvoices.statusOpen'), itemStyle: { color: palette.warning } },
        { value: bd.submitted, name: t('redwood.billingInvoices.statusSubmitted'), itemStyle: { color: palette.brand } },
        { value: bd.pastDue, name: t('redwood.billingInvoices.statusPastDue'), itemStyle: { color: palette.danger } },
      ].filter(item => item.value > 0)
    : [
        { value: 1, name: t('redwood.billingInvoices.kpiAllClear'), itemStyle: { color: palette.info } },
      ]

  const option: EChartsOption = {
    animationDuration: 360,
    backgroundColor: 'transparent',
    tooltip: hasInvoices
      ? {
          trigger: 'item',
          backgroundColor: palette.surface,
          borderColor: palette.border,
          textStyle: { color: palette.text, fontSize: 12, fontFamily: palette.fontFamily },
          formatter: '{b}: {c} ({d}%)',
        }
      : { show: false },
    series: [
      {
        type: 'pie',
        radius: ['62%', '84%'],
        center: ['50%', '50%'],
        avoidLabelOverlap: true,
        label: { show: false },
        emphasis: { scale: hasInvoices, scaleSize: 4 },
        itemStyle: {
          borderColor: palette.surface,
          borderWidth: hasInvoices ? 2 : 0,
        },
        data: slices,
      },
    ],
  }
  donutChart.setOption(option, { notMerge: true })
  donutChart.resize()
}

function drawAll() {
  if (monthlyBuckets.value.length > 0) drawTrend()
  drawDonut()
}

function handleResize() {
  trendChart?.resize()
  donutChart?.resize()
}

watch(
  [() => props.invoices, () => props.summary, locale, theme, chromeRevision],
  () => {
    drawAll()
  },
  { deep: true, flush: 'post' },
)

onMounted(() => {
  drawAll()
  resizeObserver = new ResizeObserver(handleResize)
  if (trendEl.value) resizeObserver.observe(trendEl.value)
  if (donutEl.value) resizeObserver.observe(donutEl.value)
})

onBeforeUnmount(() => {
  disposed = true
  resizeObserver?.disconnect()
  trendChart?.dispose()
  donutChart?.dispose()
  trendChart = undefined
  donutChart = undefined
})
</script>

<template>
  <div class="rw-chart-grid">
    <!-- Left: Monthly Invoice Trend Bar Chart -->
    <section class="rw-card">
      <div class="rw-card-head">
        <div>
          <h3>{{ t('redwood.billingInvoices.chartTrendTitle') }}</h3>
          <p class="rw-card-desc">{{ t('redwood.billingInvoices.chartTrendDesc') }}</p>
        </div>
        <span class="rw-pill rw-mono">{{ summary.currencyCode || 'USD' }}</span>
      </div>
      <div class="rw-card-body rw-chart-body">
        <div v-if="monthlyBuckets.length" ref="trendEl" class="rw-chart-canvas" />
        <div v-else class="rw-zero-visual">
          <div class="rw-zero-bars" aria-hidden="true">
            <span style="height: 22%" />
            <span style="height: 36%" />
            <span style="height: 28%" />
            <span style="height: 44%" />
            <span style="height: 32%" />
            <span style="height: 20%" />
          </div>
          <strong>{{ t('redwood.billingInvoices.chartTrendEmpty') }}</strong>
          <small>{{ t('redwood.billingInvoices.chartTrendEmptyHint') }}</small>
        </div>
      </div>
    </section>

    <!-- Right: Settlement Status Donut -->
    <section class="rw-card">
      <div class="rw-card-head">
        <div>
          <h3>{{ t('redwood.billingInvoices.chartStatusTitle') }}</h3>
          <p class="rw-card-desc">{{ t('redwood.billingInvoices.chartStatusDesc') }}</p>
        </div>
        <span class="rw-pill rw-mono">{{ invoices.length }}</span>
      </div>
      <div class="rw-card-body rw-donut-body">
        <div class="rw-donut-stage">
          <div ref="donutEl" class="rw-donut-canvas" />
          <div class="rw-donut-center">
            <strong class="rw-mono">
              {{ invoices.length ? invoices.length : formatMoney(0, summary.currencyCode) }}
            </strong>
            <span>
              {{ invoices.length ? t('redwood.billingInvoices.kpiTotalInvoices') : t('redwood.billingInvoices.kpiAllClear') }}
            </span>
          </div>
        </div>

        <ul class="rw-donut-legend">
          <li>
            <span class="rw-leg-dot ok" />
            <span class="rw-leg-name">{{ t('redwood.billingInvoices.statusClosed') }}</span>
            <strong class="rw-mono">{{ statusBreakdown.closed }}</strong>
          </li>
          <li>
            <span class="rw-leg-dot warn" />
            <span class="rw-leg-name">{{ t('redwood.billingInvoices.statusOpen') }}</span>
            <strong class="rw-mono">{{ statusBreakdown.open }}</strong>
          </li>
          <li>
            <span class="rw-leg-dot pine" />
            <span class="rw-leg-name">{{ t('redwood.billingInvoices.statusSubmitted') }}</span>
            <strong class="rw-mono">{{ statusBreakdown.submitted }}</strong>
          </li>
          <li>
            <span class="rw-leg-dot danger" />
            <span class="rw-leg-name">{{ t('redwood.billingInvoices.statusPastDue') }}</span>
            <strong class="rw-mono">{{ statusBreakdown.pastDue }}</strong>
          </li>
        </ul>
      </div>
    </section>
  </div>
</template>

<style scoped>
.rw-chart-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.45fr) minmax(0, 1fr);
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
.rw-chart-body {
  justify-content: center;
}
.rw-chart-canvas {
  width: 100%;
  height: 220px;
}

.rw-zero-visual {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  min-height: 220px;
  text-align: center;
  color: var(--rw-text-2);
}
.rw-zero-bars {
  display: flex;
  align-items: flex-end;
  gap: 10px;
  height: 68px;
  padding: 0 12px 6px;
  border-bottom: 1px dashed var(--rw-border-strong);
  margin-bottom: 4px;
}
.rw-zero-bars span {
  width: 16px;
  border-radius: 3px 3px 0 0;
  background: var(--rw-surface-subtle);
}
.rw-zero-visual strong {
  font-size: 13.5px;
  color: var(--rw-text);
}
.rw-zero-visual small {
  font-size: 12px;
  color: var(--rw-text-muted);
  max-width: 340px;
}

.rw-donut-body {
  display: grid;
  grid-template-columns: 170px minmax(0, 1fr);
  align-items: center;
  gap: 16px;
  min-height: 220px;
}
.rw-donut-stage {
  position: relative;
  width: 170px;
  height: 170px;
  margin: 0 auto;
}
.rw-donut-canvas {
  width: 170px;
  height: 170px;
}
.rw-donut-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  pointer-events: none;
  text-align: center;
  padding: 14px;
}
.rw-donut-center strong {
  font-size: 18px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.2;
}
.rw-donut-center span {
  font-size: 11px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}

.rw-donut-legend {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 9px;
}
.rw-donut-legend li {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-divider);
  font-size: 12.5px;
}
.rw-leg-dot {
  width: 8px;
  height: 8px;
  border-radius: 2px;
  flex-shrink: 0;
}
.rw-leg-dot.ok { background: var(--rw-ok); }
.rw-leg-dot.warn { background: var(--rw-warn); }
.rw-leg-dot.pine { background: var(--rw-pine); }
.rw-leg-dot.danger { background: var(--rw-danger); }
.rw-leg-name {
  flex: 1;
  color: var(--rw-text-2);
}
.rw-donut-legend strong {
  color: var(--rw-text);
  font-weight: 700;
}
.rw-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

@media (max-width: 1120px) {
  .rw-chart-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 520px) {
  .rw-donut-body {
    grid-template-columns: 1fr;
  }
}
</style>
