<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { isCancel } from 'axios'
import { ElMessage } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import {
  getBillingInvoiceLines,
  getBillingInvoicePdfUrl,
  getBillingInvoices,
  type OciInvoiceLine,
  type OciInvoiceSummary,
  type OciInvoicesResponse,
} from '@/api/ociBilling'
import { tenantError } from '@/api/tenant'
import { buildCloudPaymentMethodsUrl } from '@/utils/cloudConsoleLinks'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import RedwoodBillingInvoicesCharts from '../components/RedwoodBillingInvoicesCharts.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const compact = useCompactViewport()

const tenantId = computed(() => {
  const fromQuery = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return fromQuery || scope.effectiveTenantId || ''
})

const data = ref<OciInvoicesResponse | null>(null)
const loading = ref(false)
const error = ref('')
const statusFilter = ref<'ALL' | 'OPEN' | 'PAST_DUE' | 'PAYMENT_SUBMITTED' | 'CLOSED'>('ALL')
const searchInput = ref('')
const currentPage = ref(1)
const pageSize = ref(10)
const pageSizeOptions = [10, 20, 50]

// Line items drawer state
const linesOpen = ref(false)
const linesLoading = ref(false)
const linesError = ref('')
const activeInvoice = ref<OciInvoiceSummary | null>(null)
const invoiceLines = ref<OciInvoiceLine[]>([])

let mainController: AbortController | undefined
let linesController: AbortController | undefined
let disposed = false

function matchesInvoiceStatus(
  inv: OciInvoiceSummary,
  filter: 'ALL' | 'OPEN' | 'PAST_DUE' | 'PAYMENT_SUBMITTED' | 'CLOSED',
): boolean {
  if (filter === 'ALL') return true
  const st = (inv.invoiceStatus || '').toUpperCase()
  if (filter === 'CLOSED') return st === 'CLOSED' || inv.isPaid
  return st === filter
}

const statusCounts = computed(() => {
  const list = data.value?.invoices || []
  const counts = { ALL: list.length, OPEN: 0, PAST_DUE: 0, PAYMENT_SUBMITTED: 0, CLOSED: 0 }
  for (const inv of list) {
    const st = (inv.invoiceStatus || '').toUpperCase()
    if (st === 'OPEN') counts.OPEN += 1
    else if (st === 'PAST_DUE') counts.PAST_DUE += 1
    else if (st === 'PAYMENT_SUBMITTED') counts.PAYMENT_SUBMITTED += 1
    else if (st === 'CLOSED' || inv.isPaid) counts.CLOSED += 1
  }
  return counts
})

const statusChips = computed(() => [
  { key: 'ALL' as const, label: t('redwood.billingInvoices.statusAll'), count: statusCounts.value.ALL },
  { key: 'OPEN' as const, label: t('redwood.billingInvoices.statusOpen'), count: statusCounts.value.OPEN },
  { key: 'PAST_DUE' as const, label: t('redwood.billingInvoices.statusPastDue'), count: statusCounts.value.PAST_DUE },
  { key: 'PAYMENT_SUBMITTED' as const, label: t('redwood.billingInvoices.statusSubmitted'), count: statusCounts.value.PAYMENT_SUBMITTED },
  { key: 'CLOSED' as const, label: t('redwood.billingInvoices.statusClosed'), count: statusCounts.value.CLOSED },
])

const filteredInvoices = computed(() => {
  const list = data.value?.invoices || []
  const kw = searchInput.value.trim().toLowerCase()
  return list.filter(inv => {
    if (!matchesInvoiceStatus(inv, statusFilter.value)) return false
    if (!kw) return true
    const haystack = [
      inv.invoiceNumber,
      inv.invoiceId,
      inv.invoiceRefNumber,
      inv.invoicePoNumber,
      inv.invoiceType,
      inv.partyName,
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase()
    return haystack.includes(kw)
  })
})

const activeStatusLabel = computed(() =>
  statusChips.value.find(c => c.key === statusFilter.value)?.label || t('redwood.billingInvoices.statusAll'),
)

const isFiltered = computed(() => statusFilter.value !== 'ALL' || Boolean(searchInput.value.trim()))

const totalPages = computed(() => Math.max(1, Math.ceil(filteredInvoices.value.length / pageSize.value)))

const paginatedInvoices = computed(() => {
  const safePage = Math.min(Math.max(1, currentPage.value), totalPages.value)
  const start = (safePage - 1) * pageSize.value
  return filteredInvoices.value.slice(start, start + pageSize.value)
})

const pageRangeText = computed(() => {
  const total = filteredInvoices.value.length
  if (total === 0) return '0 / 0'
  const safePage = Math.min(Math.max(1, currentPage.value), totalPages.value)
  const start = (safePage - 1) * pageSize.value + 1
  const end = Math.min(total, safePage * pageSize.value)
  return locale.value === 'en'
    ? `Showing ${start}–${end} of ${total}`
    : `第 ${start}–${end} 条 / 共 ${total} 条`
})

const visiblePageNumbers = computed(() => {
  const total = totalPages.value
  const cur = currentPage.value
  const pages: (number | 'ellipsis')[] = []
  if (total <= 7) {
    for (let i = 1; i <= total; i++) pages.push(i)
    return pages
  }
  pages.push(1)
  if (cur > 3) pages.push('ellipsis')
  const start = Math.max(2, cur - 1)
  const end = Math.min(total - 1, cur + 1)
  for (let i = start; i <= end; i++) pages.push(i)
  if (cur < total - 2) pages.push('ellipsis')
  pages.push(total)
  return pages
})

function goToPage(page: number) {
  currentPage.value = Math.min(Math.max(1, page), totalPages.value)
}

function handlePageSizeChange(event: Event) {
  const next = Number((event.target as HTMLSelectElement).value)
  if (pageSizeOptions.includes(next)) {
    pageSize.value = next
    currentPage.value = 1
  }
}

const consoleUrl = computed(() => {
  const cached = tenantId.value ? scope.tenantDetailCache[tenantId.value] : null
  return buildCloudPaymentMethodsUrl({
    regionEn: data.value?.homeRegion || cached?.regionEn || cached?.region,
    tenancyName: data.value?.tenancyName || cached?.tenancyName,
    emailAddress: data.value?.billingAddress?.emailAddress || cached?.emailAddress,
    registerDetail: cached?.registerDetail,
  })
})

const subscriptionSubline = computed(() => {
  const sub = data.value?.subscription
  const country = data.value?.billingAddress?.country || ''
  return [sub?.accountType, sub?.currencyCode || summary.value.currencyCode, country]
    .filter(part => Boolean(part && String(part).trim()))
    .join(' · ')
})

function formatCardExpiry(raw?: string): string {
  if (!raw) return ''
  const match = raw.trim().match(/^(\d{4})-(\d{2})/)
  if (!match) return raw
  const year = Number(match[1])
  const month = Number(match[2])
  if (!year || month < 1 || month > 12) return raw
  if (locale.value === 'en') {
    const dt = new Date(Date.UTC(year, month - 1, 1))
    return new Intl.DateTimeFormat('en-US', { month: 'short', year: 'numeric', timeZone: 'UTC' }).format(dt)
  }
  return `${year}年${month}月`
}

function upgradeTone(raw?: string): 'ok' | 'warn' | 'danger' | 'info' {
  const code = (raw || '').toUpperCase()
  if (code === 'UPGRADED') return 'ok'
  if (code === 'PROMO') return 'warn'
  if (code === 'ERROR') return 'danger'
  return 'info'
}

const summary = computed(() => data.value?.summary || {
  totalInvoices: 0,
  openCount: 0,
  pastDueCount: 0,
  paidCount: 0,
  totalAmount: 0,
  totalDue: 0,
  totalCredited: 0,
  currencyCode: 'USD',
  currencySymbol: '$',
})

const hasBalanceDue = computed(() => Number(summary.value.totalDue || 0) > 0)

const warnings = computed(() => {
  const list: string[] = []
  if (data.value?.subscriptionWarning) list.push(data.value.subscriptionWarning)
  if (data.value?.invoicesWarning) list.push(data.value.invoicesWarning)
  return list
})

const formattedBillingAddress = computed(() => {
  const addr = data.value?.billingAddress
  if (!addr) return ''
  return [addr.line1, addr.city, addr.state, addr.postalCode, addr.country]
    .filter(part => Boolean(part && part.trim()))
    .join(', ')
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
  return raw || '—'
}

function invoiceStatusTone(status?: string, isPaid?: boolean): 'ok' | 'warn' | 'danger' | 'info' {
  const code = (status || '').toUpperCase()
  if (code === 'PAST_DUE') return 'danger'
  if (code === 'OPEN') return 'warn'
  if (code === 'PAYMENT_SUBMITTED') return 'info'
  if (code === 'CLOSED' || isPaid) return 'ok'
  return 'info'
}

function invoiceStatusLabel(status?: string): string {
  const code = (status || '').toUpperCase()
  if (code === 'OPEN') return t('redwood.billingInvoices.statusOpen')
  if (code === 'PAST_DUE') return t('redwood.billingInvoices.statusPastDue')
  if (code === 'PAYMENT_SUBMITTED') return t('redwood.billingInvoices.statusSubmitted')
  if (code === 'CLOSED') return t('redwood.billingInvoices.statusClosed')
  return status || '—'
}

async function loadData() {
  const id = tenantId.value
  mainController?.abort()
  if (!id) {
    data.value = null
    loading.value = false
    error.value = ''
    return
  }
  const active = new AbortController()
  mainController = active
  loading.value = true
  error.value = ''
  try {
    const res = await getBillingInvoices(id, {}, active.signal)
    if (disposed || active.signal.aborted) return
    data.value = res
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    error.value = tenantError(cause) || t('redwood.billingInvoices.loadFailed')
  } finally {
    if (!disposed && !active.signal.aborted) loading.value = false
  }
}

function clearSearch() {
  searchInput.value = ''
  currentPage.value = 1
}

function resetFilters() {
  statusFilter.value = 'ALL'
  searchInput.value = ''
  currentPage.value = 1
}

async function openInvoiceLines(inv: OciInvoiceSummary) {
  if (!tenantId.value) return
  activeInvoice.value = inv
  linesOpen.value = true
  linesError.value = ''
  invoiceLines.value = []
  linesController?.abort()
  linesLoading.value = false
  if (!inv.internalInvoiceId) return
  const active = new AbortController()
  linesController = active
  linesLoading.value = true
  try {
    const rows = await getBillingInvoiceLines(tenantId.value, inv.internalInvoiceId, active.signal)
    if (disposed || active.signal.aborted) return
    invoiceLines.value = rows
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    linesError.value = tenantError(cause) || t('redwood.billingInvoices.linesLoadFailed')
  } finally {
    if (!disposed && !active.signal.aborted) linesLoading.value = false
  }
}

function downloadPdf(inv: OciInvoiceSummary) {
  if (!tenantId.value || !inv.internalInvoiceId) {
    ElMessage.warning(t('redwood.billingInvoices.loadFailed'))
    return
  }
  const url = getBillingInvoicePdfUrl(tenantId.value, inv.internalInvoiceId)
  window.open(url, '_blank', 'noopener,noreferrer')
}

watch([searchInput, statusFilter], () => {
  currentPage.value = 1
})

watch(totalPages, total => {
  if (currentPage.value > total) currentPage.value = total
})

watch(tenantId, () => {
  linesController?.abort()
  linesOpen.value = false
  activeInvoice.value = null
  data.value = null
  statusFilter.value = 'ALL'
  searchInput.value = ''
  currentPage.value = 1
  void loadData()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  mainController?.abort()
  linesController?.abort()
})
</script>

<template>
  <div class="rw-bill-wrap">
    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-receipt-text-outline rw-empty-ic" aria-hidden="true" />
      <p>{{ t('redwood.billingInvoices.needTenant') }}</p>
    </div>

    <template v-else>
      <header class="rw-bill-banner">
        <div class="rw-bill-title-group">
          <div class="rw-res-tile" aria-hidden="true">
            <i class="i-mdi-receipt-text-outline" />
          </div>
          <div>
            <h1>{{ t('redwood.billingInvoices.title') }}</h1>
            <p class="rw-bill-sub">
              <span>{{ t('redwood.billingInvoices.subtitle') }}</span>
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
            <span>{{ t('redwood.billingInvoices.openConsoleBilling') }}</span>
          </a>
          <button
            type="button"
            class="rw-btn rw-btn-sm rw-btn-primary"
            :disabled="loading"
            @click="loadData"
          >
            <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
            <span>{{ t('redwood.billingInvoices.refresh') }}</span>
          </button>
        </div>
      </header>

      <PageErrorNotice v-if="error">
        <p>{{ error }}</p>
        <GhostBtn @click="loadData">{{ t('tenant.common.retry') }}</GhostBtn>
      </PageErrorNotice>

      <div v-if="warnings.length" class="rw-warn-bar" role="status">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <div class="rw-warn-copy">
          <strong>{{ t('redwood.billingInvoices.warningPrefix') }}</strong>
          <span>{{ warnings.join(' · ') }}</span>
        </div>
      </div>

      <!-- KPI Metric Strip -->
      <section class="rw-kpi-grid" aria-label="Billing summary">
        <article class="rw-kpi-card rw-kpi-pine">
          <div class="rw-kpi-label">{{ t('redwood.billingInvoices.kpiTotalInvoices') }}</div>
          <div class="rw-kpi-value rw-mono">{{ summary.totalInvoices }}</div>
          <div class="rw-kpi-sub">
            {{ t('redwood.billingInvoices.kpiInvoicesBreakdown', { paid: summary.paidCount, open: summary.openCount }) }}
          </div>
        </article>

        <article class="rw-kpi-card" :class="hasBalanceDue ? 'rw-kpi-danger' : 'rw-kpi-ok'">
          <div class="rw-kpi-label">{{ t('redwood.billingInvoices.kpiAmountDue') }}</div>
          <div class="rw-kpi-value rw-mono" :class="{ 'is-danger': hasBalanceDue }">
            {{ formatMoney(summary.totalDue, summary.currencyCode) }}
          </div>
          <div class="rw-kpi-sub">
            <span v-if="summary.pastDueCount > 0" class="is-danger">
              {{ t('redwood.billingInvoices.kpiPastDueHint', { count: summary.pastDueCount }) }}
            </span>
            <span v-else>{{ t('redwood.billingInvoices.kpiAllClear') }}</span>
          </div>
        </article>

        <article class="rw-kpi-card rw-kpi-ok">
          <div class="rw-kpi-label">{{ t('redwood.billingInvoices.kpiCredited') }}</div>
          <div class="rw-kpi-value rw-mono">{{ formatMoney(summary.totalCredited, summary.currencyCode) }}</div>
          <div class="rw-kpi-sub">
            {{ t('redwood.billingInvoices.kpiBilledTotal', { amount: formatMoney(summary.totalAmount, summary.currencyCode) }) }}
          </div>
        </article>

        <article class="rw-kpi-card rw-kpi-neutral">
          <div class="rw-kpi-label">{{ t('redwood.billingInvoices.kpiPlan') }}</div>
          <div class="rw-kpi-value rw-kpi-value-sm">{{ planLabel(data?.subscription?.planType) }}</div>
          <div class="rw-kpi-sub rw-mono">
            {{ data?.subscription?.currencyCode || summary.currencyCode }}
            <span v-if="data?.subscription?.upgradeState"> · {{ upgradeStateLabel(data.subscription.upgradeState) }}</span>
          </div>
        </article>
      </section>

      <!-- Visual Analytics: Monthly Trend Stacked Bar + Settlement Status Donut -->
      <RedwoodBillingInvoicesCharts
        :invoices="data?.invoices || []"
        :summary="summary"
        :loading="loading"
      />

      <!-- Row 1: Subscription & Payment Methods + Billing Profile (Equal-Height 1.45fr : 1fr) -->
      <div class="rw-detail-grid" v-loading="loading" :element-loading-text="t('pageLoading.loading')">
        <section class="rw-card">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ t('redwood.billingInvoices.paymentMethodsTitle') }}</h3>
              <span class="rw-count-badge">{{ data?.paymentOptions?.length || 0 }}</span>
            </div>
          </div>

          <div v-if="loading && !data" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>

          <div v-else class="rw-pay-list">
            <!-- Subscription Plan Highlight Row -->
            <article v-if="data?.subscription" class="rw-pay-item rw-sub-plan-row">
              <span class="rw-pay-tile rw-pay-tile-plan" aria-hidden="true">
                <i class="i-mdi-file-document-check-outline" />
              </span>
              <div class="rw-pay-body">
                <div class="rw-pay-top">
                  <strong>{{ planLabel(data.subscription.planType) }}</strong>
                  <span
                    v-if="data.subscription.upgradeState"
                    class="rw-status rw-status-sm rw-mono"
                    :class="upgradeTone(data.subscription.upgradeState)"
                  >
                    {{ data.subscription.upgradeState }}
                  </span>
                </div>
                <div v-if="subscriptionSubline" class="rw-pay-meta rw-mono">
                  <span>{{ subscriptionSubline }}</span>
                </div>
              </div>
            </article>

            <!-- Bound Payment Options -->
            <template v-if="data?.paymentOptions?.length">
              <article
                v-for="(opt, idx) in data.paymentOptions"
                :key="`${opt.type}-${opt.lastDigits || opt.emailAddress || idx}`"
                class="rw-pay-item"
              >
                <span class="rw-pay-tile" aria-hidden="true">
                  <i :class="opt.type === 'PAYPAL' ? 'i-mdi-wallet-outline' : 'i-mdi-credit-card-outline'" />
                </span>
                <div class="rw-pay-body">
                  <div class="rw-pay-top">
                    <strong>
                      <template v-if="opt.type === 'CREDIT_CARD'">
                        {{ opt.cardType || t('redwood.billingInvoices.paymentCardLabel') }}
                        <span v-if="opt.lastDigits" class="rw-mono"> •••• {{ opt.lastDigits }}</span>
                      </template>
                      <template v-else-if="opt.type === 'PAYPAL'">
                        {{ t('redwood.billingInvoices.paymentPaypalLabel') }}
                      </template>
                      <template v-else>
                        {{ opt.cardType || opt.type }}
                      </template>
                    </strong>
                    <span v-if="opt.timeExpiration" class="rw-pill rw-mono">
                      {{ formatCardExpiry(opt.timeExpiration) }}
                    </span>
                  </div>
                  <div class="rw-pay-meta">
                    <span v-if="opt.nameOnCard">{{ opt.nameOnCard }}</span>
                    <span v-if="opt.emailAddress" class="rw-mono">{{ opt.emailAddress }}</span>
                    <span v-if="opt.billingAgreementId" class="rw-mono">
                      {{ t('redwood.billingInvoices.paymentAgreement') }}: {{ opt.billingAgreementId }}
                    </span>
                  </div>
                </div>
              </article>
            </template>

            <div v-else class="rw-sub-empty rw-sub-empty-col">
              <i class="i-mdi-credit-card-off-outline rw-empty-ic" aria-hidden="true" />
              <span>{{ t('redwood.billingInvoices.paymentEmpty') }}</span>
            </div>
          </div>

          <div class="rw-card-foot">
            <a
              :href="consoleUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="rw-foot-link"
            >
              <span class="rw-foot-left">
                <i class="i-mdi-compass-outline" aria-hidden="true" />
                <span>{{ t('redwood.billingInvoices.managePaymentInConsole') }}</span>
              </span>
              <i class="i-mdi-arrow-top-right" aria-hidden="true" />
            </a>
          </div>
        </section>

        <section class="rw-card">
          <div class="rw-card-head">
            <h3>{{ t('redwood.billingInvoices.billingProfileTitle') }}</h3>
            <span v-if="data?.subscription?.subscriptionPlanNumber" class="rw-card-id rw-mono">
              #{{ data.subscription.subscriptionPlanNumber }}
            </span>
          </div>

          <div v-if="loading && !data" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>

          <div v-else-if="data?.subscription || data?.billingAddress" class="rw-card-body">
            <dl class="rw-kv-grid">
              <div>
                <dt>{{ t('redwood.billingInvoices.planType') }}</dt>
                <dd>{{ planLabel(data?.subscription?.planType) }}</dd>
              </div>
              <div>
                <dt>{{ t('redwood.billingInvoices.accountType') }}</dt>
                <dd class="rw-mono">{{ data?.subscription?.accountType || '—' }}</dd>
              </div>
              <div>
                <dt>{{ t('redwood.billingInvoices.upgradeState') }}</dt>
                <dd>{{ upgradeStateLabel(data?.subscription?.upgradeState) }}</dd>
              </div>
              <div>
                <dt>{{ t('redwood.billingInvoices.planStarted') }}</dt>
                <dd class="rw-mono">{{ data?.subscription?.timeStart || '—' }}</dd>
              </div>
              <div v-if="data?.subscription?.timePlanUpgrade">
                <dt>{{ t('redwood.billingInvoices.planUpgraded') }}</dt>
                <dd class="rw-mono">{{ data.subscription.timePlanUpgrade }}</dd>
              </div>
              <div v-if="data?.billingAddress?.contactName || data?.billingAddress?.companyName">
                <dt>{{ t('redwood.billingInvoices.billingContact') }}</dt>
                <dd>{{ data.billingAddress.contactName || data.billingAddress.companyName }}</dd>
              </div>
              <div v-if="data?.billingAddress?.emailAddress" class="rw-kv-full">
                <dt>{{ t('redwood.billingInvoices.billingEmail') }}</dt>
                <dd><RedwoodCopyValue :value="data.billingAddress.emailAddress" show-copy-label /></dd>
              </div>
              <div v-if="formattedBillingAddress" class="rw-kv-full">
                <dt>{{ t('redwood.billingInvoices.billingAddress') }}</dt>
                <dd>{{ formattedBillingAddress }}</dd>
              </div>
            </dl>
          </div>

          <div v-else class="rw-sub-empty">
            {{ t('redwood.billingInvoices.profileEmpty') }}
          </div>
        </section>
      </div>

      <!-- Row 2: Invoice History Table -->
      <section class="rw-card">
        <div class="rw-card-head rw-table-head-bar">
          <div class="rw-head-title-wrap">
            <h3>{{ t('redwood.billingInvoices.historyTitle') }}</h3>
            <span class="rw-count-badge">{{ filteredInvoices.length }}</span>
          </div>

          <div class="rw-toolbar-right">
            <label v-if="compact" class="rw-status-filter">
              {{ t('redwood.billingInvoices.colStatus') }}
              <select v-model="statusFilter">
                <option v-for="chip in statusChips" :key="chip.key" :value="chip.key">
                  {{ chip.label }} ({{ chip.count }})
                </option>
              </select>
            </label>
            <div v-else class="rw-chip-group" role="group" :aria-label="t('redwood.billingInvoices.colStatus')">
              <button
                v-for="chip in statusChips"
                :key="chip.key"
                type="button"
                class="rw-chip"
                :class="{ active: statusFilter === chip.key }"
                :aria-pressed="statusFilter === chip.key"
                @click="statusFilter = chip.key"
              >
                <span>{{ chip.label }}</span>
                <span class="rw-chip-cnt rw-mono">{{ chip.count }}</span>
              </button>
            </div>

            <div class="rw-search-box">
              <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
              <input
                v-model="searchInput"
                type="search"
                :aria-label="t('redwood.billingInvoices.searchPlaceholder')"
                :placeholder="t('redwood.billingInvoices.searchPlaceholder')"
              />
              <button v-if="searchInput" type="button" class="rw-search-clear" :aria-label="t('header.clearSearch')" @click="clearSearch">
                <i class="i-mdi-close" aria-hidden="true" />
              </button>
            </div>
          </div>
        </div>

        <div v-if="loading && !data" class="rw-sub-empty">
          {{ t('pageLoading.loading') }}
        </div>

        <div v-else-if="filteredInvoices.length" class="rw-table-wrap">
          <ul v-if="compact" class="rw-invoice-list">
            <li v-for="inv in paginatedInvoices" :key="inv.internalInvoiceId || inv.invoiceId || inv.invoiceNumber">
              <button type="button" class="rw-invoice-card" aria-haspopup="dialog" @click="openInvoiceLines(inv)">
                <span class="rw-invoice-card-body">
                  <strong class="rw-inv-no rw-mono">{{ inv.invoiceNumber || inv.invoiceId || '—' }}</strong>
                  <span class="rw-status rw-status-sm" :class="invoiceStatusTone(inv.invoiceStatus, inv.isPaid)">
                    <span class="rw-dot" aria-hidden="true" />{{ invoiceStatusLabel(inv.invoiceStatus) }}
                  </span>
                </span>
                <span class="rw-invoice-balance">
                  <span>{{ t('redwood.billingInvoices.colDue') }}</span>
                  <strong class="rw-mono" :class="{ 'is-danger-cell': Number(inv.invoiceAmountDue) > 0 }">
                    {{ formatMoney(inv.invoiceAmountDue, inv.currencyCode) }}
                  </strong>
                </span>
                <i class="i-mdi-chevron-right" aria-hidden="true" />
              </button>
            </li>
          </ul>
          <table v-else class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('redwood.billingInvoices.colInvoiceNo') }}</th>
                <th scope="col">{{ t('redwood.billingInvoices.colStatus') }}</th>
                <th scope="col">{{ t('redwood.billingInvoices.colInvoiceDate') }}</th>
                <th scope="col">{{ t('redwood.billingInvoices.colDueDate') }}</th>
                <th scope="col" class="num">{{ t('redwood.billingInvoices.colAmount') }}</th>
                <th scope="col" class="num">{{ t('redwood.billingInvoices.colDue') }}</th>
                <th scope="col" class="num">{{ t('redwood.billingInvoices.colCredited') }}</th>
                <th scope="col">{{ t('redwood.billingInvoices.colLastPayment') }}</th>
                <th scope="col" class="act">{{ t('redwood.billingInvoices.colActions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="inv in paginatedInvoices" :key="inv.internalInvoiceId || inv.invoiceId || inv.invoiceNumber">
                <td>
                  <div class="rw-inv-no rw-mono">{{ inv.invoiceNumber || inv.invoiceId || '—' }}</div>
                  <div class="rw-mini-sub">
                    {{ inv.invoiceType || 'USAGE' }}
                    <span v-if="inv.invoiceRefNumber"> · {{ inv.invoiceRefNumber }}</span>
                  </div>
                </td>
                <td>
                  <span class="rw-status rw-status-sm" :class="invoiceStatusTone(inv.invoiceStatus, inv.isPaid)">
                    <span class="rw-dot" aria-hidden="true" />
                    <span>{{ invoiceStatusLabel(inv.invoiceStatus) }}</span>
                  </span>
                </td>
                <td class="rw-mono">{{ inv.timeInvoice || '—' }}</td>
                <td class="rw-mono">{{ inv.timeInvoiceDue || '—' }}</td>
                <td class="rw-mono num">{{ formatMoney(inv.invoiceAmount, inv.currencyCode) }}</td>
                <td class="rw-mono num" :class="{ 'is-danger-cell': Number(inv.invoiceAmountDue || 0) > 0 }">
                  {{ formatMoney(inv.invoiceAmountDue, inv.currencyCode) }}
                </td>
                <td class="rw-mono num">{{ formatMoney(inv.invoiceAmountCredited, inv.currencyCode) }}</td>
                <td>
                  <template v-if="inv.lastPayment">
                    <div class="rw-mono">
                      {{ inv.lastPayment.cardType || inv.lastPayment.method }}
                      <span v-if="inv.lastPayment.lastDigits">••{{ inv.lastPayment.lastDigits }}</span>
                    </div>
                    <div class="rw-mini-sub rw-mono">{{ inv.lastPayment.timePaidOn || '—' }}</div>
                  </template>
                  <span v-else class="rw-muted">—</span>
                </td>
                <td class="act">
                  <div class="rw-row-acts">
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs"
                      :disabled="!inv.internalInvoiceId"
                      @click="openInvoiceLines(inv)"
                    >
                      <i class="i-mdi-format-list-bulleted" aria-hidden="true" />
                      <span>{{ t('redwood.billingInvoices.btnLines') }}</span>
                    </button>
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-pine-outline"
                      :disabled="!inv.internalInvoiceId"
                      @click="downloadPdf(inv)"
                    >
                      <i class="i-mdi-file-pdf-box" aria-hidden="true" />
                      <span>{{ t('redwood.billingInvoices.btnPdf') }}</span>
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
          <div class="rw-pager-bar">
            <div class="rw-pager-meta">
              <span class="rw-mono">{{ pageRangeText }}</span>
              <label class="rw-pager-size">
                <select :value="pageSize" @change="handlePageSizeChange">
                  <option v-for="size in pageSizeOptions" :key="size" :value="size">
                    {{ locale === 'en' ? `${size} / page` : `${size} 条/页` }}
                  </option>
                </select>
              </label>
            </div>
            <div class="rw-pager-nav">
              <button
                type="button"
                class="rw-pager-btn"
                :disabled="currentPage <= 1"
                @click="goToPage(currentPage - 1)"
              >
                <i class="i-mdi-chevron-left" aria-hidden="true" />
                <span>{{ t('redwood.prevPage') }}</span>
              </button>
              <template v-for="(item, idx) in visiblePageNumbers" :key="`${item}-${idx}`">
                <span v-if="item === 'ellipsis'" class="rw-pager-ellipsis">…</span>
                <button
                  v-else
                  type="button"
                  class="rw-pager-num rw-mono"
                  :class="{ active: item === currentPage }"
                  :aria-current="item === currentPage ? 'page' : undefined"
                  @click="goToPage(item)"
                >
                  {{ item }}
                </button>
              </template>
              <button
                type="button"
                class="rw-pager-btn"
                :disabled="currentPage >= totalPages"
                @click="goToPage(currentPage + 1)"
              >
                <span>{{ t('redwood.nextPage') }}</span>
                <i class="i-mdi-chevron-right" aria-hidden="true" />
              </button>
            </div>
          </div>
        </div>

        <div v-else class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-receipt-text-check-outline rw-empty-ic" aria-hidden="true" />
          <strong>
            {{
              statusFilter !== 'ALL'
                ? t('redwood.billingInvoices.emptyInvoicesFiltered', { status: activeStatusLabel })
                : t('redwood.billingInvoices.emptyInvoices')
            }}
          </strong>
          <span class="rw-empty-hint">{{ t('redwood.billingInvoices.emptyInvoicesHint') }}</span>
          <button v-if="isFiltered" type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="resetFilters">
            {{ t('redwood.billingInvoices.resetFilter') }}
          </button>
        </div>
      </section>
    </template>

    <!-- Invoice Line Items Slide-Out Drawer -->
    <el-drawer
      v-model="linesOpen"
      :title="t('redwood.billingInvoices.drawerTitle', { invoiceNo: activeInvoice?.invoiceNumber || activeInvoice?.invoiceId || '' })"
      size="min(680px, 100%)"
      destroy-on-close
    >
      <div v-if="activeInvoice" class="rw-drawer-summary">
        <dl v-if="compact" class="rw-kv-grid rw-invoice-facts">
          <div class="rw-kv-full">
            <dt>{{ t('redwood.billingInvoices.colInvoiceNo') }}</dt>
            <dd class="rw-mono">
              {{ activeInvoice.invoiceNumber || activeInvoice.invoiceId || '—' }}
              · {{ activeInvoice.invoiceType || 'USAGE' }}
              <template v-if="activeInvoice.invoiceRefNumber"> · {{ activeInvoice.invoiceRefNumber }}</template>
            </dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colStatus') }}</dt>
            <dd>{{ invoiceStatusLabel(activeInvoice.invoiceStatus) }}</dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colDue') }}</dt>
            <dd>{{ formatMoney(activeInvoice.invoiceAmountDue, activeInvoice.currencyCode) }}</dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colInvoiceDate') }}</dt>
            <dd>{{ activeInvoice.timeInvoice || '—' }}</dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colDueDate') }}</dt>
            <dd>{{ activeInvoice.timeInvoiceDue || '—' }}</dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colAmount') }}</dt>
            <dd>{{ formatMoney(activeInvoice.invoiceAmount, activeInvoice.currencyCode) }}</dd>
          </div>
          <div>
            <dt>{{ t('redwood.billingInvoices.colCredited') }}</dt>
            <dd>{{ formatMoney(activeInvoice.invoiceAmountCredited, activeInvoice.currencyCode) }}</dd>
          </div>
          <div class="rw-kv-full">
            <dt>{{ t('redwood.billingInvoices.colLastPayment') }}</dt>
            <dd v-if="activeInvoice.lastPayment">
              {{ activeInvoice.lastPayment.cardType || activeInvoice.lastPayment.method }}
              <template v-if="activeInvoice.lastPayment.lastDigits">••{{ activeInvoice.lastPayment.lastDigits }}</template>
              {{ activeInvoice.lastPayment.timePaidOn }}
            </dd>
            <dd v-else>—</dd>
          </div>
        </dl>
        <span v-else>
          {{
            t('redwood.billingInvoices.drawerSummary', {
              date: activeInvoice.timeInvoice || '—',
              amount: formatMoney(activeInvoice.invoiceAmount, activeInvoice.currencyCode),
              due: formatMoney(activeInvoice.invoiceAmountDue, activeInvoice.currencyCode),
            })
          }}
        </span>
        <button
          type="button"
          class="rw-btn rw-btn-xs rw-btn-pine-outline"
          :disabled="!activeInvoice.internalInvoiceId"
          @click="downloadPdf(activeInvoice)"
        >
          <i class="i-mdi-download" aria-hidden="true" />
          <span>{{ t('redwood.billingInvoices.drawerDownloadPdf') }}</span>
        </button>
      </div>

      <div v-if="linesLoading" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>
      <PageErrorNotice v-else-if="linesError">
        <p>{{ linesError }}</p>
      </PageErrorNotice>
      <div v-else-if="invoiceLines.length" class="rw-table-wrap">
        <table class="rw-data-table rw-line-items">
          <thead>
            <tr>
              <th scope="col">{{ t('redwood.billingInvoices.lineProduct') }}</th>
              <th scope="col">{{ t('redwood.billingInvoices.linePeriod') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingInvoices.lineQty') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingInvoices.lineUnitPrice') }}</th>
              <th scope="col" class="num">{{ t('redwood.billingInvoices.lineTotal') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(line, idx) in invoiceLines" :key="`${line.partNumber || idx}-${idx}`">
              <td>
                <div class="rw-inv-no">{{ line.product || '—' }}</div>
                <div v-if="line.partNumber || line.orderNo" class="rw-mini-sub rw-mono">
                  {{ [line.partNumber, line.orderNo].filter(Boolean).join(' · ') }}
                </div>
              </td>
              <td class="rw-mono" :data-label="t('redwood.billingInvoices.linePeriod')">
                <span>{{ line.timeStart || '—' }}<template v-if="line.timeEnd"> ~ {{ line.timeEnd }}</template></span>
              </td>
              <td class="rw-mono num" :data-label="t('redwood.billingInvoices.lineQty')">{{ line.quantity ?? '—' }}</td>
              <td class="rw-mono num" :data-label="t('redwood.billingInvoices.lineUnitPrice')">
                {{ line.netUnitPrice != null ? formatMoney(line.netUnitPrice, line.currencyCode) : '—' }}
              </td>
              <td class="rw-mono num" :data-label="t('redwood.billingInvoices.lineTotal')">
                {{ line.totalPrice != null ? formatMoney(line.totalPrice, line.currencyCode) : '—' }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else class="rw-sub-empty">{{ t('redwood.billingInvoices.linesEmpty') }}</div>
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
  font-size: 17px;
  padding-top: 3px;
}
.rw-kpi-value.is-danger,
.rw-kpi-sub .is-danger {
  color: var(--rw-danger);
}
.rw-kpi-sub {
  font-size: 12px;
  color: var(--rw-text-muted);
}

.rw-detail-grid {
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
.rw-card-id {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-card-body {
  padding: 16px;
  flex: 1;
}

.rw-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 16px;
  margin: 0;
}
.rw-kv-full {
  grid-column: 1 / -1;
}
.rw-kv-grid dt {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--rw-text-muted);
  margin-bottom: 3px;
}
.rw-kv-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 500;
  color: var(--rw-text);
  word-break: break-word;
}

.rw-pay-list {
  display: flex;
  flex-direction: column;
  flex: 1;
}
.rw-pay-item {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 16px;
  border-bottom: 1px solid var(--rw-divider);
}
.rw-pay-item:last-child {
  border-bottom: 0;
}
.rw-pay-tile {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 36px;
  height: 36px;
  border-radius: 4px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-size: 19px;
  flex-shrink: 0;
}
.rw-pay-tile-plan {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-sub-plan-row {
  background: var(--rw-banner);
}
.rw-card-foot {
  border-top: 1px solid var(--rw-divider);
  background: var(--rw-surface);
}
.rw-foot-link {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 11px 16px;
  color: var(--rw-pine);
  font-size: 13px;
  font-weight: 600;
  text-decoration: none;
}
.rw-foot-link:hover {
  background: var(--rw-pine-bg);
}
.rw-foot-left {
  display: inline-flex;
  align-items: center;
  gap: 7px;
}
.rw-pay-body {
  flex: 1;
  min-width: 0;
}
.rw-pay-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 13.5px;
  color: var(--rw-text);
}
.rw-pay-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px;
  margin-top: 4px;
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pill {
  padding: 2px 7px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 600;
}

.rw-toolbar-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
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
  display: inline-flex;
  align-items: center;
  gap: 5px;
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
.rw-chip-cnt {
  font-size: 11px;
  opacity: 0.78;
}
.rw-chip.active .rw-chip-cnt {
  opacity: 0.95;
}

.rw-search-box {
  position: relative;
  display: flex;
  align-items: center;
  width: 220px;
}
.rw-search-box input {
  width: 100%;
  height: 30px;
  padding: 0 26px 0 28px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12.5px;
}
.rw-search-box input:focus {
  outline: 2px solid var(--rw-pine);
  outline-offset: -1px;
  border-color: var(--rw-pine);
}
.rw-search-ic {
  position: absolute;
  left: 8px;
  font-size: 15px;
  color: var(--rw-text-muted);
  pointer-events: none;
}
.rw-search-clear {
  position: absolute;
  right: 4px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border: 0;
  background: transparent;
  color: var(--rw-text-muted);
  cursor: pointer;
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
  padding: 10px 12px;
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
.rw-inv-no {
  font-weight: 600;
  color: var(--rw-text);
}
.rw-mini-sub {
  font-size: 11.5px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.is-danger-cell {
  color: var(--rw-danger);
  font-weight: 700;
}
.rw-row-acts {
  display: inline-flex;
  align-items: center;
  gap: 6px;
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
.rw-status.warn { background: var(--rw-warn-bg); color: var(--rw-warn); }
.rw-status.danger { background: var(--rw-danger-bg); color: var(--rw-danger); }
.rw-status.info { background: var(--rw-pine-bg); color: var(--rw-pine); }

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

.rw-drawer-summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 10px 12px;
  margin-bottom: 14px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-banner);
  font-size: 12.5px;
  color: var(--rw-text-2);
}

.rw-pager-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 18px;
  border-top: 1px solid var(--rw-divider);
  background: var(--rw-surface);
}
.rw-pager-meta {
  display: inline-flex;
  align-items: center;
  gap: 12px;
  font-size: 12.5px;
  color: var(--rw-text-muted);
}
.rw-pager-size select {
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12.5px;
  cursor: pointer;
}
.rw-pager-nav {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-wrap: wrap;
}
.rw-pager-btn,
.rw-pager-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 3px;
  height: 28px;
  min-width: 28px;
  padding: 0 8px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12.5px;
  cursor: pointer;
}
.rw-pager-btn:hover:not(:disabled),
.rw-pager-num:hover:not(.active) {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-pager-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}
.rw-pager-num.active {
  border-color: var(--rw-pine);
  background: var(--rw-pine);
  color: #ffffff;
  font-weight: 600;
}
.rw-pager-ellipsis {
  padding: 0 4px;
  color: var(--rw-text-muted);
  font-size: 12.5px;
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
  .rw-detail-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 760px) {
  .rw-table-head-bar .rw-toolbar-right {
    flex-basis: 100%;
    min-width: 0;
  }
  .rw-status-filter {
    display: flex;
    align-items: center;
    gap: 8px;
    color: var(--rw-text-2);
    font-size: 13px;
  }
  .rw-status-filter select,
  .rw-search-box input {
    min-height: 36px;
    font-size: 16px;
  }
  .rw-status-filter select {
    border: 1px solid var(--rw-border-strong);
    border-radius: 4px;
    padding: 0 8px;
    background: var(--rw-surface);
    color: var(--rw-text);
  }
  .rw-invoice-list { margin: 0; padding: 0; list-style: none; }
  .rw-invoice-list li + li { border-top: 1px solid var(--rw-divider); }
  .rw-invoice-card {
    display: grid;
    grid-template-columns: minmax(0, 1fr) minmax(0, auto) auto;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 14px 12px;
    border: 0;
    background: var(--rw-surface);
    color: var(--rw-text);
    text-align: start;
    font: inherit;
    cursor: pointer;
  }
  .rw-invoice-card:focus-visible {
    outline: 2px solid var(--rw-pine);
    outline-offset: -2px;
  }
  .rw-invoice-card-body, .rw-invoice-balance { display: grid; min-width: 0; gap: 5px; overflow-wrap: anywhere; }
  .rw-invoice-card-body { justify-items: start; }
  .rw-invoice-card-body .rw-status { white-space: normal; }
  .rw-invoice-balance { justify-items: end; text-align: end; }
  .rw-invoice-balance > span, .rw-invoice-card > i { color: var(--rw-text-muted); }
  .rw-invoice-balance > span { font-size: 12px; }
  .rw-invoice-facts { width: 100%; }
  .rw-drawer-summary .rw-btn { min-height: 40px; }
  .rw-line-items, .rw-line-items tbody, .rw-line-items tr { display: block; }
  .rw-line-items thead {
    position: absolute;
    width: 1px;
    height: 1px;
    overflow: hidden;
    clip-path: inset(50%);
  }
  .rw-line-items tr { border: 1px solid var(--rw-border); border-radius: 6px; padding: 8px 12px; }
  .rw-line-items tr + tr { margin-top: 8px; }
  .rw-line-items td, .rw-line-items td.num {
    display: block;
    padding: 4px 0;
    border: 0;
    white-space: normal;
    overflow-wrap: anywhere;
  }
  .rw-line-items td[data-label] { display: grid; grid-template-columns: 1fr 2fr; gap: 10px; text-align: end; }
  .rw-line-items td[data-label]::before { content: attr(data-label); text-align: start; font-family: var(--sans); color: var(--rw-text-muted); }
}
@media (max-width: 640px) {
  .rw-kpi-grid {
    grid-template-columns: 1fr;
  }
  .rw-search-box {
    width: 100%;
  }
}
</style>
