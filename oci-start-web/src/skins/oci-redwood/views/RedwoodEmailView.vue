<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import EmailComposeDialog from '@/views/email/components/EmailComposeDialog.vue'
import EmailRecordDetailDialog from '@/views/email/components/EmailRecordDetailDialog.vue'
import { useEmailPage } from '@/views/email/useEmailPage'
import { formatEmailCount, formatEmailTime } from '@/views/email/presentation'
import {
  addEmailContact,
  deleteAllEmailBodies,
  deleteEmailBody,
  deleteEmailContact,
  disableTenantEmail,
  emailError,
  enableTenantEmail,
  getEmailTenantConfigs,
  isEmailWriteUncertain,
  listEmailAvailableTenants,
  listEmailBodies,
  listEmailContacts,
  listEmailTenants,
  type EmailAvailableTenant,
  type EmailBody,
  type EmailContact,
  type EmailTenantConfig,
} from '@/api/email'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type Section = 'records' | 'services' | 'contacts'
type Action =
  | { kind: 'addContact' }
  | { kind: 'enable'; tenant: { id: string; label: string } }
  | { kind: 'disable'; config: EmailTenantConfig }
  | { kind: 'deleteContact'; contact: EmailContact }
  | { kind: 'deleteBody'; body: EmailBody }
  | { kind: 'deleteAll' }

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const section = ref<Section>('records')
const serviceTab = ref<'enabled' | 'available'>('enabled')
const keyword = ref('')
const committedKeyword = ref('')
const scopeToTopbarTenant = ref(true)

const records = useEmailPage(10, (pageNum, pageSize, signal) =>
  listEmailBodies({ pageNum, pageSize, sort: 'createTime', order: 'desc' }, signal),
)
const contacts = useEmailPage(10, (pageNum, pageSize, signal) =>
  listEmailContacts({ pageNum, pageSize, sort: 'createTime', order: 'desc' }, signal),
)
const enabled = useEmailPage(10, (pageNum, pageSize, signal) =>
  listEmailTenants({ pageNum, pageSize, sort: 'createdTime', order: 'desc' }, signal),
)
const available = useEmailPage(10, (pageNum, pageSize, signal) =>
  listEmailAvailableTenants({ pageNum, pageSize, keyword: committedKeyword.value }, signal),
)

// Dedicated live status for the topbar-selected tenant
const activeTenantConfigs = ref<EmailTenantConfig[]>([])
const activeTenantLoading = ref(false)
let activeTenantCtrl: AbortController | undefined

const selectedBody = ref<EmailBody | null>(null)
const composeOpen = ref(false)
const composeBusy = ref(false)
const composer = ref<InstanceType<typeof EmailComposeDialog>>()
const action = ref<Action | null>(null)
const mutationState = ref<'idle' | 'pending' | 'uncertain'>('idle')
const mutationError = ref<ReturnType<typeof emailError> | null>(null)
const mutationNote = ref('')
const validationKey = ref('')
const contactName = ref('')
const contactAddress = ref('')
const domain = ref('')

let disposed = false
let mutationSequence = 0
let searchTimer: ReturnType<typeof setTimeout> | undefined
let verification: AbortController | undefined

const topbarTenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const topbarTenantIds = computed(() => {
  const ids = new Set<string>()
  if (topbarTenantId.value) ids.add(topbarTenantId.value)
  if (scope.activeAccountId) ids.add(scope.activeAccountId)
  return ids
})

const hasTopbarScope = computed(() => topbarTenantIds.value.size > 0)
const effectiveScoped = computed(() => hasTopbarScope.value && scopeToTopbarTenant.value)

const topbarTenantTitle = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return topbarTenantId.value ? `#${topbarTenantId.value}` : ''
})

const topbarTenantRegion = computed(() => scope.activeRegion?.region || scope.activeAccount?.region || '')

const primaryActiveConfig = computed(() => activeTenantConfigs.value[0] || null)

const activePager = computed(() =>
  section.value === 'records'
    ? records
    : section.value === 'contacts'
      ? contacts
      : serviceTab.value === 'enabled'
        ? enabled
        : available,
)

const filteredRecords = computed(() => {
  const list = records.rows
  if (!effectiveScoped.value) return list
  return list.filter(row => row.tenantId && topbarTenantIds.value.has(row.tenantId))
})

const filteredEnabled = computed(() => {
  let list = enabled.rows
  if (effectiveScoped.value) {
    list = list.filter(row => row.tenantId && topbarTenantIds.value.has(row.tenantId))
  }
  const q = keyword.value.trim().toLowerCase()
  if (!q) return list
  return list.filter(row =>
    `${row.tenantName} ${row.senderEmail} ${row.domainName} ${row.tenantId}`.toLowerCase().includes(q),
  )
})

const filteredAvailable = computed(() => {
  const list = available.rows
  if (!effectiveScoped.value) return list
  return list.filter(row => topbarTenantIds.value.has(row.id))
})

const busy = computed(() => mutationState.value === 'pending' || composeBusy.value)
const pageError = computed(() => (activePager.value.problem ? errorText(activePager.value.problem) : ''))
const actionTitle = computed(() => (action.value ? t(`emailManagement.${action.value.kind}Title`) : ''))
const actionDescription = computed(() => {
  const target = action.value
  if (!target) return ''
  if (target.kind === 'enable') return t('emailManagement.enableHint')
  if (target.kind === 'disable') return t('emailManagement.disableHint')
  if (target.kind === 'deleteContact') return t('emailManagement.deleteContactHint', { name: target.contact.name, email: target.contact.email })
  if (target.kind === 'deleteBody') return t('emailManagement.deleteBodyHint', { title: target.body.title || t('emailManagement.unnamed') })
  return target.kind === 'deleteAll' ? t('emailManagement.deleteAllHint') : ''
})
const actionProblem = computed(() =>
  validationKey.value ? t(`emailManagement.${validationKey.value}`) : mutationError.value ? errorText(mutationError.value) : '',
)

function errorText(problem: ReturnType<typeof emailError>) {
  return problem.detail || t(`emailManagement.errors.${problem.key}`)
}
function count(value: number | null) {
  return formatEmailCount(value, locale.value)
}
function timestamp(value: string) {
  return formatEmailTime(value, locale.value)
}
function tenantName(row: EmailAvailableTenant) {
  return row.tenancyName || row.defName || row.userName || t('emailManagement.tenantId', { id: row.id })
}
function quotaRatio(row: EmailTenantConfig | null): number | null {
  if (!row || row.dailyEmailLimit == null || row.dailyEmailLimit <= 0 || row.todaySentCount == null) return null
  return Math.min(100, Math.max(0, (row.todaySentCount / row.dailyEmailLimit) * 100))
}

async function loadActiveTenantConfigs() {
  activeTenantCtrl?.abort()
  const primaryId = topbarTenantId.value || scope.activeAccountId || ''
  if (!primaryId) {
    activeTenantConfigs.value = []
    return
  }
  const ctrl = new AbortController()
  activeTenantCtrl = ctrl
  activeTenantLoading.value = true
  try {
    let rows = await getEmailTenantConfigs(primaryId, ctrl.signal)
    if (!rows.length && scope.activeAccountId && scope.activeAccountId !== primaryId) {
      rows = await getEmailTenantConfigs(scope.activeAccountId, ctrl.signal)
    }
    if (!disposed && !ctrl.signal.aborted) activeTenantConfigs.value = rows
  } catch {
    if (!disposed && !ctrl.signal.aborted) activeTenantConfigs.value = []
  } finally {
    if (!disposed && !ctrl.signal.aborted) activeTenantLoading.value = false
  }
}

function setSection(next: Section) {
  if (busy.value) return
  section.value = next
  if (!activePager.value.loaded && !activePager.value.loading) void activePager.value.load(1)
}

function setServiceTab(next: 'enabled' | 'available') {
  if (busy.value || serviceTab.value === next) return
  serviceTab.value = next
  keyword.value = ''
  committedKeyword.value = ''
  if (next === 'available') {
    available.reset()
    void available.load(1)
  } else {
    enabled.reset()
    void enabled.load(1)
  }
}

function refreshAll() {
  void activePager.value.load()
  void loadActiveTenantConfigs()
}

function openAction(value: Action) {
  if (busy.value) return
  mutationSequence++
  action.value = value
  mutationState.value = 'idle'
  mutationError.value = null
  mutationNote.value = ''
  validationKey.value = ''
  contactName.value = ''
  contactAddress.value = ''
  domain.value = ''
}

function openEnableActiveTenant() {
  const id = topbarTenantId.value || scope.activeAccountId
  if (!id) return
  openAction({ kind: 'enable', tenant: { id, label: topbarTenantTitle.value || `#${id}` } })
}

function closeAction() {
  if (mutationState.value === 'pending') return
  action.value = null
  verification?.abort()
}

async function refreshRelated(target: Action) {
  if (disposed) return
  if (target.kind === 'addContact' || target.kind === 'deleteContact') {
    await contacts.load(target.kind === 'addContact' ? 1 : contacts.page)
  } else if (target.kind === 'enable' || target.kind === 'disable') {
    await Promise.allSettled([
      enabled.load(),
      available.loaded ? available.load() : Promise.resolve(),
      records.load(),
      loadActiveTenantConfigs(),
    ])
  } else {
    await records.load(target.kind === 'deleteAll' ? 1 : records.page)
  }
}

function inspectLatest() {
  const target = action.value
  closeAction()
  if (target) void refreshRelated(target)
}

async function submitAction() {
  const target = action.value
  if (!target || busy.value || mutationState.value === 'uncertain') return
  validationKey.value = ''
  if (target.kind === 'addContact') {
    if (!contactName.value.trim() || !contactAddress.value.trim()) {
      validationKey.value = 'required'
      return
    }
    if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(contactAddress.value.trim())) {
      validationKey.value = 'invalidEmail'
      return
    }
  }
  if (
    target.kind === 'enable' &&
    !/^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*(\.[a-zA-Z]{2,})$/.test(
      domain.value.trim(),
    )
  ) {
    validationKey.value = 'invalidDomain'
    return
  }
  const currentMutation = ++mutationSequence
  mutationState.value = 'pending'
  mutationError.value = null
  mutationNote.value = ''
  try {
    let message = ''
    if (target.kind === 'addContact') {
      await addEmailContact({ name: contactName.value, email: contactAddress.value })
      message = 'saved'
    } else if (target.kind === 'deleteContact') {
      await deleteEmailContact(target.contact.id)
      composer.value?.removeContact(target.contact.id)
      message = 'contactDeleted'
    } else if (target.kind === 'deleteBody') {
      await deleteEmailBody(target.body.id)
      if (selectedBody.value?.id === target.body.id) selectedBody.value = null
      message = 'bodyDeleted'
    } else if (target.kind === 'deleteAll') {
      await deleteAllEmailBodies()
      selectedBody.value = null
      message = 'allDeleted'
    } else if (target.kind === 'disable') {
      await disableTenantEmail(target.config.id)
      composer.value?.removeSender(target.config.id)
      selectedBody.value = null
      message = 'disableRecorded'
    } else {
      const requestedDomain = domain.value.trim()
      await enableTenantEmail({ tenantId: target.tenant.id, emailDomain: requestedDomain })
      verification = new AbortController()
      const configs = await getEmailTenantConfigs(target.tenant.id, verification.signal)
      if (disposed) return
      if (!configs.some(cfg => cfg.domainName.toLowerCase() === requestedDomain.toLowerCase() && cfg.active !== false)) {
        mutationState.value = 'uncertain'
        mutationNote.value = 'enableUnconfirmed'
        await refreshRelated(target)
        return
      }
      message = 'enableRecorded'
    }
    if (disposed) return
    mutationState.value = 'idle'
    closeAction()
    if (target.kind === 'disable' || target.kind === 'enable') ElMessage.info(t(`emailManagement.${message}`))
    else ElMessage.success(t(`emailManagement.${message}`))
    await refreshRelated(target)
  } catch (cause) {
    if (disposed) return
    mutationError.value = emailError(cause)
    const uncertain = isEmailWriteUncertain(cause) || target.kind === 'enable' || target.kind === 'disable'
    mutationState.value = uncertain ? 'uncertain' : 'idle'
    if (uncertain) mutationNote.value = 'uncertain'
    await refreshRelated(target)
  } finally {
    if (!disposed && currentMutation === mutationSequence && mutationState.value === 'pending') mutationState.value = 'idle'
  }
}

function afterSend() {
  section.value = 'records'
  void records.load(1)
  void enabled.load()
  void loadActiveTenantConfigs()
}

function guardLeaving() {
  if (!busy.value) return true
  ElMessage.warning(t('emailManagement.busyLeave'))
  return false
}

watch(keyword, () => {
  clearTimeout(searchTimer)
  if (serviceTab.value !== 'available') return
  available.stop()
  searchTimer = setTimeout(() => {
    committedKeyword.value = keyword.value.trim()
    available.reset()
    void available.load(1)
  }, 300)
})

watch([topbarTenantId, () => scope.activeAccountId], () => {
  void loadActiveTenantConfigs()
}, { immediate: true })

onBeforeRouteLeave(guardLeaving)
onBeforeRouteUpdate(guardLeaving)

onMounted(() => {
  void records.load(1)
  void enabled.load(1)
  void contacts.load(1)
})

onBeforeUnmount(() => {
  disposed = true
  clearTimeout(searchTimer)
  activeTenantCtrl?.abort()
  verification?.abort()
})
</script>

<template>
  <div class="rw-mail-wrap">
    <!-- Resource Banner -->
    <header class="rw-mail-banner">
      <div class="rw-mail-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-email-outline" />
        </div>
        <div>
          <h1>{{ t('redwood.nav.emailService') }}</h1>
          <p class="rw-mail-sub">
            <span>{{ isEn ? 'Cloud Email Delivery senders, SMTP daily quotas, delivery logs, and recipient directory.' : '管理云端发信域名、每日发送配额、历史投递记录与收件人通讯录。' }}</span>
            <span v-if="topbarTenantTitle" class="rw-meta-chip rw-mono">
              <i class="i-mdi-link-variant" aria-hidden="true" />
              {{ topbarTenantTitle }}<template v-if="topbarTenantRegion"> · {{ topbarTenantRegion }}</template>
            </span>
          </p>
        </div>
      </div>

      <div class="rw-mail-actions" data-page-error-anchor>
        <div v-if="hasTopbarScope" class="rw-scope-switch" role="group">
          <button type="button" :class="{ active: scopeToTopbarTenant }" @click="scopeToTopbarTenant = true">
            {{ isEn ? 'Current Tenant' : '仅看当前租户' }}
          </button>
          <button type="button" :class="{ active: !scopeToTopbarTenant }" @click="scopeToTopbarTenant = false">
            {{ isEn ? 'All Tenants' : '全部租户' }}
          </button>
        </div>
        <button type="button" class="rw-btn rw-btn-sm" :disabled="busy || activePager.loading" @click="refreshAll">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': activePager.loading || activeTenantLoading }" aria-hidden="true" />
          <span>{{ t('emailManagement.refresh') }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="busy" @click="composeOpen = true">
          <i class="i-mdi-email-edit-outline" aria-hidden="true" />
          <span>{{ t('emailManagement.compose') }}</span>
        </button>
      </div>
    </header>

    <!-- Linked Topbar Tenant Status Strip -->
    <section v-if="hasTopbarScope" class="rw-tenant-mail-strip">
      <div class="rw-tms-left">
        <span class="rw-tms-badge" :class="primaryActiveConfig ? 'ok' : 'neutral'">
          <span class="rw-dot" aria-hidden="true" />
          {{ activeTenantLoading ? t('emailManagement.loading') : primaryActiveConfig ? (isEn ? 'Email Active' : '当前租户已开通邮箱服务') : (isEn ? 'Not Enabled' : '当前租户尚未开通邮箱服务') }}
        </span>
        <template v-if="primaryActiveConfig">
          <span class="rw-tms-item">
            <span class="rw-muted">{{ t('emailManagement.sender') }}:</span>
            <RedwoodCopyValue :value="primaryActiveConfig.senderEmail || '—'" />
          </span>
          <span class="rw-tms-item rw-mono">
            <span class="rw-muted">{{ t('emailManagement.domain') }}:</span>
            <strong>{{ primaryActiveConfig.domainName || '—' }}</strong>
          </span>
          <span class="rw-tms-quota">
            <span class="rw-muted">{{ t('emailManagement.quota') }}:</span>
            <strong class="rw-mono">{{ count(primaryActiveConfig.todaySentCount) }} / {{ count(primaryActiveConfig.dailyEmailLimit) }}</strong>
            <span v-if="quotaRatio(primaryActiveConfig) !== null" class="rw-quota-bar">
              <span :style="{ width: `${quotaRatio(primaryActiveConfig)}%` }" />
            </span>
          </span>
        </template>
        <span v-else-if="!activeTenantLoading" class="rw-muted">
          {{ isEn ? 'Activate Email Delivery for this tenant by binding a verified sending domain.' : '绑定已验证发信域名即可为顶部选中的租户快速开通邮件发送能力。' }}
        </span>
      </div>
      <div class="rw-tms-right">
        <button
          v-if="!primaryActiveConfig && !activeTenantLoading"
          type="button"
          class="rw-btn rw-btn-xs rw-btn-pine-outline"
          :disabled="busy"
          @click="openEnableActiveTenant"
        >
          <i class="i-mdi-email-plus-outline" aria-hidden="true" />
          <span>{{ isEn ? 'Enable for This Tenant' : '为当前租户开通' }}</span>
        </button>
        <button
          v-else-if="primaryActiveConfig"
          type="button"
          class="rw-btn rw-btn-xs rw-btn-danger-outline"
          :disabled="busy"
          @click="openAction({ kind: 'disable', config: { ...primaryActiveConfig } })"
        >
          {{ t('emailManagement.disable') }}
        </button>
      </div>
    </section>

    <!-- KPI Strip -->
    <section class="rw-kpi-grid" aria-label="Email delivery summary">
      <article class="rw-kpi-card rw-kpi-pine">
        <div class="rw-kpi-label">{{ t('emailManagement.records') }}</div>
        <div class="rw-kpi-value rw-mono">{{ effectiveScoped ? filteredRecords.length : records.total }}</div>
        <div class="rw-kpi-sub">{{ effectiveScoped ? (isEn ? 'Current page matches for tenant' : '当前页匹配所选租户') : (isEn ? 'Total email deliveries' : '历史发送记录总计') }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-ok">
        <div class="rw-kpi-label">{{ t('emailManagement.enabled') }}</div>
        <div class="rw-kpi-value rw-mono">{{ effectiveScoped ? activeTenantConfigs.length : enabled.total }}</div>
        <div class="rw-kpi-sub">{{ isEn ? 'Active sending configurations' : '已配置发信域名的租户数' }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-neutral">
        <div class="rw-kpi-label">{{ t('emailManagement.contacts') }}</div>
        <div class="rw-kpi-value rw-mono">{{ contacts.total }}</div>
        <div class="rw-kpi-sub">{{ isEn ? 'Saved recipient addresses' : '全局共享收件人通讯录' }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-warn">
        <div class="rw-kpi-label">{{ t('emailManagement.quota') }}</div>
        <div class="rw-kpi-value rw-mono">
          {{ primaryActiveConfig ? `${count(primaryActiveConfig.todaySentCount)} / ${count(primaryActiveConfig.dailyEmailLimit)}` : '—' }}
        </div>
        <div class="rw-kpi-sub">{{ primaryActiveConfig ? t('emailManagement.counterDate', { date: primaryActiveConfig.lastResetDate || '—' }) : (isEn ? 'Select an enabled tenant' : '选中已开通租户查看配额') }}</div>
      </article>
    </section>

    <!-- Main Workspace Card -->
    <section class="rw-card" v-loading="activePager.loading" :element-loading-text="t('emailManagement.loading')">
      <div class="rw-card-head rw-tabs-head">
        <div class="rw-underline-tabs" role="tablist">
          <button type="button" role="tab" :class="{ active: section === 'records' }" :aria-selected="section === 'records'" @click="setSection('records')">
            <i class="i-mdi-email-fast-outline" aria-hidden="true" />
            <span>{{ t('emailManagement.records') }}</span>
            <span class="rw-tab-cnt rw-mono">{{ effectiveScoped ? filteredRecords.length : records.total }}</span>
          </button>
          <button type="button" role="tab" :class="{ active: section === 'services' }" :aria-selected="section === 'services'" @click="setSection('services')">
            <i class="i-mdi-cog-outline" aria-hidden="true" />
            <span>{{ t('emailManagement.services') }}</span>
            <span class="rw-tab-cnt rw-mono">{{ effectiveScoped ? filteredEnabled.length : enabled.total }}</span>
          </button>
          <button type="button" role="tab" :class="{ active: section === 'contacts' }" :aria-selected="section === 'contacts'" @click="setSection('contacts')">
            <i class="i-mdi-account-multiple-outline" aria-hidden="true" />
            <span>{{ t('emailManagement.contacts') }}</span>
            <span class="rw-tab-cnt rw-mono">{{ contacts.total }}</span>
          </button>
        </div>

        <div class="rw-tab-tools">
          <template v-if="section === 'services'">
            <div class="rw-chip-group">
              <button type="button" class="rw-chip" :class="{ active: serviceTab === 'enabled' }" @click="setServiceTab('enabled')">
                {{ t('emailManagement.enabled') }}
              </button>
              <button type="button" class="rw-chip" :class="{ active: serviceTab === 'available' }" @click="setServiceTab('available')">
                {{ t('emailManagement.available') }}
              </button>
            </div>
            <div class="rw-search-box">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input v-model="keyword" type="search" :placeholder="t(serviceTab === 'enabled' ? 'emailManagement.enabledSearch' : 'emailManagement.availableSearch')" />
            </div>
          </template>
          <button
            v-if="section === 'contacts'"
            type="button"
            class="rw-btn rw-btn-xs rw-btn-pine-outline"
            :disabled="busy"
            @click="openAction({ kind: 'addContact' })"
          >
            <i class="i-mdi-plus" aria-hidden="true" />
            <span>{{ t('emailManagement.addContact') }}</span>
          </button>
          <button
            v-if="section === 'records'"
            type="button"
            class="rw-btn rw-btn-xs rw-btn-danger-outline"
            :disabled="busy || !records.loaded || records.total === 0"
            @click="openAction({ kind: 'deleteAll' })"
          >
            {{ t('emailManagement.deleteAll') }}
          </button>
        </div>
      </div>

      <PageErrorNotice v-if="pageError" class="rw-pane-err">
        <span>{{ pageError }}</span>
        <GhostBtn :loading="activePager.loading" @click="activePager.retry()">{{ t('emailManagement.retry') }}</GhostBtn>
      </PageErrorNotice>

      <!-- Tab 1: Delivery Records -->
      <template v-if="section === 'records'">
        <div v-if="records.loading && !records.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('emailManagement.loading') }}</div>
        <div v-else-if="!filteredRecords.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-email-off-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('emailManagement.recordsEmpty') }}</span>
          <button v-if="effectiveScoped && records.rows.length" type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="scopeToTopbarTenant = false">
            {{ isEn ? 'Show all tenants' : '查看全部租户记录' }}
          </button>
        </div>
        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('emailManagement.subject') }}</th>
                <th scope="col">{{ t('emailManagement.tenant') }}</th>
                <th scope="col">{{ t('emailManagement.sendTime') }}</th>
                <th scope="col" class="num">{{ t('emailManagement.recipients') }}</th>
                <th scope="col" class="num">{{ t('emailManagement.success') }}</th>
                <th scope="col" class="num">{{ t('emailManagement.failed') }}</th>
                <th scope="col" class="act">{{ t('emailManagement.actions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in filteredRecords" :key="row.id">
                <td>
                  <button type="button" class="rw-link-btn" @click="selectedBody = row">
                    {{ row.title || t('emailManagement.unnamed') }}
                  </button>
                </td>
                <td>
                  <div>{{ row.tenantName || '—' }}</div>
                  <div class="rw-mini-sub rw-mono">{{ row.senderEmail || '—' }}</div>
                </td>
                <td class="rw-mono">{{ timestamp(row.createTime) }}</td>
                <td class="rw-mono num">{{ count(row.receiveTotal) }}</td>
                <td class="rw-mono num rw-ok-text">{{ count(row.receiveSuccessTotal) }}</td>
                <td class="rw-mono num" :class="{ 'rw-danger-text': (row.receiveFailTotal || 0) > 0 }">{{ count(row.receiveFailTotal) }}</td>
                <td class="act">
                  <div class="rw-row-acts">
                    <button type="button" class="rw-btn rw-btn-xs" @click="selectedBody = row">{{ t('emailManagement.details') }}</button>
                    <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="busy" @click="openAction({ kind: 'deleteBody', body: { ...row } })">
                      <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Tab 2: Services (Enabled / Available) -->
      <template v-else-if="section === 'services' && serviceTab === 'enabled'">
        <div v-if="enabled.loading && !enabled.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('emailManagement.loading') }}</div>
        <div v-else-if="!filteredEnabled.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-email-alert-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('emailManagement.servicesEmpty') }}</span>
          <button v-if="effectiveScoped && !primaryActiveConfig" type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="openEnableActiveTenant">
            {{ isEn ? 'Enable for Current Tenant' : '为当前租户开通邮箱服务' }}
          </button>
        </div>
        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('emailManagement.tenant') }}</th>
                <th scope="col">{{ t('emailManagement.sender') }}</th>
                <th scope="col">{{ t('emailManagement.domain') }}</th>
                <th scope="col">{{ t('emailManagement.quota') }}</th>
                <th scope="col" class="act">{{ t('emailManagement.actions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in filteredEnabled" :key="row.id">
                <td><strong>{{ row.tenantName || t('emailManagement.tenantId', { id: row.tenantId }) }}</strong></td>
                <td class="rw-mono">{{ row.senderEmail || t('emailManagement.missingSender') }}</td>
                <td class="rw-mono">{{ row.domainName || '—' }}</td>
                <td>
                  <div class="rw-quota-cell">
                    <span class="rw-mono">{{ count(row.todaySentCount) }} / {{ count(row.dailyEmailLimit) }}</span>
                    <div v-if="quotaRatio(row) !== null" class="rw-quota-bar">
                      <span :style="{ width: `${quotaRatio(row)}%` }" />
                    </div>
                  </div>
                </td>
                <td class="act">
                  <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="busy" @click="openAction({ kind: 'disable', config: { ...row } })">
                    {{ t('emailManagement.disable') }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <template v-else-if="section === 'services'">
        <div v-if="available.loading && !available.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('emailManagement.loading') }}</div>
        <div v-else-if="!filteredAvailable.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-domain-off rw-empty-ic" aria-hidden="true" />
          <span>{{ t('emailManagement.availableEmpty') }}</span>
          <button v-if="effectiveScoped && available.rows.length" type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="scopeToTopbarTenant = false">
            {{ isEn ? 'Show all available tenants' : '查看全部可开通租户' }}
          </button>
        </div>
        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('emailManagement.tenant') }}</th>
                <th scope="col">{{ t('emailManagement.region') }}</th>
                <th scope="col" class="act">{{ t('emailManagement.actions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in filteredAvailable" :key="row.id">
                <td><strong>{{ tenantName(row) }}</strong></td>
                <td class="rw-mono">{{ row.region || '—' }}</td>
                <td class="act">
                  <button
                    type="button"
                    class="rw-btn rw-btn-xs rw-btn-pine-outline"
                    :disabled="busy || row.cloudType !== 1 || row.emailEnable !== 0"
                    @click="openAction({ kind: 'enable', tenant: { id: row.id, label: tenantName(row) } })"
                  >
                    {{ t('emailManagement.enable') }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Tab 3: Contacts -->
      <template v-else>
        <div v-if="contacts.loading && !contacts.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('emailManagement.loading') }}</div>
        <div v-else-if="!contacts.rows.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-account-plus-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('emailManagement.contactsEmpty') }}</span>
        </div>
        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('emailManagement.name') }}</th>
                <th scope="col">{{ t('emailManagement.email') }}</th>
                <th scope="col">{{ t('emailManagement.createdAt') }}</th>
                <th scope="col" class="act">{{ t('emailManagement.actions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in contacts.rows" :key="row.id">
                <td><strong>{{ row.name || t('emailManagement.unnamed') }}</strong></td>
                <td class="rw-mono">{{ row.email }}</td>
                <td class="rw-mono">{{ timestamp(row.createTime) }}</td>
                <td class="act">
                  <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="busy" @click="openAction({ kind: 'deleteContact', contact: { ...row } })">
                    <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                    <span>{{ t('emailManagement.delete') }}</span>
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </template>

      <!-- Pagination Footer -->
      <div class="rw-pager-bar">
        <span class="rw-muted rw-mono">
          {{ isEn ? `Page ${activePager.page} / ${Math.max(1, activePager.pages)} · Total ${activePager.total}` : `第 ${activePager.page} / ${Math.max(1, activePager.pages)} 页 · 共 ${activePager.total} 条` }}
        </span>
        <div class="rw-pager-nav">
          <button
            type="button"
            class="rw-pager-btn"
            :disabled="busy || activePager.loading || activePager.page <= 1"
            @click="activePager.load(activePager.page - 1)"
          >
            <i class="i-mdi-chevron-left" aria-hidden="true" />
            <span>{{ t('redwood.prevPage') }}</span>
          </button>
          <button
            type="button"
            class="rw-pager-btn"
            :disabled="busy || activePager.loading || activePager.page >= activePager.pages"
            @click="activePager.load(activePager.page + 1)"
          >
            <span>{{ t('redwood.nextPage') }}</span>
            <i class="i-mdi-chevron-right" aria-hidden="true" />
          </button>
        </div>
      </div>
    </section>

    <EmailComposeDialog ref="composer" v-model="composeOpen" @sent="afterSend" @busy="composeBusy = $event" />
    <EmailRecordDetailDialog :record="selectedBody" @close="selectedBody = null" />

    <el-dialog
      :model-value="!!action"
      :title="actionTitle"
      width="500px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="mutationState !== 'pending'"
      :show-close="mutationState !== 'pending'"
      @update:model-value="!$event && closeAction()"
    >
      <form v-if="action" id="rw-email-action-form" class="rw-dialog-form" @submit.prevent="submitAction">
        <p v-if="actionDescription" class="rw-dialog-hint">{{ actionDescription }}</p>
        <div v-if="action.kind === 'addContact'" class="rw-dialog-fields">
          <label for="rw-contact-name">{{ t('emailManagement.name') }}</label>
          <el-input id="rw-contact-name" v-model="contactName" :disabled="mutationState === 'pending'" autocomplete="off" />
          <label for="rw-contact-email">{{ t('emailManagement.email') }}</label>
          <el-input id="rw-contact-email" v-model="contactAddress" type="email" :disabled="mutationState === 'pending'" autocomplete="off" />
        </div>
        <div v-if="action.kind === 'enable'" class="rw-dialog-fields">
          <div class="rw-dialog-context rw-mono">{{ action.tenant.label }}</div>
          <label for="rw-email-domain">{{ t('emailManagement.domain') }}</label>
          <el-input id="rw-email-domain" v-model="domain" :disabled="mutationState === 'pending'" placeholder="mail.example.com" autocomplete="off" />
        </div>
        <p v-if="actionProblem" class="rw-dialog-err" role="alert">{{ actionProblem }}</p>
        <p v-if="mutationNote" class="rw-dialog-warn" role="status">{{ t(`emailManagement.${mutationNote}`) }}</p>
      </form>
      <template #footer>
        <GhostBtn :disabled="mutationState === 'pending'" @click="closeAction">
          {{ t(mutationState === 'uncertain' ? 'emailManagement.close' : 'emailManagement.cancel') }}
        </GhostBtn>
        <GhostBtn v-if="mutationState === 'uncertain'" @click="inspectLatest">{{ t('emailManagement.inspect') }}</GhostBtn>
        <PrimaryBtn v-else type="submit" form="rw-email-action-form" :loading="mutationState === 'pending'">
          {{ t('emailManagement.confirm') }}
        </PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.rw-mail-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-mail-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-mail-title-group { display: flex; align-items: center; gap: 14px; min-width: 0; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-mail-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-mail-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-meta-chip {
  display: inline-flex; align-items: center; gap: 4px; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-mail-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-scope-switch {
  display: inline-flex; padding: 2px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-banner);
}
.rw-scope-switch button {
  height: 26px; padding: 0 10px; border: 0; border-radius: 3px; background: transparent; color: var(--rw-text-2);
  font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-scope-switch button.active { background: var(--rw-surface); color: var(--rw-pine); box-shadow: 0 1px 2px rgba(0, 0, 0, 0.06); }

.rw-tenant-mail-strip {
  display: flex; align-items: center; justify-content: space-between; gap: 14px; flex-wrap: wrap;
  padding: 12px 18px; border: 1px solid var(--rw-border);
  border-radius: 4px; background: var(--rw-surface); font-size: 13px;
}
.rw-tms-left { display: flex; align-items: center; gap: 16px; flex-wrap: wrap; min-width: 0; }
.rw-tms-badge {
  display: inline-flex; align-items: center; gap: 6px; padding: 2px 9px; border-radius: 999px; font-size: 12px; font-weight: 600;
  border: 1px solid var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2);
}
.rw-tms-badge.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-dot { width: 7px; height: 7px; border-radius: 50%; background: currentColor; }
.rw-tms-item, .rw-tms-quota { display: inline-flex; align-items: center; gap: 6px; }
.rw-quota-bar {
  display: inline-block; width: 76px; height: 6px; border-radius: 999px; background: var(--rw-divider); overflow: hidden;
}
.rw-quota-bar > span { display: block; height: 100%; background: var(--rw-pine); }
.rw-quota-cell { display: inline-flex; align-items: center; gap: 8px; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card {
  padding: 14px 16px; border: 1px solid var(--rw-border);
  border-radius: 4px; background: var(--rw-surface); display: flex; flex-direction: column; gap: 6px;
}
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.rw-card { border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); overflow: hidden; }
.rw-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 0 18px; min-height: 46px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-underline-tabs { display: flex; align-items: stretch; gap: 4px; }
.rw-underline-tabs button {
  display: inline-flex; align-items: center; gap: 6px; padding: 12px 12px 10px; border: 0; border-bottom: 2px solid transparent;
  background: transparent; color: var(--rw-text-2); font: inherit; font-size: 13.5px; font-weight: 500; cursor: pointer;
}
.rw-underline-tabs button:hover { color: var(--rw-text); }
.rw-underline-tabs button.active { color: var(--rw-pine); border-bottom-color: var(--rw-pine); font-weight: 600; }
.rw-tab-cnt { padding: 0 6px; border-radius: 999px; background: var(--rw-surface); border: 1px solid var(--rw-border); font-size: 11px; }
.rw-tab-tools { display: flex; align-items: center; gap: 8px; padding: 8px 0; flex-wrap: wrap; }

.rw-chip-group { display: inline-flex; gap: 4px; }
.rw-chip {
  height: 26px; padding: 0 10px; border: 1px solid var(--rw-border); border-radius: 999px;
  background: var(--rw-surface); color: var(--rw-text-2); font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-chip.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-search-box {
  display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 170px; outline: none; }

.rw-pane-err { margin: 12px 18px; }
.rw-table-wrap { overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th {
  text-align: left; padding: 10px 16px; font-size: 12px; font-weight: 600; color: var(--rw-text-2);
  border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap;
}
.rw-data-table td { padding: 11px 16px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle; }
.rw-data-table tbody tr:hover { background: var(--rw-hover); }
.rw-data-table .num { text-align: right; white-space: nowrap; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-link-btn { border: 0; padding: 0; background: transparent; color: var(--rw-pine); font: inherit; font-weight: 600; cursor: pointer; text-align: left; }
.rw-link-btn:hover { text-decoration: underline; }
.rw-mini-sub { font-size: 11.5px; color: var(--rw-text-muted); margin-top: 2px; }
.rw-ok-text { color: #1a7f37; font-weight: 600; }
.rw-danger-text { color: #c43625; font-weight: 600; }
.rw-row-acts { display: inline-flex; align-items: center; gap: 6px; }

.rw-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text);
  font: inherit; font-weight: 600; cursor: pointer; white-space: nowrap;
}
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 32px; padding: 0 12px; font-size: 13px; }
.rw-btn-xs { height: 26px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }
.rw-btn-pine-outline { border-color: var(--rw-pine-border); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-btn-danger-outline { border-color: rgba(196, 54, 37, 0.35); color: #c43625; }
.rw-btn-danger-outline:hover:not(:disabled) { background: rgba(196, 54, 37, 0.08); border-color: #c43625; }

.rw-pager-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 10px 18px; border-top: 1px solid var(--rw-divider); font-size: 12.5px;
}
.rw-pager-nav { display: inline-flex; align-items: center; gap: 6px; }
.rw-pager-btn {
  display: inline-flex; align-items: center; gap: 3px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text); font-size: 12.5px; cursor: pointer;
}
.rw-pager-btn:hover:not(:disabled) { border-color: var(--rw-pine); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-pager-btn:disabled { opacity: 0.45; cursor: not-allowed; }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; }
.rw-sub-empty-col { flex-direction: column; gap: 8px; text-align: center; }
.rw-empty-lg { padding: 48px 18px; }
.rw-empty-ic { font-size: 30px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-dialog-form { display: flex; flex-direction: column; gap: 12px; }
.rw-dialog-context { padding: 9px 12px; border-radius: 4px; background: var(--rw-banner); border: 1px solid var(--rw-border); font-size: 13px; font-weight: 600; }
.rw-dialog-fields { display: flex; flex-direction: column; gap: 8px; }
.rw-dialog-fields label { font-size: 13px; font-weight: 600; color: var(--rw-text); }
.rw-dialog-hint { margin: 0; font-size: 13px; color: var(--rw-text-2); line-height: 1.6; }
.rw-dialog-warn { margin: 0; font-size: 12.5px; color: #b45309; }
.rw-dialog-err { margin: 0; font-size: 12.5px; color: #c43625; }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
