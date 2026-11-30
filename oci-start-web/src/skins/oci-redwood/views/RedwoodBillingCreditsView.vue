<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { isCancel } from 'axios'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { getBillingCredits, type OciCreditPool, type OciCreditsResponse } from '@/api/ociBilling'
import { tenantError } from '@/api/tenant'
import { buildCloudSubscriptionsUrl } from '@/utils/cloudConsoleLinks'
import RedwoodBillingCreditsCharts from '../components/RedwoodBillingCreditsCharts.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()

const tenantId = computed(() => {
  const fromQuery = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return fromQuery || scope.effectiveTenantId || ''
})

const data = ref<OciCreditsResponse | null>(null)
const loading = ref(false)
const error = ref('')
const poolFilter = ref<'ALL' | 'PROMO' | 'ACTIVE'>('ALL')

// Commitment schedule drawer
const drawerOpen = ref(false)
const selectedPool = ref<OciCreditPool | null>(null)

let controller: AbortController | undefined
let disposed = false

const filterChips = computed(() => [
  { key: 'ALL' as const, label: t('redwood.billingCredits.filterAll') },
  { key: 'PROMO' as const, label: t('redwood.billingCredits.filterPromo') },
  { key: 'ACTIVE' as const, label: t('redwood.billingCredits.filterActive') },
])

const consoleUrl = computed(() => {
  const cached = tenantId.value ? scope.tenantDetailCache[tenantId.value] : null
  return buildCloudSubscriptionsUrl({
    regionEn: data.value?.homeRegion || cached?.regionEn || cached?.region,
    tenancyName: data.value?.tenancyName || cached?.tenancyName,
    emailAddress: cached?.emailAddress,
    registerDetail: cached?.registerDetail,
  })
})

const summary = computed(() => data.value?.summary || {
  currencyCode: 'USD',
  totalGranted: 0,
  totalUsed: 0,
  totalAvailable: 0,
  usagePercent: 0,
  activeCount: 0,
  promoCount: 0,
  totalPools: 0,
  nearestExpireAt: '',
  nearestExpireDays: null,
})

const filteredCredits = computed(() => {
  const items = data.value?.credits || []
  if (poolFilter.value === 'PROMO') return items.filter(item => item.promotional)
  if (poolFilter.value === 'ACTIVE') return items.filter(item => item.active)
  return items
})

function formatMoney(amount: unknown, currencyCode = 'USD'): string {
  const num = Number(amount ?? 0)
  const safeNum = Number.isFinite(num) ? num : 0
  const code = (currencyCode || 'USD').trim().toUpperCase()
  try {
    return new Intl.NumberFormat(locale.value === 'en' ? 'en-US' : 'zh-CN', {
      style: 'currency',
      currency: code.length === 3 ? code : 'USD',
      minimumFractionDigits: 2,
      maximumFractionDigits: 2,
    }).format(safeNum)
  } catch {
    return `${code} ${safeNum.toFixed(2)}`
  }
}

function planLabel(raw?: string): string {
  const code = (raw || '').toUpperCase()
  if (code === 'FREE_TIER') return t('redwood.billingInvoices.planFreeTier')
  if (code === 'PAYG') return t('redwood.billingInvoices.planPayg')
  if (code === 'COMMITMENT') return t('redwood.billingInvoices.planCommitment')
  if (code === 'TRIAL') return t('redwood.billingInvoices.planTrial')
  return raw || t('redwood.billingInvoices.kpiPlanUnknown')
}

function upgradeStateLabel(raw?: string): string {
  const code = (raw || '').toUpperCase()
  if (code === 'UPGRADED') return t('redwood.billingInvoices.stateUpgraded')
  if (code === 'PROMO') return t('redwood.billingInvoices.statePromo')
  if (code === 'SUBMITTED') return t('redwood.billingInvoices.stateSubmitted')
  if (code === 'ERROR') return t('redwood.billingInvoices.stateError')
  return raw || ''
}

function daysTagClass(days: number | null | undefined): string {
  if (days === null || days === undefined) return 'neutral'
  if (days < 0) return 'danger'
  if (days <= 7) return 'warn'
  return 'ok'
}

function clampPct(value: number | undefined): number {
  const num = Number(value ?? 0)
  if (!Number.isFinite(num) || num < 0) return 0
  return Math.min(100, Math.round(num * 10) / 10)
}

function barTone(pct: number): string {
  if (pct >= 90) return 'danger'
  if (pct >= 70) return 'warn'
  return 'ok'
}

async function loadData() {
  const id = tenantId.value
  if (!id) {
    data.value = null
    error.value = ''
    return
  }
  controller?.abort()
  const active = new AbortController()
  controller = active
  loading.value = true
  error.value = ''
  try {
    const res = await getBillingCredits(id, active.signal)
    if (disposed || active.signal.aborted) return
    data.value = res
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    error.value = tenantError(cause) || t('redwood.billingCredits.loadFailed')
  } finally {
    if (!disposed && !active.signal.aborted) loading.value = false
  }
}

function selectFilter(next: 'ALL' | 'PROMO' | 'ACTIVE') {
  poolFilter.value = next
}

function openCommitments(pool: OciCreditPool) {
  selectedPool.value = pool
  drawerOpen.value = true
}

watch(tenantId, () => {
  poolFilter.value = 'ALL'
  void loadData()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <div class="rw-bill-wrap">
    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-gift-outline rw-empty-ic" aria-hidden="true" />
      <p>{{ t('redwood.billingCredits.needTenant') }}</p>
    </div>

    <template v-else>
      <header class="rw-bill-banner">
        <div class="rw-bill-title-group">
          <div class="rw-res-tile rw-res-tile-ok" aria-hidden="true">
            <i class="i-mdi-gift-outline" />
          </div>
          <div>
            <h1>{{ t('redwood.billingCredits.title') }}</h1>
            <p class="rw-bill-sub">
              <span>{{ t('redwood.billingCredits.subtitle') }}</span>
              <span v-if="data?.tenancyName" class="rw-mono rw-meta-chip">
                {{ data.tenancyName }} · {{ data.homeRegion || '—' }}
              </span>
            </p>
          </div>
        </div>
        <div class="rw-bill-actions">
          <a
            :href="consoleUrl"
            target="_blank"
            rel="noopener noreferrer"
            class="rw-btn rw-btn-sm rw-btn-pine-outline"
          >
            <i class="i-mdi-open-in-new" aria-hidden="true" />
            <span>{{ t('redwood.billingCredits.openConsoleBilling') }}</span>
          </a>
          <button
            type="button"
            class="rw-btn rw-btn-sm rw-btn-primary"
            :disabled="loading"
            @click="loadData"
          >
            <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
            <span>{{ t('redwood.billingCredits.refresh') }}</span>
          </button>
        </div>
      </header>

      <PageErrorNotice v-if="error">
        <p>{{ error }}</p>
        <GhostBtn @click="loadData">{{ t('tenant.common.retry') }}</GhostBtn>
      </PageErrorNotice>

      <div v-if="data?.creditsWarning" class="rw-warn-bar" role="status">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <div class="rw-warn-copy">
          <strong>{{ t('redwood.billingCredits.warningPrefix') }}</strong>
          <span>{{ data.creditsWarning }}</span>
        </div>
      </div>

      <!-- Visual Hero: Utilization Arc Gauge + Pool / Commitment Schedule Bar Chart -->
      <RedwoodBillingCreditsCharts
        :credits="data?.credits || []"
        :summary="summary"
        :subscription="data?.subscription || null"
      />

      <!-- Subscription Plan Context Strip -->
      <section v-if="data?.subscription" class="rw-plan-strip">
        <div class="rw-plan-item">
          <span class="rw-plan-k">{{ t('redwood.billingCredits.planBannerLabel') }}</span>
          <strong class="rw-plan-v">{{ planLabel(data.subscription.planType) }}</strong>
        </div>
        <div v-if="data.subscription.upgradeState" class="rw-plan-item">
          <span class="rw-plan-k">{{ t('redwood.billingInvoices.upgradeState') }}</span>
          <span class="rw-plan-v">{{ upgradeStateLabel(data.subscription.upgradeState) }}</span>
        </div>
        <div v-if="data.subscription.currencyCode" class="rw-plan-item">
          <span class="rw-plan-k">{{ t('redwood.billingInvoices.kpiPlan') }}</span>
          <span class="rw-plan-v rw-mono">{{ data.subscription.currencyCode }}</span>
        </div>
        <div v-if="data.subscription.subscriptionPlanNumber" class="rw-plan-item">
          <span class="rw-plan-k">{{ t('redwood.billingInvoices.planNumber') }}</span>
          <span class="rw-plan-v rw-mono">#{{ data.subscription.subscriptionPlanNumber }}</span>
        </div>
        <div v-if="data.subscription.timeStart" class="rw-plan-item">
          <span class="rw-plan-k">{{ t('redwood.billingInvoices.planStarted') }}</span>
          <span class="rw-plan-v rw-mono">{{ data.subscription.timeStart }}</span>
        </div>
      </section>

      <!-- Credits & Commitments Table -->
      <section class="rw-card" v-loading="loading" :element-loading-text="t('pageLoading.loading')">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ t('redwood.billingCredits.poolTableTitle') }}</h3>
            <span class="rw-count-badge">{{ filteredCredits.length }}</span>
          </div>

          <div class="rw-chip-group" role="group" :aria-label="t('redwood.billingCredits.colType')">
            <button
              v-for="chip in filterChips"
              :key="chip.key"
              type="button"
              class="rw-chip"
              :class="{ active: poolFilter === chip.key }"
              @click="selectFilter(chip.key)"
            >
              {{ chip.label }}
            </button>
          </div>
        </div>

        <div v-if="loading && !data" class="rw-sub-empty">
          {{ t('pageLoading.loading') }}
        </div>

        <div v-else-if="filteredCredits.length" class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('redwood.billingCredits.colService') }}</th>
                <th scope="col">{{ t('redwood.billingCredits.colType') }}</th>
                <th scope="col">{{ t('redwood.billingCredits.colStatus') }}</th>
                <th scope="col" class="num">{{ t('redwood.billingCredits.colGranted') }}</th>
                <th scope="col">{{ t('redwood.billingCredits.colUsed') }}</th>
                <th scope="col" class="num">{{ t('redwood.billingCredits.colAvailable') }}</th>
                <th scope="col">{{ t('redwood.billingCredits.colValidity') }}</th>
                <th scope="col">{{ t('redwood.billingCredits.colOrder') }}</th>
                <th scope="col" class="act">{{ t('redwood.billingCredits.colActions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="pool in filteredCredits" :key="pool.id || `${pool.serviceName}-${pool.orderNumber}`">
                <td>
                  <div class="rw-pool-name">{{ pool.productName || pool.serviceName || '—' }}</div>
                  <div class="rw-mini-sub rw-mono">
                    {{ [pool.partNumber, pool.programType, pool.dataCenterRegion].filter(Boolean).join(' · ') || '—' }}
                  </div>
                </td>
                <td>
                  <span class="rw-type-tag" :class="pool.promotional ? 'is-promo' : 'is-commit'">
                    {{ pool.promotional ? t('redwood.billingCredits.tagPromo') : t('redwood.billingCredits.tagCommitment') }}
                  </span>
                </td>
                <td>
                  <span class="rw-status rw-status-sm" :class="pool.active ? 'ok' : 'neutral'">
                    <span class="rw-dot" aria-hidden="true" />
                    <span>{{ pool.active ? t('redwood.billingCredits.statusActive') : (pool.status || t('redwood.billingCredits.statusInactive')) }}</span>
                  </span>
                </td>
                <td class="rw-mono num">{{ formatMoney(pool.grantedAmount, pool.currencyCode) }}</td>
                <td>
                  <div class="rw-usage-cell">
                    <div class="rw-usage-nums rw-mono">
                      <span>{{ formatMoney(pool.usedAmount, pool.currencyCode) }}</span>
                      <span class="rw-muted">{{ clampPct(pool.usagePercent) }}%</span>
                    </div>
                    <div class="rw-progress-track">
                      <div
                        class="rw-progress-fill"
                        :class="barTone(clampPct(pool.usagePercent))"
                        :style="{ width: `${clampPct(pool.usagePercent)}%` }"
                      />
                    </div>
                  </div>
                </td>
                <td class="rw-mono num rw-avail-cell">
                  {{ formatMoney(pool.availableAmount, pool.currencyCode) }}
                </td>
                <td>
                  <div class="rw-mono">
                    {{ pool.timeStart || '—' }} ~ {{ pool.timeEnd || '—' }}
                  </div>
                  <div v-if="pool.daysRemaining !== null && pool.daysRemaining !== undefined" class="rw-mini-sub">
                    <span class="rw-days-pill" :class="daysTagClass(pool.daysRemaining)">
                      {{
                        pool.daysRemaining < 0
                          ? t('redwood.billingCredits.kpiExpired')
                          : t('redwood.billingCredits.kpiDaysLeft', { days: pool.daysRemaining })
                      }}
                    </span>
                  </div>
                </td>
                <td class="rw-mono">
                  <div>{{ pool.orderNumber || '—' }}</div>
                  <div v-if="pool.csi" class="rw-mini-sub">CSI {{ pool.csi }}</div>
                </td>
                <td class="act">
                  <button
                    v-if="pool.commitments && pool.commitments.length"
                    type="button"
                    class="rw-btn rw-btn-xs rw-btn-pine-outline"
                    @click="openCommitments(pool)"
                  >
                    <i class="i-mdi-calendar-range" aria-hidden="true" />
                    <span>{{ t('redwood.billingCredits.btnCommitments', { count: pool.commitments.length }) }}</span>
                  </button>
                  <span v-else class="rw-muted rw-mini-sub">{{ t('redwood.billingCredits.btnNoCommitments') }}</span>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-else class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-gift-open-outline rw-empty-ic" aria-hidden="true" />
          <strong>{{ t('redwood.billingCredits.emptyCredits') }}</strong>
          <span class="rw-empty-hint">{{ t('redwood.billingCredits.emptyCreditsHint') }}</span>
        </div>
      </section>
    </template>

    <!-- Commitment Schedule Drawer -->
    <el-drawer
      v-model="drawerOpen"
      :title="t('redwood.billingCredits.drawerTitle', { name: selectedPool?.productName || selectedPool?.serviceName || '' })"
      size="620px"
      destroy-on-close
    >
      <div v-if="selectedPool?.commitments?.length" class="rw-table-wrap">
        <table class="rw-data-table">
          <thead>
            <tr>
              <th scope="col">{{ t('redwood.billingCredits.commitPeriod') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingCredits.commitQty') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingCredits.commitAllocated') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingCredits.commitUsed') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingCredits.commitAvailable') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(item, idx) in selectedPool.commitments" :key="item.id || idx">
              <td class="rw-mono">{{ item.timeStart || '—' }} ~ {{ item.timeEnd || '—' }}</td>
              <td class="rw-mono num">{{ item.quantity || '—' }}</td>
              <td class="rw-mono num">{{ formatMoney(item.fundedAllocationValue, selectedPool.currencyCode) }}</td>
              <td class="rw-mono num">{{ formatMoney(item.usedAmount, selectedPool.currencyCode) }}</td>
              <td class="rw-mono num rw-avail-cell">{{ formatMoney(item.availableAmount, selectedPool.currencyCode) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="rw-sub-empty">{{ t('redwood.billingCredits.commitEmpty') }}</div>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-bill-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.rw-bill-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  flex-wrap: wrap;
  padding: 14px 18px;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-banner);
}
.rw-bill-title-group {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.rw-res-tile {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 40px;
  height: 40px;
  border-radius: 6px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-size: 21px;
  flex-shrink: 0;
}
.rw-res-tile-ok {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-bill-title-group h1 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.25;
}
.rw-bill-sub {
  margin: 3px 0 0;
  font-size: 12.5px;
  color: var(--rw-text-muted);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-meta-chip {
  padding: 1px 6px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11.5px;
}
.rw-bill-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.rw-warn-bar {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 10px 14px;
  border: 1px solid var(--rw-warn);
  border-left-width: 3px;
  border-radius: 4px;
  background: var(--rw-warn-bg);
  color: var(--rw-warn);
  font-size: 12.5px;
}
.rw-warn-bar i {
  font-size: 17px;
  flex-shrink: 0;
  margin-top: 1px;
}
.rw-warn-copy {
  line-height: 1.45;
  word-break: break-word;
}

.rw-kpi-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px;
}
.rw-kpi-card {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 14px 16px;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-surface);
}

.rw-kpi-label {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-text-muted);
}
.rw-kpi-value {
  font-size: 22px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.2;
}
.rw-kpi-value-sm {
  font-size: 18px;
  padding-top: 2px;
}
.rw-val-ok {
  color: var(--rw-ok);
}
.rw-kpi-sub {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-days-text-ok { color: var(--rw-ok); font-weight: 600; }
.rw-days-text-warn { color: var(--rw-warn); font-weight: 700; }
.rw-days-text-danger { color: var(--rw-danger); font-weight: 700; }

.rw-kpi-progress-wrap {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rw-progress-track {
  width: 100%;
  height: 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  overflow: hidden;
}
.rw-progress-fill {
  height: 100%;
  border-radius: 3px;
  transition: width 0.25s ease;
}
.rw-progress-fill.ok { background: var(--rw-ok); }
.rw-progress-fill.warn { background: var(--rw-warn); }
.rw-progress-fill.danger { background: var(--rw-danger); }

.rw-plan-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px 24px;
  padding: 11px 16px;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-surface);
}
.rw-plan-item {
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.rw-plan-k {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-plan-v {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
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
  flex-wrap: wrap;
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
.rw-head-title-wrap {
  display: flex;
  align-items: center;
  gap: 8px;
}
.rw-count-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 22px;
  height: 20px;
  padding: 0 6px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 700;
}

.rw-chip-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
}
.rw-chip {
  height: 26px;
  padding: 0 10px;
  border: 0;
  border-radius: 3px;
  background: transparent;
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.rw-chip:hover {
  background: var(--rw-surface-subtle);
  color: var(--rw-text);
}
.rw-chip.active {
  background: var(--rw-pine);
  color: #ffffff;
}

.rw-table-wrap {
  width: 100%;
  overflow-x: auto;
}
.rw-data-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}
.rw-data-table th {
  padding: 9px 12px;
  text-align: left;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--rw-text-2);
  background: var(--rw-surface-subtle);
  border-bottom: 1px solid var(--rw-border);
  white-space: nowrap;
}
.rw-data-table td {
  padding: 11px 12px;
  border-bottom: 1px solid var(--rw-divider);
  color: var(--rw-text);
  vertical-align: middle;
}
.rw-data-table tbody tr:last-child td {
  border-bottom: 0;
}
.rw-data-table tbody tr:hover td {
  background: var(--rw-banner);
}
.rw-data-table th.num,
.rw-data-table td.num {
  text-align: right;
  white-space: nowrap;
}
.rw-data-table th.act,
.rw-data-table td.act {
  text-align: right;
  white-space: nowrap;
}
.rw-pool-name {
  font-weight: 600;
  color: var(--rw-text);
}
.rw-mini-sub {
  font-size: 11.5px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.rw-avail-cell {
  font-weight: 700;
  color: var(--rw-ok);
}

.rw-usage-cell {
  min-width: 135px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rw-usage-nums {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}

.rw-type-tag {
  display: inline-flex;
  align-items: center;
  padding: 2px 7px;
  border-radius: 4px;
  font-size: 11.5px;
  font-weight: 600;
  white-space: nowrap;
}
.rw-type-tag.is-promo {
  background: var(--rw-warn-bg);
  color: var(--rw-warn);
}
.rw-type-tag.is-commit {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}

.rw-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 4px;
  font-size: 12px;
  font-weight: 600;
  white-space: nowrap;
}
.rw-status-sm {
  font-size: 11.5px;
  padding: 2px 7px;
}
.rw-status .rw-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.rw-status.ok { background: var(--rw-ok-bg); color: var(--rw-ok); }
.rw-status.neutral { background: var(--rw-surface-subtle); color: var(--rw-text-2); }

.rw-days-pill {
  display: inline-flex;
  padding: 1px 6px;
  border-radius: 3px;
  font-size: 11px;
  font-weight: 600;
}
.rw-days-pill.ok { background: var(--rw-ok-bg); color: var(--rw-ok); }
.rw-days-pill.warn { background: var(--rw-warn-bg); color: var(--rw-warn); }
.rw-days-pill.danger { background: var(--rw-danger-bg); color: var(--rw-danger); }
.rw-days-pill.neutral { background: var(--rw-surface-subtle); color: var(--rw-text-2); }

.rw-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 0 12px;
  height: 32px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12.5px;
  font-weight: 600;
  text-decoration: none;
  cursor: pointer;
}
.rw-btn:hover:not(:disabled) {
  background: var(--rw-surface-subtle);
}
.rw-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}
.rw-btn-sm {
  height: 30px;
  padding: 0 11px;
}
.rw-btn-xs {
  height: 26px;
  padding: 0 8px;
  font-size: 12px;
}
.rw-btn-primary {
  background: var(--brand-solid);
  border-color: var(--brand-solid);
  color: var(--text-on-solid);
}
.rw-btn-primary:hover:not(:disabled) {
  background: var(--brand-solid-hover);
  border-color: var(--brand-solid-hover);
}
.rw-btn-pine-outline {
  border-color: var(--rw-pine-border);
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}
.rw-btn-pine-outline:hover:not(:disabled) {
  border-color: var(--rw-pine);
  background: var(--rw-pine-bg);
}

.rw-empty-card,
.rw-sub-empty {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 28px 16px;
  color: var(--rw-text-muted);
  font-size: 13px;
  flex: 1;
}
.rw-sub-empty-col {
  flex-direction: column;
  gap: 6px;
  text-align: center;
}
.rw-empty-lg {
  padding: 40px 18px;
}
.rw-empty-ic {
  font-size: 28px;
  color: var(--rw-text-muted);
  opacity: 0.7;
}
.rw-empty-hint {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-spin {
  animation: rw-spin-rot 0.9s linear infinite;
}
@keyframes rw-spin-rot {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

@media (max-width: 1120px) {
  .rw-kpi-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
@media (max-width: 640px) {
  .rw-kpi-grid {
    grid-template-columns: 1fr;
  }
}
</style>
