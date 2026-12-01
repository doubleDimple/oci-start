<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { isCancel } from 'axios'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PagePagination from '@/components/PagePagination.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { accountActiveDays, describeTenantAccount } from '@/utils/tenantAccount'
import { loadTenantPermissionContext } from '@/utils/tenantPermissions'
import { tenantError, tenantGet, tenantPost, type TenantRow } from '@/api/tenant'
import { getInstanceRegions, instanceError, type InstanceTenant } from '@/api/instances'
import {
  REDWOOD_PAGE_SIZE,
  accountDisplayName,
  paginateFive,
  splitAccountRegions,
  useRedwoodScopeStore,
} from '../stores/useRedwoodScope'

const TenantOperationDialogs = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantOperationDialogs.vue'),
)
const TenantResourceDialogs = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantResourceDialogs.vue'),
)

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const numberFormat = computed(() => new Intl.NumberFormat(locale.value === 'en' ? 'en-US' : 'zh-CN'))
const keyword = ref(String(route.query.keyword || ''))
const submittedKeyword = ref(keyword.value.trim())
const page = ref(Math.max(0, Math.floor(Number(route.query.page) || 0)))
const size = ref([10, 20, 50, 100].includes(Number(route.query.size)) ? Number(route.query.size) : 10)
const rows = ref<TenantRow[]>([])
const total = ref(0)
const loading = ref(false)
const loaded = ref(false)
const error = ref('')
const showAllNames = ref(false)
const revealedNames = ref(new Set<string>())

// Active dialog states
const selected = ref<TenantRow | null>(null)
const action = ref('')
const editingValue = ref('')
const editError = ref('')
const saving = ref(false)

// Delete confirmation modal
const deleteOpen = ref(false)
const deleteTarget = ref<TenantRow | null>(null)
const deleting = ref(false)

// Extra regions slide-out drawer (strict 5/page pagination!)
const extraDrawerOpen = ref(false)
const extraDrawerTenant = ref<TenantRow | null>(null)
const extraRegionsList = ref<InstanceTenant[]>([])
const extraRegionsLoading = ref(false)
const extraRegionsError = ref('')
const extraQuery = ref('')
const extraPage = ref(1)

let requestId = 0
let listController: AbortController | undefined
let extraController: AbortController | undefined
let searchTimer: ReturnType<typeof setTimeout> | undefined
let disposed = false

const pages = computed(() => Math.max(1, Math.ceil(total.value / size.value)))
const editOpen = computed(() => action.value === 'name' || action.value === 'cost')
const operationOpen = computed(() => ['proxy', 'import', 'export', 'batchCheck'].includes(action.value))
const resourceOpen = computed(() => action.value === 'detail')
const scopedAccountId = computed(() => scope.activeAccountId || '')
const scopedAccountLabel = computed(() => {
  if (!scopedAccountId.value) return ''
  const direct = accountDisplayName(scope.activeAccount)
  if (direct) return direct
  const cached = scope.tenantDetailCache[scopedAccountId.value]
  if (cached?.defName || cached?.tenancyName || cached?.userName) {
    return String(cached.defName || cached.tenancyName || cached.userName)
  }
  return `#${scopedAccountId.value}`
})

const extraDrawerSplit = computed(() => {
  const row = extraDrawerTenant.value
  if (!row) return { home: null, extras: [] as InstanceTenant[] }
  const parent: InstanceTenant = {
    id: row.id,
    tenantId: String(row.tenantId || ''),
    userName: String(row.defName || row.userName || ''),
    tenancyName: String(row.tenancyName || ''),
    region: String(row.region || ''),
  }
  return splitAccountRegions(parent, extraRegionsList.value)
})

const filteredExtraDrawerRegions = computed(() => {
  const q = extraQuery.value.trim().toLowerCase()
  const list = extraDrawerSplit.value.extras
  if (!q) return list
  return list.filter(item => `${item.region} ${item.tenancyName} ${item.userName}`.toLowerCase().includes(q))
})

const pagedExtraDrawerRegions = computed(() =>
  paginateFive(filteredExtraDrawerRegions.value, extraPage.value, REDWOOD_PAGE_SIZE),
)

watch(extraQuery, () => {
  extraPage.value = 1
})

function isActive(row: TenantRow): boolean {
  return row.active !== false && row.isActive !== false
}

function extraRegionCount(row: TenantRow): number {
  if (Array.isArray(row.children)) {
    const others = row.children.filter(
      (child: Record<string, unknown>) => String(child.idStr ?? child.id) !== row.id && child.region !== row.region,
    )
    return others.length
  }
  return row.hasChildren === true ? -1 : 0
}

function nameVisible(row: TenantRow): boolean {
  return showAllNames.value !== revealedNames.value.has(row.id)
}

function maskName(val = ''): string {
  if (!val) return t('tenant.common.unnamed')
  return val.length > 2 ? `${val[0]}***${val.at(-1)}` : '***'
}

function displayTenancy(row: TenantRow): string {
  const val = String(row.tenancyName || '')
  return nameVisible(row) ? (val || t('tenant.common.unnamed')) : maskName(val)
}

function toggleAllNames() {
  showAllNames.value = !showAllNames.value
  revealedNames.value = new Set()
}

function toggleRowName(row: TenantRow) {
  const next = new Set(revealedNames.value)
  if (next.has(row.id)) next.delete(row.id)
  else next.add(row.id)
  revealedNames.value = next
}

function accountTypeLabel(row: TenantRow): string {
  return describeTenantAccount(row, key => t(key)).label
}

function activeDaysText(row: TenantRow): string {
  const days = accountActiveDays(row.activeDays)
  return days === null
    ? t('tenant.list.activeDaysUnknown')
    : t('tenant.list.activeDays', { days: numberFormat.value.format(days) }, days)
}

function apiMode(row: TenantRow): 'ordinary' | 'restricted' | 'unknown' {
  if (row.permissionMode == null || row.permissionMode === '') return 'ordinary'
  return row.permissionMode === 'managed-v1' ? 'restricted' : 'unknown'
}

function proxyTitle(row: TenantRow): string {
  return row.proxyForce
    ? t('tenant.proxy.forced')
    : row.proxyBound
      ? t('tenant.proxy.bound')
      : t('tenant.proxy.configure')
}

function normalizeTenantRow(item: Record<string, any>): TenantRow {
  const normalized: TenantRow = { ...item, id: String(item.idStr ?? item.id) }
  scope.cacheTenantRow(normalized)
  return normalized
}

async function fetchScopedTenantRow(activeId: string, signal: AbortSignal): Promise<TenantRow | null> {
  if (!scope.accountsLoaded) {
    await scope.loadAccounts()
  }
  const activeAcc = scope.accounts.find(item => item.id === activeId) || scope.activeAccount
  const cached = scope.tenantDetailCache[activeId]
  const lookupKeywords = [
    activeAcc?.tenancyName,
    activeAcc?.userName,
    cached?.tenancyName,
    cached?.defName,
  ].filter((v): v is string => typeof v === 'string' && v.trim().length > 0)

  const uniqueKeywords = Array.from(new Set(lookupKeywords))
  for (const kw of uniqueKeywords) {
    const res = await tenantGet<{ content?: Record<string, any>[] }>(
      '/tenants/list/json',
      { cloudType: 1, page: 0, size: 50, keyword: kw },
      { signal },
    )
    const hit = (res?.content || []).find(item => String(item.idStr ?? item.id) === activeId)
    if (hit) return normalizeTenantRow(hit)
  }

  const fallbackList = await tenantGet<{ content?: Record<string, any>[] }>(
    '/tenants/list/json',
    { cloudType: 1, page: 0, size: 100 },
    { signal },
  )
  const fallbackHit = (fallbackList?.content || []).find(item => String(item.idStr ?? item.id) === activeId)
  if (fallbackHit) return normalizeTenantRow(fallbackHit)

  try {
    const context = await loadTenantPermissionContext(activeId, signal)
    return normalizeTenantRow({
      ...(cached || {}),
      ...(activeAcc ? { userName: activeAcc.userName, tenancyName: activeAcc.tenancyName, region: activeAcc.region } : {}),
      ...context,
      id: String(context.id || activeId),
    })
  } catch {
    return cached || null
  }
}

async function load() {
  const current = ++requestId
  listController?.abort()
  listController = new AbortController()
  loading.value = true
  error.value = ''
  try {
    const activeId = scopedAccountId.value
    if (activeId) {
      const matched = await fetchScopedTenantRow(activeId, listController.signal)
      if (current !== requestId || disposed) return
      const q = submittedKeyword.value.trim().toLowerCase()
      const passesSearch = !q || !matched || [
        matched.defName,
        matched.userName,
        matched.tenancyName,
        matched.region,
        matched.regionEn,
      ].some(val => String(val || '').toLowerCase().includes(q))
      rows.value = matched && passesSearch ? [matched] : []
      total.value = rows.value.length
      loaded.value = true
      return
    }
    const result = await tenantGet<{ content: Record<string, any>[]; totalElements: number }>(
      '/tenants/list/json',
      {
        cloudType: 1,
        page: page.value,
        size: size.value,
        keyword: submittedKeyword.value || undefined,
      },
      { signal: listController.signal },
    )
    if (current !== requestId || disposed) return
    if (!Array.isArray(result?.content)) {
      error.value = t('tenant.list.loadFailed')
      return
    }
    total.value = Number(result.totalElements || 0)
    rows.value = result.content.map(normalizeTenantRow)
    loaded.value = true
  } catch (cause) {
    if (current === requestId && !disposed && !isCancel(cause)) {
      error.value = tenantError(cause)
    }
  } finally {
    if (current === requestId && !disposed) loading.value = false
  }
}

function clearTenantScope() {
  scope.selectFleet()
}

function handleSearchInput(event: Event) {
  if ((event as InputEvent).isComposing) return
  clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    submittedKeyword.value = keyword.value.trim()
    page.value = 0
    void load()
  }, 300)
}

function handleSearchSubmit() {
  clearTimeout(searchTimer)
  submittedKeyword.value = keyword.value.trim()
  page.value = 0
  void load()
}

function handlePageChange(nextPage: number) {
  if (nextPage < 1 || nextPage > pages.value) return
  page.value = nextPage - 1
  void load()
}

function handleSizeChange(nextSize: number) {
  size.value = nextSize
  page.value = 0
  void load()
}

function openTenantWorkspace(row: TenantRow) {
  scope.cacheTenantRow(row)
  scope.selectAccount(row.id, row.id)
  void router.push({ path: `/redwood/tenant/${encodeURIComponent(row.id)}`, query: { tab: 'info' } })
}

function enterHomeRegion(row: TenantRow) {
  scope.cacheTenantRow(row)
  scope.selectAccount(row.id, row.id)
  void router.push({ path: '/oci/list', query: { tenantId: row.id, cloudType: '1' } })
}

function openBootPage(row: TenantRow) {
  scope.cacheTenantRow(row)
  scope.selectAccount(row.id, row.id)
  void router.push({ path: '/tenants/bootPage', query: { tenantId: row.id, cloudType: '1' } })
}

function openImportPage() {
  void router.push({ path: '/tenants/addSpeed', query: { cloudType: '1' } })
}

function openAction(nextAction: string, row: TenantRow | null = null) {
  selected.value = row
  editingValue.value = String((nextAction === 'name' ? row?.defName : row?.accountCost) ?? '')
  editError.value = ''
  action.value = nextAction
}

function closeAction() {
  action.value = ''
  selected.value = null
}

function handleBatchCommand(cmd: unknown) {
  if (cmd === 'import' || cmd === 'export' || cmd === 'batchCheck') {
    openAction(cmd, null)
  }
}

async function saveInlineEdit() {
  if (!selected.value || saving.value) return
  const row = selected.value
  const kind = action.value
  const val = editingValue.value.trim()
  saving.value = true
  editError.value = ''
  try {
    await tenantPost(
      kind === 'name' ? '/tenants/updateCustomName' : '/tenants/updateAccountCost',
      {
        tenantId: row.id,
        ...(kind === 'name' ? { defName: val } : { accountCost: val }),
      },
    )
    if (disposed) return
    const target = rows.value.find(item => item.id === row.id)
    if (target) {
      target[kind === 'name' ? 'defName' : 'accountCost'] = val
      scope.cacheTenantRow(target)
    }
    closeAction()
    ElMessage.success(t('tenant.common.saved'))
  } catch (cause) {
    editError.value = tenantError(cause)
  } finally {
    saving.value = false
  }
}

function openDeleteConfirm(row: TenantRow) {
  deleteTarget.value = row
  deleteOpen.value = true
}

async function confirmDeleteTenant() {
  if (!deleteTarget.value || deleting.value) return
  const row = deleteTarget.value
  deleting.value = true
  try {
    await tenantGet('/tenants/deleteApi', { tenantId: row.id })
    if (disposed) return
    ElMessage.success(t('tenant.delete.success'))
    deleteOpen.value = false
    deleteTarget.value = null
    if (scope.activeAccountId === row.id) scope.selectFleet()
    void scope.loadAccounts(true)
    await load()
  } catch (cause) {
    ElMessage.error(tenantError(cause))
  } finally {
    deleting.value = false
  }
}

async function openExtraRegionsDrawer(row: TenantRow) {
  extraDrawerTenant.value = row
  extraDrawerOpen.value = true
  extraQuery.value = ''
  extraPage.value = 1
  extraRegionsError.value = ''
  extraRegionsList.value = []

  // Use cached regions first if already fetched
  const cached = scope.regionsMap[row.id]
  if (cached?.length) {
    extraRegionsList.value = cached
    return
  }
  extraController?.abort()
  const controller = new AbortController()
  extraController = controller
  extraRegionsLoading.value = true
  try {
    const list = await getInstanceRegions(row.id, controller.signal)
    if (controller !== extraController || disposed) return
    extraRegionsList.value = list
    scope.regionsMap = { ...scope.regionsMap, [row.id]: list }
  } catch (cause) {
    if (controller !== extraController || disposed || isCancel(cause)) return
    extraRegionsError.value = instanceError(cause)
  } finally {
    if (controller === extraController && !disposed) extraRegionsLoading.value = false
  }
}

function enterExtraRegion(reg: InstanceTenant) {
  const row = extraDrawerTenant.value
  if (!row) return
  extraDrawerOpen.value = false
  scope.cacheTenantRow(row)
  scope.selectAccount(row.id, reg.id)
  void router.push({ path: '/oci/list', query: { tenantId: reg.id, cloudType: '1' } })
}

function handleDrawerEnterHome() {
  const row = extraDrawerTenant.value
  if (!row) return
  extraDrawerOpen.value = false
  enterHomeRegion(row)
}

function handleExtraPrev() {
  extraPage.value = Math.max(1, pagedExtraDrawerRegions.value.page - 1)
}

function handleExtraNext() {
  extraPage.value = Math.min(pagedExtraDrawerRegions.value.totalPages, pagedExtraDrawerRegions.value.page + 1)
}

function handleChanged() {
  void load()
  void scope.loadAccounts(true)
}

watch(
  () => scope.activeAccountId,
  () => {
    page.value = 0
    void load()
  },
)

onMounted(() => {
  void load()
})

onBeforeUnmount(() => {
  disposed = true
  clearTimeout(searchTimer)
  listController?.abort()
  extraController?.abort()
})
</script>

<template>
  <section class="rw-card rw-tenants-view">
    <div class="rw-toolbar" role="toolbar" :aria-label="t('nav.tenants')">
      <form class="rw-search-form" @submit.prevent="handleSearchSubmit">
        <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
        <input
          v-model="keyword"
          type="search"
          class="rw-input"
          :placeholder="t('redwood.tenants.searchPlaceholder')"
          :aria-label="t('redwood.tenants.searchPlaceholder')"
          @input="handleSearchInput"
        />
      </form>

      <div v-if="scopedAccountId" class="rw-scope-pill">
        <span class="rw-scope-pill-dot" aria-hidden="true" />
        <span class="rw-scope-pill-text">{{ t('redwood.tenants.scopedBanner', { name: scopedAccountLabel }) }}</span>
        <button type="button" class="rw-scope-pill-clear" @click="clearTenantScope">
          {{ t('redwood.tenants.showAllTenants') }}
        </button>
      </div>

      <div class="rw-toolbar-spacer" />

      <button
        type="button"
        class="rw-btn"
        :aria-pressed="showAllNames"
        :title="t(showAllNames ? 'tenant.list.hideName' : 'tenant.list.showName')"
        @click="toggleAllNames"
      >
        <i :class="showAllNames ? 'i-mdi-eye-outline' : 'i-mdi-eye-off-outline'" aria-hidden="true" />
      </button>

      <button type="button" class="rw-btn" :disabled="loading" @click="load">
        <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
        <span>{{ t('tenant.common.refresh') }}</span>
      </button>

      <el-dropdown trigger="click" @command="handleBatchCommand">
        <button type="button" class="rw-btn">
          <span>{{ t('redwood.tenants.batchTools') }}</span>
          <i class="i-mdi-chevron-down" aria-hidden="true" />
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="import">
              <i class="i-mdi-tray-arrow-up" aria-hidden="true" />
              <span>{{ t('redwood.tenants.batchImport') }}</span>
            </el-dropdown-item>
            <el-dropdown-item command="export">
              <i class="i-mdi-tray-arrow-down" aria-hidden="true" />
              <span>{{ t('redwood.tenants.batchExport') }}</span>
            </el-dropdown-item>
            <el-dropdown-item divided command="batchCheck">
              <i class="i-mdi-pulse" aria-hidden="true" />
              <span>{{ t('redwood.tenants.batchCheck') }}</span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <button type="button" class="rw-btn rw-btn-primary" @click="openImportPage">
        <i class="i-mdi-plus" aria-hidden="true" />
        <span>{{ t('redwood.tenants.addApi') }}</span>
      </button>
    </div>

    <div v-if="error" class="rw-error-pad">
      <PageErrorNotice>
        <p>{{ error }}</p>
        <GhostBtn @click="load">{{ t('tenant.common.retry') }}</GhostBtn>
      </PageErrorNotice>
    </div>

    <div class="rw-table-wrap" v-loading="loading" :element-loading-text="t('tenant.list.loading')">
      <table class="rw-table">
        <thead>
          <tr>
            <th scope="col">{{ t('redwood.tenants.colTenant') }}</th>
            <th scope="col">{{ t('redwood.tenants.colCost') }}</th>
            <th scope="col">{{ t('redwood.tenants.colHomeRegion') }}</th>
            <th scope="col">{{ t('redwood.tenants.colExtraRegions') }}</th>
            <th scope="col">{{ t('redwood.tenants.colBoot') }}</th>
            <th scope="col">{{ t('redwood.tenants.colType') }}</th>
            <th scope="col">{{ t('redwood.tenants.colApiMode') }}</th>
            <th scope="col">{{ t('redwood.tenants.colStatus') }}</th>
            <th scope="col">{{ t('redwood.tenants.colActions') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in rows" :key="row.id">
            <th scope="row">
              <div class="rw-tenant-cell">
                <button
                  type="button"
                  class="rw-proxy-shield"
                  :class="{ bound: row.proxyBound || row.proxyForce }"
                  :title="proxyTitle(row)"
                  :aria-label="proxyTitle(row)"
                  @click="openAction('proxy', row)"
                >
                  <i :class="row.proxyBound || row.proxyForce ? 'i-mdi-shield-check-outline' : 'i-mdi-shield-outline'" aria-hidden="true" />
                </button>
                <div class="rw-tenant-meta">
                  <div class="rw-tenant-name-row">
                    <button type="button" class="rw-link-btn" @click="openTenantWorkspace(row)">
                      {{ row.defName || displayTenancy(row) }}
                    </button>
                    <button
                      type="button"
                      class="rw-inline-ic-btn"
                      :title="t('tenant.list.editName')"
                      :aria-label="t('tenant.list.editName')"
                      @click="openAction('name', row)"
                    >
                      <i class="i-mdi-pencil-outline" aria-hidden="true" />
                    </button>
                  </div>
                  <button
                    type="button"
                    class="rw-subtext-btn"
                    :title="t(nameVisible(row) ? 'tenant.list.hideName' : 'tenant.list.showName')"
                    @click="toggleRowName(row)"
                  >
                    <span class="rw-mono">{{ displayTenancy(row) }}</span>
                    <i :class="nameVisible(row) ? 'i-mdi-eye-outline' : 'i-mdi-eye-off-outline'" aria-hidden="true" />
                  </button>
                </div>
              </div>
            </th>

            <td>
              <button type="button" class="rw-inline-edit" @click="openAction('cost', row)">
                <span>{{ row.accountCost || t('tenant.common.unset') }}</span>
                <i class="i-mdi-pencil-outline rw-edit-ic" aria-hidden="true" />
              </button>
              <span class="rw-subtext rw-mono">{{ activeDaysText(row) }}</span>
            </td>

            <!-- Column 1: Home Region -->
            <td>
              <button type="button" class="rw-region-chip" @click="enterHomeRegion(row)">
                <span class="rw-home-tag">{{ t('redwood.homeBadge') }}</span>
                <code class="rw-mono">{{ row.region || '—' }}</code>
              </button>
            </td>

            <!-- Column 2: Extra Regions (Separate aligned column!) -->
            <td>
              <button
                v-if="extraRegionCount(row) !== 0"
                type="button"
                class="rw-extra-btn"
                @click="openExtraRegionsDrawer(row)"
              >
                <span v-if="extraRegionCount(row) > 0">{{ t('redwood.tenants.extraBtn', { count: extraRegionCount(row) }) }}</span>
                <span v-else>{{ t('redwood.tenants.extraInspect') }}</span>
                <i class="i-mdi-chevron-down" aria-hidden="true" />
              </button>
              <span v-else class="rw-muted-dash">—</span>
            </td>

            <td>
              <span class="rw-status" :class="row.openBootFlag ? 'ok' : 'neutral'">
                <i :class="row.openBootFlag ? 'i-mdi-check-circle-outline' : 'i-mdi-minus-circle-outline'" aria-hidden="true" />
                <span>{{ t(row.openBootFlag ? 'tenant.list.bootRunning' : 'tenant.list.noTask') }}</span>
              </span>
            </td>

            <td>
              <button type="button" class="rw-link-btn" @click="openAction('detail', row)">
                <span>{{ accountTypeLabel(row) }}</span>
                <i class="i-mdi-chevron-right" aria-hidden="true" />
              </button>
            </td>

            <td>
              <span class="rw-pill">{{ t(`tenant.apiMode.${apiMode(row)}`) }}</span>
            </td>

            <td>
              <span class="rw-status" :class="isActive(row) ? 'ok' : 'danger'">
                <i :class="isActive(row) ? 'i-mdi-check-circle-outline' : 'i-mdi-close-circle-outline'" aria-hidden="true" />
                <span>{{ t(isActive(row) ? 'tenant.list.active' : 'tenant.list.inactive') }}</span>
              </span>
            </td>

            <!-- Clean 3-button row actions (Manage / Boot / Delete) -->
            <td>
              <div class="rw-row-actions">
                <button type="button" class="rw-btn rw-btn-sm rw-btn-pine" @click="openTenantWorkspace(row)">
                  {{ t('redwood.tenants.manage') }}
                </button>
                <button type="button" class="rw-btn rw-btn-sm" @click="openBootPage(row)">
                  <i class="i-mdi-play" aria-hidden="true" />
                  <span>{{ t('redwood.tenants.boot') }}</span>
                </button>
                <button type="button" class="rw-btn rw-btn-sm rw-btn-danger" @click="openDeleteConfirm(row)">
                  {{ t('tenant.actions.delete') }}
                </button>
              </div>
            </td>
          </tr>

          <tr v-if="!rows.length">
            <td colspan="9" class="rw-empty-cell">
              {{ loading ? t('tenant.list.loading') : t('tenant.list.empty') }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="rw-table-footer">
      <span class="rw-footer-hint">{{ t('redwood.tenants.footerHint') }}</span>
      <PagePagination
        :disabled="loading || !loaded"
        :current-page="page + 1"
        :page-size="size"
        :total="total"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="handlePageChange"
        @size-change="handleSizeChange"
      />
    </div>

    <!-- Paginated Extra Regions Drawer (Strict 5/page) -->
    <el-drawer
      v-model="extraDrawerOpen"
      :title="extraDrawerTenant ? t('redwood.tenants.extraDrawerTitle', { name: extraDrawerTenant.defName || extraDrawerTenant.tenancyName || '', count: extraDrawerSplit.extras.length }) : ''"
      size="440px"
      direction="rtl"
      append-to-body
    >
      <div class="rw-extra-drawer-body">
        <div v-if="extraDrawerTenant" class="rw-drawer-home-card">
          <div class="rw-drawer-home-meta">
            <span class="rw-home-tag">{{ t('redwood.homeBadge') }}</span>
            <code class="rw-mono">{{ extraDrawerTenant.region || '—' }}</code>
          </div>
          <button type="button" class="rw-btn rw-btn-sm rw-btn-pine" @click="handleDrawerEnterHome">
            {{ t('redwood.tenants.enterHome') }}
          </button>
        </div>

        <input
          v-model="extraQuery"
          type="search"
          class="rw-input rw-full-input"
          :placeholder="t('redwood.regionSearch')"
          :aria-label="t('redwood.regionSearch')"
        />

        <div v-if="extraRegionsLoading" class="rw-drawer-state">{{ t('redwood.regionLoading') }}</div>
        <div v-else-if="extraRegionsError" class="rw-drawer-state">{{ extraRegionsError }}</div>
        <div v-else-if="pagedExtraDrawerRegions.items.length" class="rw-extra-list">
          <button
            v-for="reg in pagedExtraDrawerRegions.items"
            :key="reg.id"
            type="button"
            class="rw-extra-item"
            @click="enterExtraRegion(reg)"
          >
            <code class="rw-mono">{{ reg.region || reg.id }}</code>
            <span class="rw-extra-enter">{{ t('redwood.tenants.enterRegion') }}</span>
          </button>
        </div>
        <div v-else class="rw-drawer-state">{{ t('redwood.extraRegionEmpty') }}</div>

        <div v-if="pagedExtraDrawerRegions.paginated" class="rw-extra-pager">
          <span>{{ t('redwood.pageInfo', { page: pagedExtraDrawerRegions.page, total: pagedExtraDrawerRegions.totalPages }) }} · {{ t('redwood.extraRegionPageHint', { size: REDWOOD_PAGE_SIZE }) }}</span>
          <div class="rw-pager-btns">
            <button type="button" class="rw-btn rw-btn-sm" :disabled="pagedExtraDrawerRegions.page <= 1" @click="handleExtraPrev">{{ t('redwood.prevPage') }}</button>
            <button type="button" class="rw-btn rw-btn-sm" :disabled="pagedExtraDrawerRegions.page >= pagedExtraDrawerRegions.totalPages" @click="handleExtraNext">{{ t('redwood.nextPage') }}</button>
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- Reuse Real Existing Tenant Dialogs -->
    <TenantOperationDialogs
      v-if="operationOpen"
      :tenant="selected"
      :action="action"
      :cloud-type="1"
      @close="closeAction"
      @changed="handleChanged"
    />
    <TenantResourceDialogs
      v-if="resourceOpen"
      :tenant="selected"
      :action="action"
      @close="closeAction"
      @changed="handleChanged"
    />

    <!-- Inline Name / Cost Editor Dialog -->
    <el-dialog
      :model-value="editOpen"
      :title="action === 'name' ? t('tenant.edit.nameTitle') : t('tenant.edit.costTitle')"
      width="420px"
      align-center
      append-to-body
      :close-on-click-modal="!saving"
      @close="closeAction"
    >
      <form class="rw-edit-form" @submit.prevent="saveInlineEdit">
        <label class="rw-field-label" for="rw-tenant-edit-input">
          {{ action === 'name' ? t('tenant.edit.name') : t('tenant.edit.cost') }}
        </label>
        <el-input id="rw-tenant-edit-input" v-model="editingValue" :disabled="saving" />
        <PageErrorNotice v-if="editError">{{ editError }}</PageErrorNotice>
      </form>
      <template #footer>
        <GhostBtn :disabled="saving" @click="closeAction">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="saving" @click="saveInlineEdit">{{ saving ? t('tenant.common.saving') : t('tenant.common.save') }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Delete Confirmation Modal -->
    <el-dialog
      v-model="deleteOpen"
      :title="t('tenant.actions.delete')"
      width="460px"
      align-center
      append-to-body
      destroy-on-close
    >
      <div v-if="deleteTarget" class="rw-delete-body">
        <div class="rw-danger-banner">
          <i class="i-mdi-alert-outline" aria-hidden="true" />
          <div>
            <strong>{{ t('redwood.tenantDetail.dangerCardTitle') }}</strong>
            <p>{{ t('tenant.delete.description') }}</p>
          </div>
        </div>
        <dl class="rw-kv-grid">
          <div><dt>ID</dt><dd class="rw-mono">#{{ deleteTarget.id }}</dd></div>
          <div><dt>{{ t('redwood.tenantDetail.alias') }}</dt><dd>{{ deleteTarget.defName || deleteTarget.tenancyName || '—' }}</dd></div>
          <div><dt>{{ t('redwood.tenantDetail.homeRegion') }}</dt><dd class="rw-mono">{{ deleteTarget.region || '—' }}</dd></div>
          <div><dt>{{ t('redwood.tenantDetail.accountType') }}</dt><dd>{{ accountTypeLabel(deleteTarget) }}</dd></div>
        </dl>
      </div>
      <template #footer>
        <GhostBtn :disabled="deleting" @click="deleteOpen = false">{{ t('tenant.delete.keep') }}</GhostBtn>
        <button type="button" class="rw-btn rw-btn-danger-solid" :disabled="deleting" @click="confirmDeleteTenant">
          {{ deleting ? t('tenant.common.saving') : t('tenant.actions.delete') }}
        </button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.rw-card {
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  overflow: hidden;
}
.rw-toolbar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 11px 16px;
  border-bottom: 1px solid var(--rw-border);
  background: var(--rw-banner);
}
.rw-search-form {
  position: relative;
  display: inline-flex;
  align-items: center;
}
.rw-search-ic {
  position: absolute;
  left: 9px;
  font-size: 16px;
  color: var(--rw-text-muted);
  pointer-events: none;
}
.rw-input {
  height: 32px;
  padding: 0 10px 0 30px;
  min-width: 240px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
}
.rw-full-input {
  width: 100%;
  padding-left: 10px;
}
.rw-input:focus {
  outline: 2px solid var(--rw-pine);
  outline-offset: -1px;
  border-color: var(--rw-pine);
}
.rw-toolbar-spacer {
  flex: 1;
}

.rw-scope-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-height: 32px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid color-mix(in srgb, var(--rw-pine, #0f766e) 32%, var(--rw-border));
  background: color-mix(in srgb, var(--rw-pine, #0f766e) 8%, var(--rw-surface));
  font-size: 12.5px;
  color: var(--rw-text);
}

.rw-scope-pill-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--rw-pine, #0f766e);
  flex-shrink: 0;
}

.rw-scope-pill-text {
  font-weight: 500;
  white-space: nowrap;
}

.rw-scope-pill-clear {
  border: 0;
  background: transparent;
  padding: 2px 4px;
  font: inherit;
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-pine, #0f766e);
  cursor: pointer;
  white-space: nowrap;
}

.rw-scope-pill-clear:hover,
.rw-scope-pill-clear:focus-visible {
  text-decoration: underline;
}

.rw-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 32px;
  padding: 0 11px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
}
.rw-btn:hover:not(:disabled) {
  background: var(--rw-surface-hover);
}
.rw-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.rw-btn-sm {
  height: 27px;
  padding: 0 9px;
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
}
.rw-btn-pine {
  background: var(--rw-pine);
  border-color: var(--rw-pine);
  color: var(--text-on-brand);
}
.rw-btn-pine:hover:not(:disabled) {
  background: var(--rw-pine-hover);
  border-color: var(--rw-pine-hover);
}
.rw-btn-danger {
  color: var(--rw-danger);
  border-color: var(--rw-border-strong);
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

.rw-error-pad {
  padding: 12px 16px 0;
}

.rw-table-wrap {
  flex: 1;
  min-height: 0;
  overflow: auto;
}
.rw-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  text-align: left;
  font-size: 13.5px;
}
.rw-table thead {
  position: sticky;
  top: 0;
  z-index: 2;
}
.rw-table th {
  padding: 9px 14px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 12.5px;
  font-weight: 700;
  border-bottom: 1px solid var(--rw-border);
  white-space: nowrap;
}
.rw-table tbody th {
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13.5px;
  font-weight: 600;
  border-bottom: 1px solid var(--rw-divider);
}
.rw-table td {
  padding: 10px 14px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-surface);
  vertical-align: middle;
  white-space: nowrap;
}
.rw-table tbody tr:hover th,
.rw-table tbody tr:hover td {
  background: var(--rw-surface-hover);
}

.rw-tenant-cell {
  display: flex;
  align-items: center;
  gap: 9px;
}
.rw-proxy-shield {
  width: 28px;
  height: 28px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
  display: grid;
  place-items: center;
  font-size: 15px;
  cursor: pointer;
  flex-shrink: 0;
}
.rw-proxy-shield.bound {
  color: var(--rw-ok);
  background: var(--rw-ok-bg);
  border-color: color-mix(in srgb, var(--rw-ok) 40%, transparent);
}
.rw-proxy-shield:hover {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
}
.rw-tenant-meta {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.rw-tenant-name-row {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.rw-inline-ic-btn {
  border: 0;
  padding: 2px;
  border-radius: 3px;
  background: transparent;
  color: var(--rw-text-muted);
  cursor: pointer;
  font-size: 13px;
}
.rw-inline-ic-btn:hover {
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-subtext-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-text-muted);
  font-size: 12px;
  cursor: pointer;
  margin-top: 2px;
}
.rw-subtext-btn:hover {
  color: var(--rw-pine);
}
.rw-subtext {
  display: block;
  font-size: 12px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.rw-mono {
  font-family: var(--mono);
  font-size: 12.5px;
}
.rw-link-btn {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-weight: 600;
  cursor: pointer;
}
.rw-link-btn:hover {
  text-decoration: underline;
}
.rw-inline-edit {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  padding: 1px 4px;
  margin: -1px -4px;
  border-radius: 3px;
  background: transparent;
  color: var(--rw-text);
  font-weight: 600;
  cursor: pointer;
}
.rw-inline-edit:hover {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}
.rw-edit-ic {
  font-size: 13px;
  opacity: 0.65;
}

.rw-region-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 3px 8px;
  border: 1px solid var(--rw-border);
  border-radius: 3px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12.5px;
  cursor: pointer;
}
.rw-region-chip:hover {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-home-tag {
  font-size: 10.5px;
  font-weight: 700;
  padding: 0 5px;
  border-radius: 2px;
  background: var(--rw-warn-bg);
  color: var(--rw-warn);
  border: 1px solid color-mix(in srgb, var(--rw-warn) 35%, transparent);
}
.rw-extra-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px 8px;
  border: 1px solid var(--rw-pine-border);
  border-radius: 3px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.rw-extra-btn:hover {
  background: var(--rw-pine);
  border-color: var(--rw-pine);
  color: #ffffff;
}
.rw-muted-dash {
  color: var(--rw-text-muted);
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
.rw-status.neutral {
  color: var(--rw-text-2);
  background: var(--rw-surface-subtle);
}
.rw-pill {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 600;
}
.rw-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.rw-empty-cell {
  text-align: center;
  padding: 36px 16px !important;
  color: var(--rw-text-muted);
}

.rw-table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 16px;
  border-top: 1px solid var(--rw-divider);
  background: var(--rw-surface);
}
.rw-footer-hint {
  font-size: 12.5px;
  color: var(--rw-text-muted);
}

/* Extra regions drawer */
.rw-extra-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rw-drawer-home-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
}
.rw-drawer-home-meta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}
.rw-extra-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rw-extra-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 9px 12px;
  border: 1px solid var(--rw-divider);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  cursor: pointer;
}
.rw-extra-item:hover {
  border-color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-extra-enter {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-pine);
}
.rw-extra-pager {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--rw-divider);
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pager-btns {
  display: inline-flex;
  gap: 6px;
}
.rw-drawer-state {
  padding: 20px 12px;
  text-align: center;
  font-size: 13px;
  color: var(--rw-text-muted);
}

.rw-edit-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.rw-field-label {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text-2);
}
.rw-delete-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.rw-danger-banner {
  display: flex;
  gap: 10px;
  padding: 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-danger);
  border-left: 4px solid var(--rw-danger);
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
}
.rw-danger-banner i {
  font-size: 20px;
  flex-shrink: 0;
}
.rw-danger-banner p {
  margin: 4px 0 0;
  font-size: 12.5px;
  color: var(--rw-text-2);
}
.rw-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 14px;
  margin: 0;
}
.rw-kv-grid dt {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-kv-grid dd {
  margin: 2px 0 0;
  font-size: 13px;
  font-weight: 600;
}
.is-spinning {
  animation: rw-spin 0.9s linear infinite;
}
@keyframes rw-spin {
  to { transform: rotate(360deg); }
}
</style>
