<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { isCancel } from 'axios'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { accountActiveDays, describeTenantAccount } from '@/utils/tenantAccount'
import { hasTenantPermission, isManagedTenant, loadTenantPermissionContext } from '@/utils/tenantPermissions'
import { tenantError, tenantGet, tenantPost, type TenantRow } from '@/api/tenant'
import { getInstanceRegions, getInstances, type InstanceRow, type InstanceTenant } from '@/api/instances'
import {
  CLOUD_SUPPORT_PORTAL_URL,
  buildCloudConsoleSignInUrl,
  resolveOciRegionCode,
  resolveTenantLoginEmail,
} from '@/utils/cloudConsoleLinks'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import RedwoodLimitsIncreaseDrawer from '../components/RedwoodLimitsIncreaseDrawer.vue'
import { REDWOOD_PAGE_SIZE, paginateFive, splitAccountRegions, useRedwoodScopeStore } from '../stores/useRedwoodScope'

const TenantIdentityDialogs = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantIdentityDialogs.vue'),
)
const TenantResourceDialogs = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantResourceDialogs.vue'),
)
const TenantOperationDialogs = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantOperationDialogs.vue'),
)
const TenantUpdateDialog = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantUpdateDialog.vue'),
)

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const numberFormat = computed(() => new Intl.NumberFormat(locale.value === 'en' ? 'en-US' : 'zh-CN'))
const tenantId = computed(() => String(route.params.id || route.query.tenantId || scope.activeAccountId || ''))
const activeTab = computed(() => (route.query.tab === 'manage' ? 'manage' : 'info'))

const tenant = ref<TenantRow | null>(null)
const loading = ref(false)
const error = ref('')

// Live overview data for Row 2 (Real backend APIs)
const previewInstances = ref<InstanceRow[]>([])
const previewInstancesTotal = ref(0)
const instancesLoading = ref(false)
const tenantRegions = ref<InstanceTenant[]>([])
const regionsLoading = ref(false)
const extraRegionsPage = ref(1)

// Dialog state
const action = ref('')
const editingValue = ref('')
const editError = ref('')
const saving = ref(false)
const deleteOpen = ref(false)
const deleting = ref(false)
const limitsIncreaseOpen = ref(false)
const limitsIncreaseInitialTab = ref<'create' | 'history'>('create')
const isEn = computed(() => locale.value === 'en')

function openLimitsIncrease(tab: 'create' | 'history' = 'create') {
  limitsIncreaseInitialTab.value = tab
  limitsIncreaseOpen.value = true
}

let controller: AbortController | undefined
let overviewController: AbortController | undefined
let disposed = false

const identityOpen = computed(() => ['email', 'social'].includes(action.value))
const resourceOpen = computed(() => ['detail', 'quota'].includes(action.value))
const operationOpen = computed(() => ['proxy', 'traffic', 'export'].includes(action.value))
const editOpen = computed(() => ['name', 'cost'].includes(action.value))

const isActive = computed(() => tenant.value ? tenant.value.active !== false && tenant.value.isActive !== false : true)
const managed = computed(() => isManagedTenant(tenant.value))
const apiMode = computed<'ordinary' | 'restricted' | 'unknown'>(() => {
  const mode = tenant.value?.permissionMode
  if (mode == null || mode === '') return 'ordinary'
  return mode === 'managed-v1' ? 'restricted' : 'unknown'
})
const canDowngrade = computed(() =>
  Boolean(tenant.value) && Number(tenant.value?.transferStatus || 0) !== 1 && apiMode.value === 'ordinary',
)
const accountTypeLabel = computed(() =>
  tenant.value ? describeTenantAccount(tenant.value, key => t(key)).label : '—',
)
const activeDaysLabel = computed(() => {
  const days = accountActiveDays(tenant.value?.activeDays)
  return days === null
    ? t('tenant.list.activeDaysUnknown')
    : t('tenant.list.activeDays', { days: numberFormat.value.format(days) }, days)
})
const proxyText = computed(() => {
  const row = tenant.value
  if (!row) return '—'
  if (row.proxyForce) return t('tenant.proxy.forced')
  if (row.proxyBound) return t('tenant.proxy.bound')
  return t('tenant.proxy.configure')
})
const tenancyOcid = computed(() => {
  const raw = String(tenant.value?.tenancy || tenant.value?.tenancyOcid || '')
  if (raw) return raw
  const fallback = String(tenant.value?.tenantId || '')
  return fallback.startsWith('ocid1.tenancy.') ? fallback : ''
})
const userOcid = computed(() => {
  const raw = String(tenant.value?.tenantId || tenant.value?.userId || '')
  if (!raw || raw === tenancyOcid.value) return ''
  return raw
})
const homeRegionCode = computed(() => resolveOciRegionCode(tenant.value))
const loginEmail = computed(() => resolveTenantLoginEmail(tenant.value))
const consoleLoginUrl = computed(() => buildCloudConsoleSignInUrl(tenant.value))

async function loadTenant() {
  const id = tenantId.value
  if (!id) return
  controller?.abort()
  const active = new AbortController()
  controller = active
  error.value = ''

  const cached = scope.tenantDetailCache[id]
  if (cached) {
    tenant.value = cached
  }
  loading.value = !cached
  try {
    const context = await loadTenantPermissionContext(id, active.signal)
    if (disposed || active.signal.aborted) return
    let merged: TenantRow = { ...(cached || {}), ...context, id: String(context.id || id) }
    tenant.value = merged
    scope.cacheTenantRow(merged)
    void scope.syncFromRouteTenantId(merged.id)

    // Hydrate registerDetail (emailAddress / activeDays / accountCost) when opened directly via URL refresh.
    if (!merged.registerDetail && merged.tenancyName) {
      try {
        const listRes = await tenantGet<{ content?: TenantRow[] }>(
          '/tenants/list/json',
          { cloudType: 1, page: 0, size: 10, keyword: merged.tenancyName },
          { signal: active.signal },
        )
        if (disposed || active.signal.aborted) return
        const hit = (listRes?.content || []).find(item => String(item.idStr || item.id) === id)
        if (hit) {
          merged = {
            ...merged,
            registerDetail: hit.registerDetail ?? merged.registerDetail,
            emailAddress: hit.emailAddress || merged.emailAddress,
            regionEn: hit.regionEn || merged.regionEn,
            activeDays: hit.activeDays ?? merged.activeDays,
            accountCost: hit.accountCost ?? merged.accountCost,
            accountTypeName: hit.accountTypeName || merged.accountTypeName,
          }
          tenant.value = merged
          scope.cacheTenantRow(merged)
        }
      } catch {
        // Non-blocking enrichment; primary tenancy details remain visible.
      }
    }
  } catch (cause) {
    if (disposed || isCancel(cause)) return
    if (!tenant.value) error.value = tenantError(cause) || t('redwood.tenantDetail.loadFailed')
  } finally {
    if (!disposed) loading.value = false
  }
}

function openAction(nextAction: string) {
  if (!tenant.value) return
  editingValue.value = String((nextAction === 'name' ? tenant.value.defName : tenant.value.accountCost) ?? '')
  editError.value = ''
  action.value = nextAction
}

function closeAction() {
  action.value = ''
}

function openPermissionWizard() {
  if (!tenant.value) return
  if (apiMode.value === 'restricted') {
    void router.push({ path: '/tenants/addSpeed', query: { cloudType: '1', managedTenantId: tenant.value.id } })
  } else {
    void router.push({ path: '/tenants/addSpeed', query: { cloudType: '1', downgradeTenantId: tenant.value.id } })
  }
}

async function saveInlineEdit() {
  if (!tenant.value || saving.value) return
  const kind = action.value
  const val = editingValue.value.trim()
  saving.value = true
  editError.value = ''
  try {
    await tenantPost(
      kind === 'name' ? '/tenants/updateCustomName' : '/tenants/updateAccountCost',
      {
        tenantId: tenant.value.id,
        ...(kind === 'name' ? { defName: val } : { accountCost: val }),
      },
    )
    if (disposed) return
    tenant.value = { ...tenant.value, [kind === 'name' ? 'defName' : 'accountCost']: val }
    scope.cacheTenantRow(tenant.value)
    closeAction()
    ElMessage.success(t('tenant.common.saved'))
  } catch (cause) {
    editError.value = tenantError(cause)
  } finally {
    saving.value = false
  }
}

async function confirmDeleteTenant() {
  if (!tenant.value || deleting.value) return
  deleting.value = true
  try {
    await tenantGet('/tenants/deleteApi', { tenantId: tenant.value.id })
    if (disposed) return
    ElMessage.success(t('tenant.delete.success'))
    deleteOpen.value = false
    scope.selectFleet()
    void scope.loadAccounts(true)
    void router.push('/tenants/list')
  } catch (cause) {
    ElMessage.error(tenantError(cause))
  } finally {
    deleting.value = false
  }
}

function canPermission(permission: Parameters<typeof hasTenantPermission>[1]): boolean {
  return hasTenantPermission(tenant.value, permission)
}

const splitRegions = computed(() => {
  const row = tenant.value
  const parent: InstanceTenant | null = row
    ? {
        id: row.id,
        tenantId: String(row.tenantId || ''),
        userName: String(row.defName || row.userName || ''),
        tenancyName: String(row.tenancyName || ''),
        region: String(row.region || ''),
      }
    : null
  return splitAccountRegions(parent, tenantRegions.value)
})

const pagedExtraRegions = computed(() =>
  paginateFive(splitRegions.value.extras, extraRegionsPage.value, REDWOOD_PAGE_SIZE),
)

const totalSubscribedCount = computed(() => {
  if (tenantRegions.value.length) return tenantRegions.value.length
  return splitRegions.value.home ? 1 : 0
})

async function loadOverviewData(id: string) {
  overviewController?.abort()
  const active = new AbortController()
  overviewController = active
  extraRegionsPage.value = 1

  instancesLoading.value = true
  regionsLoading.value = true

  const instPromise = getInstances(0, 5, id, active.signal)
    .then(res => {
      if (disposed || active.signal.aborted) return
      previewInstances.value = res.rows
      previewInstancesTotal.value = res.total
      for (const item of res.rows) scope.cacheInstanceRow(item)
    })
    .catch(() => {
      if (!disposed && !active.signal.aborted) {
        previewInstances.value = []
        previewInstancesTotal.value = 0
      }
    })
    .finally(() => {
      if (!disposed && !active.signal.aborted) instancesLoading.value = false
    })

  const regPromise = getInstanceRegions(scope.activeAccountId || id, active.signal)
    .then(list => {
      if (disposed || active.signal.aborted) return
      tenantRegions.value = list
    })
    .catch(() => {
      if (!disposed && !active.signal.aborted) tenantRegions.value = []
    })
    .finally(() => {
      if (!disposed && !active.signal.aborted) regionsLoading.value = false
    })

  await Promise.allSettled([instPromise, regPromise])
}

function instanceStateTone(state?: string): 'ok' | 'warn' | 'danger' | 'neutral' {
  const code = (state || '').toUpperCase()
  if (code === 'RUNNING') return 'ok'
  if (['PROVISIONING', 'STARTING', 'STOPPING'].includes(code)) return 'warn'
  if (['TERMINATED', 'TERMINATING'].includes(code)) return 'danger'
  return 'neutral'
}

function instanceStateLabel(state?: string): string {
  const code = (state || '').toUpperCase()
  return ['RUNNING', 'STOPPED', 'STARTING', 'STOPPING', 'TERMINATING', 'TERMINATED', 'PROVISIONING'].includes(code)
    ? t(`instances.states.${code}`)
    : state || t('instances.states.UNKNOWN')
}

function openManageTab() {
  if (!tenant.value) return
  void router.push({ path: `/redwood/tenant/${encodeURIComponent(tenant.value.id)}`, query: { tab: 'manage' } })
}

function openAllInstances() {
  if (!tenant.value) return
  void router.push({ path: '/oci/list', query: { tenantId: tenant.value.id, cloudType: '1' } })
}

function openLaunchBoot() {
  if (!tenant.value) return
  void router.push({ path: '/tenants/bootPage', query: { tenantId: tenant.value.id, cloudType: '1' } })
}

function openInstanceDetail(item: InstanceRow) {
  scope.cacheInstanceRow(item)
  void router.push({
    path: `/redwood/instance/${encodeURIComponent(item.id)}`,
    query: tenant.value ? { tenantId: tenant.value.id } : undefined,
  })
}

function openRegionSubscriptions() {
  if (!tenant.value) return
  void router.push({ path: '/tenants/regionSubList', query: { tenantId: tenant.value.id, cloudType: '1' } })
}

function openRegionInstances(regionItem: InstanceTenant) {
  if (!tenant.value) return
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, regionItem.id)
  } else {
    void scope.syncFromRouteTenantId(regionItem.id)
  }
  void router.push({ path: '/oci/list', query: { tenantId: regionItem.id, cloudType: '1' } })
}

function prevExtraRegionsPage() {
  if (extraRegionsPage.value > 1) extraRegionsPage.value -= 1
}

function nextExtraRegionsPage() {
  if (extraRegionsPage.value < pagedExtraRegions.value.totalPages) extraRegionsPage.value += 1
}

watch(tenantId, id => {
  void loadTenant()
  if (id) void loadOverviewData(id)
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  overviewController?.abort()
})
</script>

<template>
  <div class="rw-td-wrap">
    <PageErrorNotice v-if="error">
      <p>{{ error }}</p>
      <GhostBtn @click="loadTenant">{{ t('tenant.common.retry') }}</GhostBtn>
    </PageErrorNotice>

    <div v-else-if="loading && !tenant" v-loading="true" :element-loading-text="t('pageLoading.loading')" class="rw-card rw-loading-box" />

    <!-- TAB 1: Tenancy Information -->
    <template v-else-if="tenant && activeTab === 'info'">
      <header class="rw-tenancy-banner">
        <div class="rw-tenancy-title-group">
          <div class="rw-res-tile" :class="isActive ? 'ok' : 'danger'" aria-hidden="true">
            <i class="i-mdi-domain" />
          </div>
          <div class="rw-tenancy-titles">
            <div class="rw-tenancy-name-line">
              <h1>{{ tenant.defName || tenant.tenancyName || `#${tenant.id}` }}</h1>
              <span class="rw-status" :class="isActive ? 'ok' : 'danger'">
                <i :class="isActive ? 'i-mdi-check-circle-outline' : 'i-mdi-close-circle-outline'" aria-hidden="true" />
                <span>{{ t(isActive ? 'tenant.list.active' : 'tenant.list.inactive') }}</span>
              </span>
            </div>
            <div class="rw-tenancy-meta rw-mono">
              {{ tenant.tenancyName || '—' }} · {{ tenant.region || '—' }} · {{ accountTypeLabel }} · {{ activeDaysLabel }}
            </div>
          </div>
        </div>

        <div class="rw-head-actions">
          <a
            :href="consoleLoginUrl"
            target="_blank"
            rel="noopener noreferrer"
            class="rw-btn rw-btn-sm rw-btn-pine-outline"
            :title="consoleLoginUrl"
          >
            <i class="i-mdi-login-variant" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.openConsoleLogin') }}</span>
            <i class="i-mdi-open-in-new rw-ext-ic" aria-hidden="true" />
          </a>
          <a
            :href="CLOUD_SUPPORT_PORTAL_URL"
            target="_blank"
            rel="noopener noreferrer"
            class="rw-btn rw-btn-sm"
            :title="CLOUD_SUPPORT_PORTAL_URL"
          >
            <i class="i-mdi-lifebuoy" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.openSupportPortal') }}</span>
            <i class="i-mdi-open-in-new rw-ext-ic" aria-hidden="true" />
          </a>
          <span class="rw-action-divider" aria-hidden="true" />
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('proxy')">
            <i class="i-mdi-shield-outline" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.proxyConfig') }}</span>
          </button>
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('name')">
            <i class="i-mdi-pencil-outline" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.editAlias') }}</span>
          </button>
          <button
            v-if="canDowngrade || apiMode === 'restricted'"
            type="button"
            class="rw-btn rw-btn-sm"
            @click="openPermissionWizard"
          >
            <i class="i-mdi-shield-key-outline" aria-hidden="true" />
            <span>{{ t(apiMode === 'restricted' ? 'redwood.tenantDetail.managedPerm' : 'redwood.tenantDetail.downgradePerm') }}</span>
          </button>
          <button
            v-if="canPermission('BASIC_READ')"
            type="button"
            class="rw-btn rw-btn-sm rw-btn-primary"
            @click="openAction('update')"
          >
            <i class="i-mdi-refresh" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.updateInfo') }}</span>
          </button>
        </div>
      </header>

      <div class="rw-detail-grid">
        <section class="rw-card">
          <div class="rw-card-head">
            <h3>{{ t('redwood.tenantDetail.metaCardTitle') }}</h3>
            <span class="rw-card-id rw-mono">#{{ tenant.id }}</span>
          </div>
          <div class="rw-card-body">
            <dl class="rw-kv-grid">
              <div><dt>{{ t('redwood.tenantDetail.alias') }}</dt><dd>{{ tenant.defName || '—' }}</dd></div>
              <div><dt>{{ t('redwood.tenantDetail.tenancyName') }}</dt><dd class="rw-mono">{{ tenant.tenancyName || '—' }}</dd></div>
              <div v-if="tenancyOcid" class="rw-kv-full">
                <dt>{{ t('redwood.tenantDetail.tenancyOcid') }}</dt>
                <dd><RedwoodCopyValue :value="tenancyOcid" truncate show-copy-label /></dd>
              </div>
              <div v-if="userOcid" class="rw-kv-full">
                <dt>{{ t('redwood.tenantDetail.userOcid') }}</dt>
                <dd><RedwoodCopyValue :value="userOcid" truncate show-copy-label /></dd>
              </div>
              <div v-if="loginEmail" class="rw-kv-full">
                <dt>{{ t('redwood.tenantDetail.loginEmail') }}</dt>
                <dd><RedwoodCopyValue :value="loginEmail" show-copy-label /></dd>
              </div>
              <div>
                <dt>{{ t('redwood.tenantDetail.homeRegion') }}</dt>
                <dd class="rw-mono">
                  {{ tenant.region || '—' }}
                  <span v-if="homeRegionCode && homeRegionCode !== tenant.region" class="rw-region-sub">({{ homeRegionCode }})</span>
                </dd>
              </div>
              <div><dt>{{ t('redwood.tenantDetail.accountType') }}</dt><dd>{{ accountTypeLabel }}</dd></div>
              <div>
                <dt>{{ t('redwood.tenantDetail.costAndDays') }}</dt>
                <dd>
                  <button type="button" class="rw-inline-link" @click="openAction('cost')">{{ tenant.accountCost || t('tenant.common.unset') }}</button>
                  <span class="rw-sep">·</span>
                  <span>{{ activeDaysLabel }}</span>
                </dd>
              </div>
              <div><dt>{{ t('redwood.tenantDetail.apiMode') }}</dt><dd>{{ t(`tenant.apiMode.${apiMode}`) }}</dd></div>
              <div>
                <dt>{{ t('redwood.tenantDetail.proxyStatus') }}</dt>
                <dd>
                  <button type="button" class="rw-inline-link" @click="openAction('proxy')">{{ proxyText }}</button>
                </dd>
              </div>
              <div><dt>{{ t('redwood.tenantDetail.createdAt') }}</dt><dd class="rw-mono">{{ tenant.createdAtStr || '—' }}</dd></div>
            </dl>
          </div>
        </section>

        <section class="rw-card">
          <div class="rw-card-head">
            <h3>{{ t('redwood.tenantDetail.quickCardTitle') }}</h3>
          </div>
          <div class="rw-action-list">
            <button type="button" class="rw-action-row" @click="openAction('detail')">
              <span class="rw-action-tile" aria-hidden="true">
                <i class="i-mdi-card-account-details-outline" />
              </span>
              <span class="rw-action-copy">
                <strong>{{ t('redwood.tenantDetail.accountDetail') }}</strong>
                <small>{{ t('redwood.tenantDetail.accountDetailDesc') }}</small>
              </span>
              <i class="i-mdi-chevron-right rw-action-arrow" aria-hidden="true" />
            </button>

            <button v-if="!managed" type="button" class="rw-action-row" @click="openAction('quota')">
              <span class="rw-action-tile" aria-hidden="true">
                <i class="i-mdi-chart-box-outline" />
              </span>
              <span class="rw-action-copy">
                <strong>{{ t('redwood.tenantDetail.quotaAction') }}</strong>
                <small>{{ t('redwood.tenantDetail.quotaShortDesc') }}</small>
              </span>
              <i class="i-mdi-chevron-right rw-action-arrow" aria-hidden="true" />
            </button>

            <button v-if="canPermission('REGION_SUBSCRIBE')" type="button" class="rw-action-row" @click="openLimitsIncrease('create')">
              <span class="rw-action-tile" aria-hidden="true">
                <i class="i-mdi-trending-up" />
              </span>
              <span class="rw-action-copy">
                <strong>{{ isEn ? 'Region & Limit Increase' : '申请扩区与服务提额' }}</strong>
                <small>{{ isEn ? 'Submit official region count or quota increase requests' : '直连云端 Limits Increase API 提交扩区与配额提额并追踪进度' }}</small>
              </span>
              <i class="i-mdi-chevron-right rw-action-arrow" aria-hidden="true" />
            </button>

            <button v-if="canPermission('TRAFFIC_READ')" type="button" class="rw-action-row" @click="openAction('traffic')">
              <span class="rw-action-tile" aria-hidden="true">
                <i class="i-mdi-bell-outline" />
              </span>
              <span class="rw-action-copy">
                <strong>{{ t('redwood.tenantDetail.trafficAction') }}</strong>
                <small>{{ t('redwood.tenantDetail.trafficShortDesc') }}</small>
              </span>
              <i class="i-mdi-chevron-right rw-action-arrow" aria-hidden="true" />
            </button>

            <button type="button" class="rw-action-row" @click="openAction('export')">
              <span class="rw-action-tile" aria-hidden="true">
                <i class="i-mdi-tray-arrow-down" />
              </span>
              <span class="rw-action-copy">
                <strong>{{ t('redwood.tenantDetail.exportAction') }}</strong>
                <small>{{ t('redwood.tenantDetail.exportShortDesc') }}</small>
              </span>
              <i class="i-mdi-chevron-right rw-action-arrow" aria-hidden="true" />
            </button>
          </div>
          <div class="rw-card-foot">
            <button type="button" class="rw-foot-link" @click="openManageTab">
              <span>{{ t('redwood.tenantDetail.openAllManage') }}</span>
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </button>
          </div>
        </section>
      </div>

      <!-- Row 2: Live Compute Instances & Subscribed Regions (Aligned to exact same grid rails) -->
      <div class="rw-detail-grid">
        <section class="rw-card">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ t('redwood.tenantDetail.instancesCardTitle') }}</h3>
              <span class="rw-count-badge">{{ previewInstancesTotal }}</span>
            </div>
            <div class="rw-head-links">
              <button type="button" class="rw-inline-link" @click="openAllInstances">
                {{ t('redwood.tenantDetail.viewAllInstances') }} →
              </button>
              <button
                v-if="canPermission('INSTANCE_CREATE')"
                type="button"
                class="rw-btn rw-btn-xs"
                @click="openLaunchBoot"
              >
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ t('redwood.tenantDetail.launchInstance') }}</span>
              </button>
            </div>
          </div>

          <div v-if="instancesLoading && !previewInstances.length" class="rw-sub-empty">
            {{ t('instances.loading') }}
          </div>

          <div v-else-if="previewInstances.length" class="rw-mini-table-wrap">
            <table class="rw-mini-table">
              <thead>
                <tr>
                  <th scope="col">{{ t('redwood.instances.colInstance') }}</th>
                  <th scope="col">{{ t('redwood.instances.colState') }}</th>
                  <th scope="col">{{ t('redwood.instances.colShape') }}</th>
                  <th scope="col">{{ t('redwood.instances.colIpv4') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="inst in previewInstances" :key="inst.id">
                  <td>
                    <button type="button" class="rw-inline-link rw-inst-name" @click="openInstanceDetail(inst)">
                      {{ inst.displayName || t('instances.unnamed') }}
                    </button>
                    <span class="rw-mini-sub rw-mono">{{ inst.regionCode || inst.regionName || '—' }}</span>
                  </td>
                  <td>
                    <span class="rw-status rw-status-sm" :class="instanceStateTone(inst.state)">
                      <span class="rw-dot" aria-hidden="true" />
                      <span>{{ instanceStateLabel(inst.state) }}</span>
                    </span>
                  </td>
                  <td class="rw-mono">
                    <div>{{ inst.shape || '—' }}</div>
                    <span class="rw-mini-sub">{{ inst.ocpus ?? '—' }}C / {{ inst.memoryInGBs ?? '—' }}G</span>
                  </td>
                  <td>
                    <RedwoodCopyValue v-if="inst.publicIps" :value="inst.publicIps" hover-only />
                    <span v-else class="rw-muted">—</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div v-else class="rw-sub-empty rw-sub-empty-col">
            <i class="i-mdi-server rw-empty-ic" aria-hidden="true" />
            <span>{{ t('redwood.tenantDetail.instancesEmpty') }}</span>
            <button
              v-if="canPermission('INSTANCE_CREATE')"
              type="button"
              class="rw-btn rw-btn-sm"
              @click="openLaunchBoot"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('redwood.tenantDetail.launchInstance') }}</span>
            </button>
          </div>
        </section>

        <section class="rw-card">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ t('redwood.tenantDetail.regionsCardTitle') }}</h3>
              <span class="rw-count-badge">{{ totalSubscribedCount }}</span>
            </div>
            <button
              v-if="canPermission('REGION_SUBSCRIBE')"
              type="button"
              class="rw-inline-link"
              @click="openRegionSubscriptions"
            >
              {{ t('redwood.tenantDetail.manageSubscriptions') }} →
            </button>
          </div>

          <div v-if="regionsLoading && !splitRegions.home" class="rw-sub-empty">
            {{ t('redwood.regionLoading') }}
          </div>

          <div v-else class="rw-region-list">
            <div v-if="splitRegions.home" class="rw-region-row is-home">
              <div class="rw-region-meta">
                <span class="rw-home-pill">{{ t('redwood.homeBadge') }}</span>
                <code class="rw-mono rw-region-code">{{ splitRegions.home.region }}</code>
              </div>
              <button type="button" class="rw-inline-link rw-region-act" @click="openRegionInstances(splitRegions.home)">
                {{ t('redwood.tenantDetail.viewRegionInstances') }} →
              </button>
            </div>

            <div
              v-for="reg in pagedExtraRegions.items"
              :key="reg.id"
              class="rw-region-row"
            >
              <div class="rw-region-meta">
                <i class="i-mdi-earth rw-region-ic" aria-hidden="true" />
                <code class="rw-mono rw-region-code">{{ reg.region }}</code>
              </div>
              <button type="button" class="rw-inline-link rw-region-act" @click="openRegionInstances(reg)">
                {{ t('redwood.tenantDetail.viewRegionInstances') }} →
              </button>
            </div>

            <div v-if="!splitRegions.extras.length" class="rw-region-only-note">
              <span>{{ t('redwood.homeRegionOnly') }}</span>
            </div>
          </div>

          <div v-if="pagedExtraRegions.paginated" class="rw-card-foot rw-card-foot-pager">
            <span class="rw-foot-muted">
              {{ t('redwood.pageInfo', { page: pagedExtraRegions.page, total: pagedExtraRegions.totalPages }) }}
            </span>
            <div class="rw-pager-btns">
              <button type="button" class="rw-btn rw-btn-xs" :disabled="pagedExtraRegions.page <= 1" @click="prevExtraRegionsPage">
                <i class="i-mdi-chevron-left" aria-hidden="true" />
              </button>
              <button type="button" class="rw-btn rw-btn-xs" :disabled="pagedExtraRegions.page >= pagedExtraRegions.totalPages" @click="nextExtraRegionsPage">
                <i class="i-mdi-chevron-right" aria-hidden="true" />
              </button>
            </div>
          </div>
          <div v-else-if="canPermission('REGION_SUBSCRIBE')" class="rw-card-foot">
            <button type="button" class="rw-foot-link" @click="openRegionSubscriptions">
              <span>{{ t('redwood.tenantDetail.subscribeMoreRegions') }}</span>
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </button>
          </div>
        </section>
      </div>
    </template>

    <!-- TAB 2: Quotas, Security, Email MFA, Social SSO, Export & Danger Zone -->
    <template v-else-if="tenant && activeTab === 'manage'">
      <div class="rw-section-head">
        <h2>{{ t('redwood.tenantDetail.manageTitle') }}</h2>
      </div>
      <div class="rw-manage-grid">
        <section v-if="!managed" class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-chart-box-outline" aria-hidden="true" /> {{ t('redwood.tenantDetail.quotaCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.quotaCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openAction('quota')">{{ t('redwood.tenantDetail.quotaAction') }}</button>
        </section>

        <section v-if="canPermission('REGION_SUBSCRIBE')" class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-trending-up" aria-hidden="true" /> {{ isEn ? 'Region & Service Limit Increase' : '申请扩区与配额提额' }}</h3>
          <p>{{ isEn ? 'Request higher subscribed region counts, compute cores, block storage, or reserved IPs directly via cloud API.' : '通过云端 Limits Increase API 直接申请提升订阅区域上限、算力核心或块存储配额，并实时追踪审批进度。' }}</p>
          <div style="display:flex;gap:8px;flex-wrap:wrap">
            <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openLimitsIncrease('create')">{{ isEn ? 'Request Increase' : '申请扩区 / 提额' }}</button>
            <button type="button" class="rw-btn rw-btn-sm" @click="openLimitsIncrease('history')">{{ isEn ? 'View History' : '审批进度' }}</button>
          </div>
        </section>

        <section v-if="canPermission('TRAFFIC_READ')" class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-bell-outline" aria-hidden="true" /> {{ t('redwood.tenantDetail.trafficCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.trafficCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('traffic')">{{ t('redwood.tenantDetail.trafficAction') }}</button>
        </section>

        <section v-if="!managed" class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-email-outline" aria-hidden="true" /> {{ t('redwood.tenantDetail.emailCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.emailCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('email')">{{ t('redwood.tenantDetail.emailAction') }}</button>
        </section>

        <section v-if="canPermission('DOMAIN_SECURITY_MANAGE')" class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-share-variant-outline" aria-hidden="true" /> {{ t('redwood.tenantDetail.socialCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.socialCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('social')">{{ t('redwood.tenantDetail.socialAction') }}</button>
        </section>

        <section class="rw-card rw-card-body rw-manage-card">
          <h3><i class="i-mdi-tray-arrow-down" aria-hidden="true" /> {{ t('redwood.tenantDetail.exportCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.exportCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm" @click="openAction('export')">{{ t('redwood.tenantDetail.exportAction') }}</button>
        </section>

        <section class="rw-card rw-card-body rw-manage-card rw-danger-card">
          <h3 class="rw-danger-title"><i class="i-mdi-trash-can-outline" aria-hidden="true" /> {{ t('redwood.tenantDetail.dangerCardTitle') }}</h3>
          <p>{{ t('redwood.tenantDetail.dangerCardDesc') }}</p>
          <button type="button" class="rw-btn rw-btn-sm rw-btn-danger" @click="deleteOpen = true">{{ t('tenant.actions.delete') }}</button>
        </section>
      </div>
    </template>

    <!-- Reuse Real Existing Tenant Dialogs -->
    <TenantIdentityDialogs v-if="identityOpen" :tenant="tenant" :action="action" @close="closeAction" @changed="loadTenant" />
    <TenantResourceDialogs v-if="resourceOpen" :tenant="tenant" :action="action" @close="closeAction" @changed="loadTenant" />
    <TenantOperationDialogs v-if="operationOpen" :tenant="tenant" :action="action" :cloud-type="1" @close="closeAction" @changed="loadTenant" />
    <TenantUpdateDialog v-if="action === 'update' && tenant" :tenant="tenant" @close="closeAction" @changed="loadTenant" />

    <el-drawer
      :model-value="editOpen"
      direction="rtl"
      size="min(460px, 94vw)"
      append-to-body
      destroy-on-close
      :close-on-click-modal="!saving"
      :close-on-press-escape="!saving"
      :show-close="!saving"
      @close="closeAction"
    >
      <template #header>
        <div class="rw-drawer-head">
          <div class="rw-drawer-icon" aria-hidden="true">
            <i :class="action === 'name' ? 'i-mdi-pencil-outline' : 'i-mdi-currency-usd'" />
          </div>
          <div>
            <h3 class="rw-drawer-title">{{ action === 'name' ? t('tenant.edit.nameTitle') : t('tenant.edit.costTitle') }}</h3>
            <p class="rw-drawer-sub">{{ tenant?.defName || tenant?.tenancyName || tenant?.userName || '' }}</p>
          </div>
        </div>
      </template>
      <form class="rw-edit-form" @submit.prevent="saveInlineEdit">
        <label class="rw-field-label" for="rw-td-edit-input">
          {{ action === 'name' ? t('tenant.edit.name') : t('tenant.edit.cost') }}
        </label>
        <el-input id="rw-td-edit-input" v-model="editingValue" :disabled="saving" />
        <p class="rw-field-hint">
          {{ action === 'name' ? t('tenant.edit.nameHint') : t('tenant.edit.costHint') }}
        </p>
        <PageErrorNotice v-if="editError">{{ editError }}</PageErrorNotice>
      </form>
      <template #footer>
        <div class="rw-drawer-footer">
          <GhostBtn :disabled="saving" @click="closeAction">{{ t('tenant.common.cancel') }}</GhostBtn>
          <PrimaryBtn :loading="saving" @click="saveInlineEdit">{{ saving ? t('tenant.common.saving') : t('tenant.common.save') }}</PrimaryBtn>
        </div>
      </template>
    </el-drawer>

    <el-dialog v-model="deleteOpen" :title="t('tenant.actions.delete')" width="440px" align-center append-to-body destroy-on-close>
      <p style="margin:0;color:var(--rw-text-2);">{{ t('tenant.delete.description') }}</p>
      <template #footer>
        <GhostBtn :disabled="deleting" @click="deleteOpen = false">{{ t('tenant.delete.keep') }}</GhostBtn>
        <button type="button" class="rw-btn rw-btn-danger-solid" :disabled="deleting" @click="confirmDeleteTenant">
          {{ deleting ? t('tenant.common.saving') : t('tenant.actions.delete') }}
        </button>
      </template>
    </el-dialog>
    <RedwoodLimitsIncreaseDrawer
      v-model="limitsIncreaseOpen"
      :tenant-id="tenantId"
      :tenant-name="tenant?.defName || tenant?.tenancyName || tenant?.userName || ''"
      :initial-tab="limitsIncreaseInitialTab"
      initial-preset="regions"
    />
  </div>
</template>

<style scoped>
.rw-td-wrap {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.rw-tenancy-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px 16px;
  padding: 14px 18px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  border-radius: 6px;
}
.rw-tenancy-title-group {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.rw-res-tile {
  width: 40px;
  height: 40px;
  border-radius: 6px;
  display: grid;
  place-items: center;
  color: #ffffff;
  font-size: 20px;
  flex-shrink: 0;
}
.rw-res-tile.ok { background: #246b5a; }
.rw-res-tile.danger { background: #b3261e; }
.rw-tenancy-titles {
  min-width: 0;
}
.rw-tenancy-name-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-tenancy-name-line h1 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.25;
}
.rw-tenancy-meta {
  font-size: 12px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.rw-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
}
.rw-section-head h2 {
  margin: 0;
  font-size: 16px;
  font-weight: 700;
}
.rw-head-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-action-divider {
  width: 1px;
  height: 18px;
  background: var(--rw-border);
  margin: 0 2px;
}
.rw-ext-ic {
  font-size: 13px;
  opacity: 0.72;
}
.rw-region-sub {
  color: var(--rw-text-muted);
  font-weight: 500;
  margin-left: 4px;
}
a.rw-btn {
  text-decoration: none;
}
.rw-btn-pine-outline {
  color: var(--rw-pine);
  border-color: var(--rw-pine-border);
  background: var(--rw-pine-bg);
}
.rw-btn-pine-outline:hover {
  background: color-mix(in srgb, var(--rw-pine) 16%, var(--rw-surface));
  border-color: var(--rw-pine);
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
  height: 100%;
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  overflow: hidden;
}
.rw-card-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 11px 16px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-border);
  flex-shrink: 0;
}
.rw-card-head h3 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
}
.rw-card-body {
  padding: 16px;
  flex: 1;
}
.rw-card-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 16px;
  background: var(--rw-banner);
  border-top: 1px solid var(--rw-divider);
  margin-top: auto;
  flex-shrink: 0;
}
.rw-foot-link {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.rw-foot-link:hover {
  text-decoration: underline;
}
.rw-foot-muted {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-head-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.rw-count-badge {
  font-family: var(--mono);
  font-size: 11.5px;
  font-weight: 600;
  padding: 1px 7px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
}
.rw-head-links {
  display: inline-flex;
  align-items: center;
  gap: 10px;
}
.rw-btn-xs {
  height: 24px;
  padding: 0 8px;
  font-size: 12px;
}
.rw-action-list {
  display: flex;
  flex-direction: column;
  flex: 1;
}
.rw-mini-table-wrap {
  flex: 1;
  overflow-x: auto;
}
.rw-mini-table {
  width: 100%;
  border-collapse: collapse;
  text-align: left;
  font-size: 13px;
}
.rw-mini-table th {
  padding: 8px 14px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 700;
  border-bottom: 1px solid var(--rw-border);
  white-space: nowrap;
}
.rw-mini-table td {
  padding: 9px 14px;
  border-bottom: 1px solid var(--rw-divider);
  vertical-align: middle;
  white-space: nowrap;
}
.rw-mini-table tbody tr:last-child td {
  border-bottom: 0;
}
.rw-mini-table tbody tr:hover td {
  background: var(--rw-surface-hover);
}
.rw-inst-name {
  display: block;
  max-width: 210px;
  overflow: hidden;
  text-overflow: ellipsis;
}
.rw-mini-sub {
  display: block;
  font-size: 11.5px;
  color: var(--rw-text-muted);
  margin-top: 1px;
}
.rw-status.warn {
  color: var(--rw-warn);
  background: var(--rw-warn-bg);
}
.rw-status.neutral {
  color: var(--rw-text-muted);
  background: var(--rw-surface-subtle);
}
.rw-status-sm {
  font-size: 11.5px;
  padding: 2px 7px;
}
.rw-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
  flex-shrink: 0;
}
.rw-sub-empty {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  min-height: 150px;
  padding: 24px 16px;
  color: var(--rw-text-muted);
  font-size: 13px;
}
.rw-sub-empty-col {
  flex-direction: column;
  gap: 10px;
}
.rw-empty-ic {
  font-size: 26px;
  color: var(--rw-border-strong);
}
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-region-list {
  display: flex;
  flex-direction: column;
  flex: 1;
}
.rw-region-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 16px;
  border-bottom: 1px solid var(--rw-divider);
}
.rw-region-row:last-child {
  border-bottom: 0;
}
.rw-region-row:hover {
  background: var(--rw-surface-hover);
}
.rw-region-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.rw-home-pill {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  border: 1px solid var(--rw-pine-border);
}
.rw-region-ic {
  font-size: 15px;
  color: var(--rw-text-muted);
}
.rw-region-code {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
}
.rw-region-act {
  font-size: 12.5px;
}
.rw-region-only-note {
  padding: 12px 16px;
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pager-btns {
  display: inline-flex;
  gap: 4px;
}
.rw-loading-box {
  min-height: 260px;
  padding: 36px;
  display: flex;
  align-items: center;
  justify-content: center;
  text-align: center;
  color: var(--rw-text-muted);
}
.rw-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 18px;
  margin: 0;
}
.rw-kv-full {
  grid-column: 1 / -1;
}
.rw-kv-grid dt {
  font-size: 12px;
  color: var(--rw-text-muted);
  margin-bottom: 3px;
}
.rw-kv-grid dd {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  word-break: break-word;
}
.rw-mono {
  font-family: var(--mono);
  font-size: 12.5px;
}
.rw-card-id {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-inline-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font: inherit;
  font-weight: 600;
  cursor: pointer;
}
.rw-inline-link:hover {
  text-decoration: underline;
}
.rw-sep {
  margin: 0 5px;
  color: var(--rw-text-muted);
}
.rw-action-list {
  display: flex;
  flex-direction: column;
}
.rw-action-row {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding: 13px 16px;
  border: 0;
  border-bottom: 1px solid var(--rw-divider);
  background: transparent;
  color: var(--rw-text);
  text-align: left;
  cursor: pointer;
  transition: background-color 140ms ease;
}
.rw-action-row:last-child {
  border-bottom: 0;
}
.rw-action-row:hover {
  background: var(--rw-surface-hover);
}
.rw-action-tile {
  width: 34px;
  height: 34px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  border: 1px solid var(--rw-divider);
  color: var(--rw-text-2);
  display: grid;
  place-items: center;
  font-size: 18px;
  flex-shrink: 0;
  transition: background-color 140ms ease, border-color 140ms ease, color 140ms ease;
}
.rw-action-row:hover .rw-action-tile {
  background: var(--rw-pine-bg);
  border-color: var(--rw-pine-border);
  color: var(--rw-pine);
}
.rw-action-copy {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-action-copy strong {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--rw-text);
  line-height: 1.35;
}
.rw-action-row:hover .rw-action-copy strong {
  color: var(--rw-pine);
}
.rw-action-copy small {
  font-size: 12px;
  color: var(--rw-text-muted);
  line-height: 1.4;
}
.rw-action-arrow {
  font-size: 17px;
  color: var(--rw-text-muted);
  flex-shrink: 0;
  transition: transform 140ms ease, color 140ms ease;
}
.rw-action-row:hover .rw-action-arrow {
  color: var(--rw-pine);
  transform: translateX(2px);
}

.rw-manage-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(270px, 1fr));
  gap: 14px;
}
.rw-manage-card {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 8px;
}
.rw-manage-card h3 {
  margin: 0;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 14.5px;
  font-weight: 700;
}
.rw-manage-card p {
  margin: 0 0 6px;
  font-size: 12.5px;
  color: var(--rw-text-2);
  line-height: 1.5;
  flex: 1;
}
.rw-danger-card {
  border-color: color-mix(in srgb, var(--rw-danger) 45%, var(--rw-border));
}
.rw-danger-title {
  color: var(--rw-danger);
}

.rw-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px 2px 6px;
  border-radius: 3px;
  font-size: 12px;
  font-weight: 600;
}
.rw-status.ok {
  color: var(--rw-ok);
  background: var(--rw-ok-bg);
}
.rw-status.danger {
  color: var(--rw-danger);
  background: var(--rw-danger-bg);
}

.rw-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 6px;
  height: 32px;
  padding: 0 12px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.rw-btn:hover:not(:disabled) {
  background: var(--rw-surface-hover);
}
.rw-btn-sm {
  height: 28px;
  padding: 0 10px;
  font-size: 12.5px;
}
.rw-btn-primary {
  background: var(--brand-solid);
  border-color: var(--brand-solid);
  color: var(--text-on-solid);
}
.rw-btn-primary:hover:not(:disabled) {
  background: var(--brand-solid-hover);
  border-color: var(--brand-solid-hover);
  color: var(--text-on-solid);
}
.rw-btn-danger {
  color: var(--rw-danger);
}
.rw-btn-danger:hover:not(:disabled) {
  background: var(--rw-danger-bg);
  border-color: var(--rw-danger);
}
.rw-btn-danger-solid {
  background: var(--rw-danger);
  border-color: var(--rw-danger);
  color: #ffffff;
}
.rw-btn-danger-solid:hover:not(:disabled) {
  background: color-mix(in srgb, var(--rw-danger) 86%, #000000);
  border-color: color-mix(in srgb, var(--rw-danger) 86%, #000000);
  color: #ffffff;
}
.rw-drawer-head {
  display: flex;
  align-items: center;
  gap: 12px;
}
.rw-drawer-icon {
  width: 34px;
  height: 34px;
  border-radius: 6px;
  background: var(--rw-pine-bg);
  border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 18px;
  flex-shrink: 0;
}
.rw-drawer-title {
  margin: 0;
  font-size: 15.5px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.3;
}
.rw-drawer-sub {
  margin: 2px 0 0;
  font-size: 12.5px;
  color: var(--rw-text-2);
}
.rw-edit-form {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.rw-field-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
}
.rw-field-hint {
  margin: 0;
  font-size: 12.5px;
  color: var(--rw-text-2);
  line-height: 1.55;
}
.rw-drawer-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}

@media (max-width: 960px) {
  .rw-detail-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 640px) {
  .rw-tenancy-banner {
    padding: 14px;
  }
  .rw-action-divider {
    display: none;
  }
  .rw-kv-grid {
    grid-template-columns: 1fr;
  }
  .rw-manage-grid {
    grid-template-columns: 1fr;
  }
  .rw-mini-table-wrap {
    overflow-x: auto;
  }
}
</style>
