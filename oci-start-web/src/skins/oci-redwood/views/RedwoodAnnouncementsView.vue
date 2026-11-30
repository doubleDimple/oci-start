<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { isCancel } from 'axios'
import { ElMessage } from 'element-plus'
import DOMPurify from 'dompurify'
import { marked } from 'marked'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import {
  acknowledgeOciAnnouncement,
  getOciAnnouncementDetail,
  listOciAnnouncements,
  type OciAnnouncementDetail,
  type OciAnnouncementSummary,
  type OciAnnouncementsResponse,
} from '@/api/ociAnnouncements'
import { tenantError } from '@/api/tenant'
import { buildCloudAnnouncementsUrl } from '@/utils/cloudConsoleLinks'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()

const tenantId = computed(() => {
  const fromQuery = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return fromQuery || scope.effectiveTenantId || ''
})

const data = ref<OciAnnouncementsResponse | null>(null)
const loading = ref(false)
const error = ref('')
const activeSection = ref<'announcements' | 'subscriptions'>('announcements')
const typeFilter = ref<string>('ALL')
const activeOnly = ref(true)
const unreadOnly = ref(false)
const searchInput = ref('')
const appliedSearch = ref('')
const ackingId = ref('')

// Detail drawer state
const detailOpen = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const detailData = ref<OciAnnouncementDetail | null>(null)

let mainController: AbortController | undefined
let detailController: AbortController | undefined
let disposed = false

const typeChips = computed(() => [
  { key: 'ALL', label: t('redwood.announcements.typeAll') },
  { key: 'ACTION_REQUIRED', label: t('redwood.announcements.typeActionRequired') },
  { key: 'EMERGENCY_MAINTENANCE', label: t('redwood.announcements.typeEmergency') },
  { key: 'PLANNED_CHANGE', label: t('redwood.announcements.typePlanned') },
  { key: 'INFORMATION', label: t('redwood.announcements.typeInfo') },
])

const consoleUrl = computed(() => {
  const cached = tenantId.value ? scope.tenantDetailCache[tenantId.value] : null
  return buildCloudAnnouncementsUrl({
    regionEn: data.value?.region || cached?.regionEn || cached?.region,
    tenancyName: data.value?.tenancyName || cached?.tenancyName,
    emailAddress: cached?.emailAddress,
    registerDetail: cached?.registerDetail,
  })
})

const summary = computed(() => data.value?.summary || {
  total: 0,
  activeCount: 0,
  actionRequiredCount: 0,
  emergencyCount: 0,
  unreadCount: 0,
  bannerCount: 0,
  subscriptionCount: 0,
})

const urgentTotal = computed(() => (summary.value.actionRequiredCount || 0) + (summary.value.emergencyCount || 0))

const warnings = computed(() => {
  const list: string[] = []
  if (data.value?.announcementsWarning) list.push(data.value.announcementsWarning)
  if (data.value?.subscriptionsWarning && activeSection.value === 'subscriptions') {
    list.push(data.value.subscriptionsWarning)
  }
  return list
})

const visibleAnnouncements = computed(() => {
  const list = data.value?.announcements || []
  const kw = searchInput.value.trim().toLowerCase()
  return list.filter(item => {
    if (unreadOnly.value && item.acknowledged) return false
    if (typeFilter.value !== 'ALL') {
      const code = (item.announcementType || '').toUpperCase()
      if (typeFilter.value === 'EMERGENCY_MAINTENANCE') {
        if (!code.startsWith('EMERGENCY') && code !== 'PRODUCTION_EVENT_NOTIFICATION') return false
      } else if (typeFilter.value === 'PLANNED_CHANGE') {
        if (!code.startsWith('PLANNED') && code !== 'SCHEDULED_MAINTENANCE') return false
      } else if (code !== typeFilter.value) {
        return false
      }
    }
    if (!kw) return true
    const text = [
      item.summary,
      item.referenceTicketNumber,
      item.announcementType,
      ...(item.services || []),
      ...(item.affectedRegions || []),
    ]
      .filter(Boolean)
      .join(' ')
      .toLowerCase()
    return text.includes(kw)
  })
})

const sanitizedDescription = computed(() => {
  const raw = detailData.value?.description || ''
  if (!raw.trim()) return ''
  const looksHtml = /<[a-z][\s\S]*>/i.test(raw)
  const html = looksHtml ? raw : String(marked.parse(raw, { async: false }))
  return DOMPurify.sanitize(html, {
    USE_PROFILES: { html: true },
    ADD_ATTR: ['target', 'rel'],
  })
})

const sanitizedAdditionalInfo = computed(() => {
  const raw = detailData.value?.additionalInformation || ''
  if (!raw.trim()) return ''
  const looksHtml = /<[a-z][\s\S]*>/i.test(raw)
  const html = looksHtml ? raw : String(marked.parse(raw, { async: false }))
  return DOMPurify.sanitize(html, { USE_PROFILES: { html: true } })
})

function formatDateTime(raw?: string): string {
  if (!raw) return '—'
  const date = new Date(raw)
  if (Number.isNaN(date.getTime())) return raw
  return new Intl.DateTimeFormat(locale.value === 'en' ? 'en-US' : 'zh-CN', {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
    hour12: false,
  }).format(date)
}

function typeTone(type?: string): 'danger' | 'warn' | 'info' | 'ok' {
  const code = (type || '').toUpperCase()
  if (code === 'ACTION_REQUIRED' || code.startsWith('EMERGENCY') || code === 'PRODUCTION_EVENT_NOTIFICATION') {
    return 'danger'
  }
  if (code === 'ACTION_RECOMMENDED' || code.startsWith('PLANNED') || code === 'SCHEDULED_MAINTENANCE') {
    return 'warn'
  }
  if (code.endsWith('COMPLETE')) return 'ok'
  return 'info'
}

function typeLabel(type?: string): string {
  const code = (type || '').toUpperCase()
  if (code === 'ACTION_REQUIRED') return t('redwood.announcements.typeActionRequired')
  if (code === 'ACTION_RECOMMENDED') return t('redwood.announcements.typeActionRecommended')
  if (code.startsWith('EMERGENCY')) return t('redwood.announcements.typeEmergency')
  if (code === 'PRODUCTION_EVENT_NOTIFICATION') return t('redwood.announcements.typeIncident')
  if (code.startsWith('PLANNED')) return t('redwood.announcements.typePlanned')
  if (code === 'SCHEDULED_MAINTENANCE') return t('redwood.announcements.typeMaintenance')
  if (code === 'INFORMATION') return t('redwood.announcements.typeInfo')
  return type || '—'
}

function stateTone(state?: string): 'ok' | 'neutral' {
  return (state || '').toUpperCase() === 'ACTIVE' ? 'ok' : 'neutral'
}

function stateLabel(state?: string): string {
  const code = (state || '').toUpperCase()
  if (code === 'ACTIVE') return t('redwood.announcements.stateActive')
  if (code === 'INACTIVE') return t('redwood.announcements.stateInactive')
  return state || '—'
}

async function loadData() {
  const id = tenantId.value
  if (!id) {
    data.value = null
    error.value = ''
    return
  }
  mainController?.abort()
  const active = new AbortController()
  mainController = active
  loading.value = true
  error.value = ''
  try {
    const res = await listOciAnnouncements(
      id,
      {
        lifecycleState: activeOnly.value ? 'ACTIVE' : 'ALL',
      },
      active.signal,
    )
    if (disposed || active.signal.aborted) return
    data.value = res
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    error.value = tenantError(cause) || t('redwood.announcements.loadFailed')
  } finally {
    if (!disposed && !active.signal.aborted) loading.value = false
  }
}

function selectType(next: string) {
  typeFilter.value = next
}

function toggleActiveOnly() {
  activeOnly.value = !activeOnly.value
  void loadData()
}

function toggleUnreadOnly() {
  unreadOnly.value = !unreadOnly.value
}

function submitSearch() {
  appliedSearch.value = searchInput.value.trim()
}

function clearSearch() {
  searchInput.value = ''
  appliedSearch.value = ''
}

function switchSection(section: 'announcements' | 'subscriptions') {
  activeSection.value = section
}

async function openDetail(item: OciAnnouncementSummary) {
  if (!tenantId.value || !item.id) return
  detailOpen.value = true
  detailError.value = ''
  detailData.value = {
    ...item,
    description: '',
    additionalInformation: '',
    affectedResources: [],
  }
  detailController?.abort()
  const active = new AbortController()
  detailController = active
  detailLoading.value = true
  try {
    const full = await getOciAnnouncementDetail(tenantId.value, item.id, active.signal)
    if (disposed || active.signal.aborted) return
    detailData.value = full
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    detailError.value = tenantError(cause) || t('redwood.announcements.detailFailed')
  } finally {
    if (!disposed && !active.signal.aborted) detailLoading.value = false
  }
}

async function markAcknowledged(item: Pick<OciAnnouncementSummary, 'id' | 'acknowledged'>) {
  if (!tenantId.value || !item.id || item.acknowledged || ackingId.value) return
  ackingId.value = item.id
  try {
    const res = await acknowledgeOciAnnouncement(tenantId.value, item.id)
    if (disposed) return
    if (data.value?.announcements) {
      const hit = data.value.announcements.find(a => a.id === item.id)
      if (hit && !hit.acknowledged) {
        hit.acknowledged = true
        hit.timeAcknowledged = res.timeAcknowledged
        if (data.value.summary && data.value.summary.unreadCount > 0) {
          data.value.summary.unreadCount -= 1
        }
      }
    }
    if (detailData.value && detailData.value.id === item.id) {
      detailData.value.acknowledged = true
      detailData.value.timeAcknowledged = res.timeAcknowledged
    }
    ElMessage.success(t('redwood.announcements.ackSuccess'))
  } catch (cause) {
    ElMessage.error(tenantError(cause) || t('redwood.announcements.ackFailed'))
  } finally {
    ackingId.value = ''
  }
}

watch(tenantId, () => {
  typeFilter.value = 'ALL'
  activeOnly.value = true
  unreadOnly.value = false
  searchInput.value = ''
  appliedSearch.value = ''
  activeSection.value = 'announcements'
  void loadData()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  mainController?.abort()
  detailController?.abort()
})
</script>

<template>
  <div class="rw-ann-wrap">
    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-bullhorn-outline rw-empty-ic" aria-hidden="true" />
      <p>{{ t('redwood.announcements.needTenant') }}</p>
    </div>

    <template v-else>
      <header class="rw-ann-banner">
        <div class="rw-ann-title-group">
          <div class="rw-res-tile" aria-hidden="true">
            <i class="i-mdi-bullhorn-outline" />
          </div>
          <div>
            <h1>{{ t('redwood.announcements.title') }}</h1>
            <p class="rw-ann-sub">
              <span>{{ t('redwood.announcements.subtitle') }}</span>
              <span v-if="data?.tenancyName" class="rw-mono rw-meta-chip">
                {{ data.tenancyName }} · {{ data.region || '—' }}
              </span>
            </p>
          </div>
        </div>
        <div class="rw-ann-actions">
          <a
            :href="consoleUrl"
            target="_blank"
            rel="noopener noreferrer"
            class="rw-btn rw-btn-sm rw-btn-pine-outline"
          >
            <i class="i-mdi-open-in-new" aria-hidden="true" />
            <span>{{ t('redwood.announcements.openConsole') }}</span>
          </a>
          <button
            type="button"
            class="rw-btn rw-btn-sm rw-btn-primary"
            :disabled="loading"
            @click="loadData"
          >
            <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
            <span>{{ t('redwood.announcements.refresh') }}</span>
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
          <strong>{{ t('redwood.announcements.warningPrefix') }}</strong>
          <span>{{ warnings.join(' · ') }}</span>
        </div>
      </div>

      <!-- KPI Metric Strip -->
      <section class="rw-kpi-grid" aria-label="Announcements summary">
        <article class="rw-kpi-card rw-kpi-pine">
          <div class="rw-kpi-label">{{ t('redwood.announcements.kpiActive') }}</div>
          <div class="rw-kpi-value rw-mono">{{ summary.activeCount }}</div>
          <div class="rw-kpi-sub">
            {{ t('redwood.announcements.kpiTotalHint', { total: summary.total, banner: summary.bannerCount }) }}
          </div>
        </article>

        <article class="rw-kpi-card" :class="urgentTotal > 0 ? 'rw-kpi-danger' : 'rw-kpi-ok'">
          <div class="rw-kpi-label">{{ t('redwood.announcements.kpiUrgent') }}</div>
          <div class="rw-kpi-value rw-mono" :class="{ 'is-danger': urgentTotal > 0 }">{{ urgentTotal }}</div>
          <div class="rw-kpi-sub">
            {{ t('redwood.announcements.kpiUrgentSub', { action: summary.actionRequiredCount, emergency: summary.emergencyCount }) }}
          </div>
        </article>

        <article class="rw-kpi-card" :class="summary.unreadCount > 0 ? 'rw-kpi-warn' : 'rw-kpi-ok'">
          <div class="rw-kpi-label">{{ t('redwood.announcements.kpiUnread') }}</div>
          <div class="rw-kpi-value rw-mono">{{ summary.unreadCount }}</div>
          <div class="rw-kpi-sub">
            {{ summary.unreadCount > 0 ? t('redwood.announcements.kpiUnreadHint') : t('redwood.announcements.kpiAllRead') }}
          </div>
        </article>

        <article class="rw-kpi-card rw-kpi-neutral">
          <div class="rw-kpi-label">{{ t('redwood.announcements.kpiSubscriptions') }}</div>
          <div class="rw-kpi-value rw-mono">{{ summary.subscriptionCount }}</div>
          <div class="rw-kpi-sub">{{ t('redwood.announcements.kpiSubscriptionsSub') }}</div>
        </article>
      </section>

      <!-- Main Section Card -->
      <section class="rw-card" v-loading="loading" :element-loading-text="t('pageLoading.loading')">
        <div class="rw-card-head rw-section-head">
          <div class="rw-subtab-bar" role="tablist">
            <button
              type="button"
              role="tab"
              class="rw-subtab"
              :aria-selected="activeSection === 'announcements'"
              @click="switchSection('announcements')"
            >
              <span>{{ t('redwood.announcements.tabAnnouncements') }}</span>
              <span class="rw-count-badge">{{ visibleAnnouncements.length }}</span>
            </button>
            <button
              type="button"
              role="tab"
              class="rw-subtab"
              :aria-selected="activeSection === 'subscriptions'"
              @click="switchSection('subscriptions')"
            >
              <span>{{ t('redwood.announcements.tabSubscriptions') }}</span>
              <span class="rw-count-badge">{{ data?.subscriptions?.length || 0 }}</span>
            </button>
          </div>

          <div v-if="activeSection === 'announcements'" class="rw-toolbar-right">
            <div class="rw-chip-group" role="group">
              <button
                v-for="chip in typeChips"
                :key="chip.key"
                type="button"
                class="rw-chip"
                :class="{ active: typeFilter === chip.key }"
                @click="selectType(chip.key)"
              >
                {{ chip.label }}
              </button>
            </div>

            <button
              type="button"
              class="rw-toggle-btn"
              :class="{ active: activeOnly }"
              @click="toggleActiveOnly"
            >
              {{ t('redwood.announcements.onlyActive') }}
            </button>

            <button
              type="button"
              class="rw-toggle-btn"
              :class="{ active: unreadOnly }"
              @click="toggleUnreadOnly"
            >
              {{ t('redwood.announcements.onlyUnread') }}
            </button>

            <form class="rw-search-box" @submit.prevent="submitSearch">
              <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
              <input
                v-model="searchInput"
                type="search"
                :placeholder="t('redwood.announcements.searchPlaceholder')"
              />
              <button v-if="searchInput" type="button" class="rw-search-clear" @click="clearSearch">
                <i class="i-mdi-close" aria-hidden="true" />
              </button>
            </form>
          </div>
        </div>

        <!-- TAB 1: Announcements Table -->
        <template v-if="activeSection === 'announcements'">
          <div v-if="loading && !data" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>

          <div v-else-if="visibleAnnouncements.length" class="rw-table-wrap">
            <table class="rw-data-table">
              <thead>
                <tr>
                  <th scope="col">{{ t('redwood.announcements.colSummary') }}</th>
                  <th scope="col">{{ t('redwood.announcements.colType') }}</th>
                  <th scope="col">{{ t('redwood.announcements.colScope') }}</th>
                  <th scope="col">{{ t('redwood.announcements.colTime') }}</th>
                  <th scope="col">{{ t('redwood.announcements.colStatus') }}</th>
                  <th scope="col" class="act">{{ t('redwood.announcements.colActions') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in visibleAnnouncements" :key="item.id">
                  <td class="rw-summary-col">
                    <div class="rw-summary-top">
                      <span v-if="!item.acknowledged" class="rw-unread-dot" :title="t('redwood.announcements.statusUnread')" />
                      <button type="button" class="rw-summary-link" @click="openDetail(item)">
                        {{ item.summary || item.id }}
                      </button>
                    </div>
                    <div class="rw-mini-sub rw-meta-row">
                      <span v-if="item.isBanner" class="rw-banner-tag">{{ t('redwood.announcements.bannerTag') }}</span>
                      <span v-if="item.referenceTicketNumber" class="rw-mono">
                        #{{ item.referenceTicketNumber }}
                      </span>
                      <span v-if="item.environmentName">{{ item.environmentName }}</span>
                    </div>
                  </td>
                  <td>
                    <span class="rw-type-pill" :class="typeTone(item.announcementType)">
                      {{ typeLabel(item.announcementType) }}
                    </span>
                  </td>
                  <td>
                    <div v-if="item.services && item.services.length" class="rw-tags-line">
                      <span v-for="svc in item.services.slice(0, 2)" :key="svc" class="rw-scope-tag">{{ svc }}</span>
                      <span v-if="item.services.length > 2" class="rw-mini-sub">+{{ item.services.length - 2 }}</span>
                    </div>
                    <div v-if="item.affectedRegions && item.affectedRegions.length" class="rw-mini-sub rw-mono">
                      {{ item.affectedRegions.slice(0, 3).join(', ') }}
                      <span v-if="item.affectedRegions.length > 3"> +{{ item.affectedRegions.length - 3 }}</span>
                    </div>
                    <span v-if="(!item.services || !item.services.length) && (!item.affectedRegions || !item.affectedRegions.length)" class="rw-muted">—</span>
                  </td>
                  <td>
                    <div class="rw-mono">{{ formatDateTime(item.timeOneValue || item.timeCreated) }}</div>
                    <div v-if="item.timeOneTitle" class="rw-mini-sub">{{ item.timeOneTitle }}</div>
                  </td>
                  <td>
                    <div class="rw-state-col">
                      <span class="rw-status rw-status-sm" :class="stateTone(item.lifecycleState)">
                        <span class="rw-dot" aria-hidden="true" />
                        <span>{{ stateLabel(item.lifecycleState) }}</span>
                      </span>
                      <span class="rw-mini-sub">
                        {{ item.acknowledged ? t('redwood.announcements.statusRead') : t('redwood.announcements.statusUnread') }}
                      </span>
                    </div>
                  </td>
                  <td class="act">
                    <div class="rw-row-acts">
                      <button type="button" class="rw-btn rw-btn-xs" @click="openDetail(item)">
                        <i class="i-mdi-text-box-outline" aria-hidden="true" />
                        <span>{{ t('redwood.announcements.btnDetail') }}</span>
                      </button>
                      <button
                        v-if="!item.acknowledged"
                        type="button"
                        class="rw-btn rw-btn-xs rw-btn-pine-outline"
                        :disabled="ackingId === item.id"
                        @click="markAcknowledged(item)"
                      >
                        <i class="i-mdi-check" aria-hidden="true" />
                        <span>{{ t('redwood.announcements.btnMarkRead') }}</span>
                      </button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div v-else class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-bullhorn-outline rw-empty-ic" aria-hidden="true" />
            <strong>{{ t('redwood.announcements.emptyAnnouncements') }}</strong>
            <span class="rw-empty-hint">{{ t('redwood.announcements.emptyAnnouncementsHint') }}</span>
          </div>
        </template>

        <!-- TAB 2: Announcement Subscriptions Table -->
        <template v-else>
          <div v-if="loading && !data" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>

          <div v-else-if="data?.subscriptions?.length" class="rw-table-wrap">
            <table class="rw-data-table">
              <thead>
                <tr>
                  <th scope="col">{{ t('redwood.announcements.subColName') }}</th>
                  <th scope="col">{{ t('redwood.announcements.subColState') }}</th>
                  <th scope="col">{{ t('redwood.announcements.subColTopic') }}</th>
                  <th scope="col">{{ t('redwood.announcements.subColLocale') }}</th>
                  <th scope="col" class="num">{{ t('redwood.announcements.subColFilters') }}</th>
                  <th scope="col">{{ t('redwood.announcements.subColCreated') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="sub in data.subscriptions" :key="sub.id">
                  <td>
                    <div class="rw-pool-name">{{ sub.displayName || '—' }}</div>
                    <div v-if="sub.description" class="rw-mini-sub">{{ sub.description }}</div>
                  </td>
                  <td>
                    <span class="rw-status rw-status-sm" :class="stateTone(sub.lifecycleState)">
                      <span class="rw-dot" aria-hidden="true" />
                      <span>{{ stateLabel(sub.lifecycleState) }}</span>
                    </span>
                  </td>
                  <td>
                    <RedwoodCopyValue v-if="sub.onsTopicId" :value="sub.onsTopicId" truncate hover-only />
                    <span v-else class="rw-muted">—</span>
                  </td>
                  <td class="rw-mono">
                    <div>{{ sub.preferredLanguage || '—' }}</div>
                    <div v-if="sub.preferredTimeZone" class="rw-mini-sub">{{ sub.preferredTimeZone }}</div>
                  </td>
                  <td class="rw-mono num">{{ sub.filterGroupsCount }}</td>
                  <td class="rw-mono">{{ formatDateTime(sub.timeCreated) }}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <div v-else class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-bell-off-outline rw-empty-ic" aria-hidden="true" />
            <strong>{{ t('redwood.announcements.emptySubscriptions') }}</strong>
            <span class="rw-empty-hint">{{ t('redwood.announcements.emptySubscriptionsHint') }}</span>
          </div>
        </template>
      </section>
    </template>

    <!-- Announcement Detail Slide-Out Drawer -->
    <el-drawer
      v-model="detailOpen"
      :title="detailData?.summary || t('redwood.announcements.detailTitle')"
      size="720px"
      destroy-on-close
    >
      <template v-if="detailData">
        <div class="rw-drawer-top">
          <div class="rw-drawer-badges">
            <span class="rw-type-pill" :class="typeTone(detailData.announcementType)">
              {{ typeLabel(detailData.announcementType) }}
            </span>
            <span class="rw-status rw-status-sm" :class="stateTone(detailData.lifecycleState)">
              <span class="rw-dot" aria-hidden="true" />
              <span>{{ stateLabel(detailData.lifecycleState) }}</span>
            </span>
            <span v-if="detailData.referenceTicketNumber" class="rw-scope-tag rw-mono">
              #{{ detailData.referenceTicketNumber }}
            </span>
          </div>

          <button
            v-if="!detailData.acknowledged"
            type="button"
            class="rw-btn rw-btn-xs rw-btn-primary"
            :disabled="ackingId === detailData.id"
            @click="markAcknowledged(detailData)"
          >
            <i class="i-mdi-check" aria-hidden="true" />
            <span>{{ t('redwood.announcements.btnMarkRead') }}</span>
          </button>
          <span v-else class="rw-status rw-status-sm ok">
            <i class="i-mdi-check-circle-outline" aria-hidden="true" />
            <span>{{ t('redwood.announcements.statusRead') }}</span>
          </span>
        </div>

        <dl class="rw-detail-kv">
          <div v-if="detailData.timeOneValue">
            <dt>{{ detailData.timeOneTitle || t('redwood.announcements.timeOne') }}</dt>
            <dd class="rw-mono">{{ formatDateTime(detailData.timeOneValue) }}</dd>
          </div>
          <div v-if="detailData.timeTwoValue">
            <dt>{{ detailData.timeTwoTitle || t('redwood.announcements.timeTwo') }}</dt>
            <dd class="rw-mono">{{ formatDateTime(detailData.timeTwoValue) }}</dd>
          </div>
          <div v-if="detailData.services && detailData.services.length">
            <dt>{{ t('redwood.announcements.affectedServices') }}</dt>
            <dd>{{ detailData.services.join(', ') }}</dd>
          </div>
          <div v-if="detailData.affectedRegions && detailData.affectedRegions.length">
            <dt>{{ t('redwood.announcements.affectedRegions') }}</dt>
            <dd class="rw-mono">{{ detailData.affectedRegions.join(', ') }}</dd>
          </div>
        </dl>

        <div v-if="detailLoading" class="rw-sub-empty">{{ t('pageLoading.loading') }}</div>
        <PageErrorNotice v-else-if="detailError">
          <p>{{ detailError }}</p>
        </PageErrorNotice>
        <template v-else>
          <section v-if="sanitizedDescription" class="rw-detail-section">
            <h4>{{ t('redwood.announcements.detailBody') }}</h4>
            <div class="rw-rich-body" v-html="sanitizedDescription" />
          </section>

          <section v-if="sanitizedAdditionalInfo" class="rw-detail-section">
            <h4>{{ t('redwood.announcements.detailAdditional') }}</h4>
            <div class="rw-rich-body" v-html="sanitizedAdditionalInfo" />
          </section>

          <section v-if="detailData.affectedResources && detailData.affectedResources.length" class="rw-detail-section">
            <h4>{{ t('redwood.announcements.affectedResources') }} ({{ detailData.affectedResources.length }})</h4>
            <div class="rw-table-wrap rw-drawer-table">
              <table class="rw-data-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('redwood.announcements.resName') }}</th>
                    <th scope="col">{{ t('redwood.announcements.resRegion') }}</th>
                    <th scope="col">{{ t('redwood.announcements.resOcid') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="(res, idx) in detailData.affectedResources" :key="res.resourceId || idx">
                    <td>{{ res.resourceName || '—' }}</td>
                    <td class="rw-mono">{{ res.region || '—' }}</td>
                    <td>
                      <RedwoodCopyValue v-if="res.resourceId" :value="res.resourceId" truncate hover-only />
                      <span v-else class="rw-muted">—</span>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
        </template>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-ann-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.rw-ann-banner {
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
.rw-ann-title-group {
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
.rw-ann-title-group h1 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.25;
}
.rw-ann-sub {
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
.rw-ann-actions {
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
.rw-kpi-value.is-danger {
  color: var(--rw-danger);
}
.rw-kpi-sub {
  font-size: 12px;
  color: var(--rw-text-muted);
}

.rw-card {
  display: flex;
  flex-direction: column;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-surface);
  overflow: hidden;
}
.rw-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 0 16px;
  min-height: 46px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-banner);
}
.rw-subtab-bar {
  display: flex;
  align-items: center;
  gap: 4px;
}
.rw-subtab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 46px;
  padding: 0 12px;
  border: 0;
  background: transparent;
  color: var(--rw-text-2);
  font-size: 13.5px;
  font-weight: 600;
  cursor: pointer;
}
.rw-subtab:hover {
  color: var(--rw-text);
}
.rw-subtab[aria-selected='true'] {
  color: var(--rw-pine);
}
.rw-subtab[aria-selected='true']::after {
  content: '';
  position: absolute;
  inset: auto 8px 0 8px;
  border-bottom: 3px solid var(--rw-pine);
}

.rw-count-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 20px;
  height: 19px;
  padding: 0 6px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11px;
  font-weight: 700;
}

.rw-toolbar-right {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  padding: 7px 0;
}
.rw-chip-group {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
}
.rw-chip {
  height: 25px;
  padding: 0 9px;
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
.rw-toggle-btn {
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.rw-toggle-btn.active {
  border-color: var(--rw-pine);
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}

.rw-search-box {
  position: relative;
  display: flex;
  align-items: center;
  width: 210px;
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

.rw-summary-col {
  min-width: 260px;
  max-width: 440px;
}
.rw-summary-top {
  display: flex;
  align-items: flex-start;
  gap: 7px;
}
.rw-unread-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--rw-pine);
  margin-top: 6px;
  flex-shrink: 0;
}
.rw-summary-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-size: 13px;
  font-weight: 600;
  text-align: left;
  line-height: 1.4;
  cursor: pointer;
}
.rw-summary-link:hover {
  text-decoration: underline;
}
.rw-meta-row {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-banner-tag {
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
  font-size: 10.5px;
  font-weight: 700;
}
.rw-tags-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 4px;
}
.rw-scope-tag {
  display: inline-flex;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 600;
}
.rw-type-pill {
  display: inline-flex;
  padding: 2px 8px;
  border-radius: 4px;
  font-size: 11.5px;
  font-weight: 600;
  white-space: nowrap;
}
.rw-type-pill.danger { background: var(--rw-danger-bg); color: var(--rw-danger); }
.rw-type-pill.warn { background: var(--rw-warn-bg); color: var(--rw-warn); }
.rw-type-pill.info { background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-type-pill.ok { background: var(--rw-ok-bg); color: var(--rw-ok); }

.rw-state-col {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 2px;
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

.rw-pool-name {
  font-weight: 600;
  color: var(--rw-text);
}
.rw-mini-sub {
  font-size: 11.5px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.rw-row-acts {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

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
.rw-btn-sm { height: 30px; padding: 0 11px; }
.rw-btn-xs { height: 26px; padding: 0 8px; font-size: 12px; }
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
}

.rw-drawer-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding-bottom: 12px;
  margin-bottom: 14px;
  border-bottom: 1px solid var(--rw-divider);
}
.rw-drawer-badges {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-detail-kv {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
  padding: 12px 14px;
  margin: 0 0 16px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-banner);
}
.rw-detail-kv dt {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--rw-text-muted);
  margin-bottom: 2px;
}
.rw-detail-kv dd {
  margin: 0;
  font-size: 12.5px;
  color: var(--rw-text);
  word-break: break-word;
}
.rw-detail-section {
  margin-bottom: 18px;
}
.rw-detail-section h4 {
  margin: 0 0 8px;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-rich-body {
  padding: 12px 14px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  font-size: 13px;
  line-height: 1.65;
  color: var(--rw-text);
  word-break: break-word;
}
.rw-rich-body :deep(a) {
  color: var(--rw-pine);
}
.rw-rich-body :deep(p:first-child) {
  margin-top: 0;
}
.rw-rich-body :deep(p:last-child) {
  margin-bottom: 0;
}
.rw-drawer-table {
  border: 1px solid var(--rw-border);
  border-radius: 4px;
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
.rw-empty-lg { padding: 40px 18px; }
.rw-empty-ic { font-size: 28px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-empty-hint { font-size: 12px; color: var(--rw-text-muted); }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

@media (max-width: 1120px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
  .rw-search-box { width: 100%; }
  .rw-detail-kv { grid-template-columns: 1fr; }
}
</style>
