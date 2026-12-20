<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { isCancel } from 'axios'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PagePagination from '@/components/PagePagination.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { allowsInstanceAction } from '@/utils/tenantPermissions'
import {
  getInstances,
  instanceError,
  isInstanceTenantId,
  type InstanceRow,
} from '@/api/instances'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const InstanceOperationDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceOperationDialog.vue'),
)
const InstanceNetworkDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceNetworkDialog.vue'),
)
const InstanceReinstallDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceReinstallDialog.vue'),
)
const InstanceExportDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceExportDialog.vue'),
)

type Operation = 'start' | 'stop' | 'terminate' | 'remark' | 'name' | 'config' | 'volume' | 'vpu' | 'delete'
type SortKey = 'displayName' | 'state' | 'ocpus' | 'createTime'

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const pageSizes = [10, 20, 30, 50]
const rows = ref<InstanceRow[]>([])
const total = ref(0)
const loading = ref(false)
const loaded = ref(false)
const listError = ref<unknown>(null)

// Client-side refinements on current page
const query = ref('')
const statusFilter = ref<'ALL' | 'RUNNING' | 'STOPPED' | 'PROVISIONING'>('ALL')
const archFilter = ref<'ALL' | 'ARM' | 'AMD'>('ALL')
const sortKey = ref<SortKey>('createTime')
const sortDir = ref<'asc' | 'desc'>('desc')
const showAllNames = ref(false)
const selectedIds = ref<string[]>([])
const hiddenCols = ref<string[]>([])
const colPopOpen = ref(false)
const colWrapRef = ref<HTMLElement | null>(null)

// Dialogs
const selectedRow = ref<InstanceRow | null>(null)
const operation = ref<Operation | ''>('')
const operationDefaultPolling = ref(false)
const networkAction = ref<'ip' | 'ipv6' | ''>('')
const reinstallOpen = ref(false)
const exportOpen = ref(false)

let sequence = 0
let controller: AbortController | undefined
let disposed = false

const tenantId = computed(() => {
  const fromQuery = typeof route.query.tenantId === 'string' ? route.query.tenantId : ''
  return fromQuery || scope.effectiveTenantId || ''
})
const invalidFilter = computed(() => Boolean(tenantId.value) && !isInstanceTenantId(tenantId.value))
const pageIndex = computed(() => {
  const val = Number(route.query.page ?? 0)
  return Number.isSafeInteger(val) && val >= 0 && val <= 2147483646 ? val : 0
})
const size = computed(() => (pageSizes.includes(Number(route.query.size)) ? Number(route.query.size) : 10))
const hideAccountCol = computed(() => Boolean(scope.activeAccountId))

const showVolCol = computed(() => !hiddenCols.value.includes('vol'))
const showIpv6Col = computed(() => !hiddenCols.value.includes('ipv6'))
const showCreatedCol = computed(() => !hiddenCols.value.includes('created'))

function stateCode(row: InstanceRow): string {
  return (row.state || '').toUpperCase()
}

function archBucket(row: InstanceRow): 'ARM' | 'AMD' | 'OTHER' {
  const text = `${row.architecture} ${row.shape}`.toUpperCase()
  if (text.includes('ARM') || text.includes('AARCH') || text.includes('A1.')) return 'ARM'
  if (text.includes('AMD') || text.includes('X86') || text.includes('E2.') || text.includes('E3.') || text.includes('E4.')) return 'AMD'
  return 'OTHER'
}

const visibleRows = computed(() => {
  const q = query.value.trim().toLowerCase()
  const filtered = rows.value.filter(row => {
    if (statusFilter.value !== 'ALL' && stateCode(row) !== statusFilter.value) return false
    if (archFilter.value !== 'ALL' && archBucket(row) !== archFilter.value) return false
    if (q) {
      const hay = `${row.displayName} ${row.remark} ${row.publicIps} ${row.shape} ${row.tenancyName} ${row.userName} ${row.regionCode} ${row.regionName}`.toLowerCase()
      if (!hay.includes(q)) return false
    }
    return true
  })

  return [...filtered].sort((a, b) => {
    let cmp = 0
    if (sortKey.value === 'ocpus') {
      cmp = (a.ocpus ?? 0) - (b.ocpus ?? 0)
    } else if (sortKey.value === 'createTime') {
      cmp = String(a.createTime ?? '').localeCompare(String(b.createTime ?? ''))
    } else {
      cmp = String(a[sortKey.value] ?? '').localeCompare(String(b[sortKey.value] ?? ''))
    }
    return sortDir.value === 'asc' ? cmp : -cmp
  })
})

const allVisibleChecked = computed(() =>
  visibleRows.value.length > 0 && visibleRows.value.every(row => selectedIds.value.includes(row.id)),
)

const activeFilterChips = computed(() => {
  const chips: { key: 'status' | 'arch' | 'query'; label: string }[] = []
  if (statusFilter.value !== 'ALL') {
    chips.push({ key: 'status', label: `${t('redwood.instances.colState')}: ${stateLabel(statusFilter.value)}` })
  }
  if (archFilter.value !== 'ALL') {
    chips.push({ key: 'arch', label: `${archFilter.value}` })
  }
  if (query.value.trim()) {
    chips.push({ key: 'query', label: `"${query.value.trim()}"` })
  }
  return chips
})

const colSpan = computed(() =>
  6 + (hideAccountCol.value ? 0 : 1) + (showVolCol.value ? 1 : 0) + (showIpv6Col.value ? 1 : 0) + (showCreatedCol.value ? 1 : 0),
)

function stateLabel(code: string): string {
  const upper = code.toUpperCase()
  return ['RUNNING', 'STOPPED', 'STARTING', 'STOPPING', 'TERMINATING', 'TERMINATED', 'PROVISIONING'].includes(upper)
    ? t(`instances.states.${upper}`)
    : code || t('instances.states.UNKNOWN')
}

function stateBadgeClass(code: string): string {
  const upper = code.toUpperCase()
  if (upper === 'RUNNING') return 'ok'
  if (['PROVISIONING', 'STARTING', 'STOPPING'].includes(upper)) return 'warn'
  if (['TERMINATED', 'TERMINATING'].includes(upper)) return 'danger'
  return 'neutral'
}

function stateIconClass(code: string): string {
  const upper = code.toUpperCase()
  if (upper === 'RUNNING') return 'i-mdi-check-circle-outline'
  if (['PROVISIONING', 'STARTING', 'STOPPING'].includes(upper)) return 'i-mdi-clock-outline'
  if (['TERMINATED', 'TERMINATING'].includes(upper)) return 'i-mdi-close-circle-outline'
  return 'i-mdi-minus-circle-outline'
}

function accountMask(row: InstanceRow): string {
  const name = row.tenancyName || row.userName || ''
  if (!name) return t('instances.unnamed')
  if (showAllNames.value) return name
  return name.length > 2 ? `${name[0]}***${name.at(-1)}` : '***'
}

function createdAt(value: InstanceRow['createTime']): string {
  if (value == null || value === '') return '—'
  const parsed = new Date(typeof value === 'string' ? value.replace(' ', 'T') : value)
  return Number.isNaN(parsed.getTime())
    ? String(value)
    : new Intl.DateTimeFormat(locale.value, { year: 'numeric', month: '2-digit', day: '2-digit' }).format(parsed)
}

function sortIndicator(key: SortKey): string {
  if (sortKey.value !== key) return '⇅'
  return sortDir.value === 'asc' ? '↑' : '↓'
}

function toggleSort(key: SortKey) {
  if (sortKey.value === key) {
    sortDir.value = sortDir.value === 'asc' ? 'desc' : 'asc'
  } else {
    sortKey.value = key
    sortDir.value = 'asc'
  }
}

function setStatusFilter(val: 'ALL' | 'RUNNING' | 'STOPPED' | 'PROVISIONING') {
  statusFilter.value = val
}

function setArchFilter(val: 'ALL' | 'ARM' | 'AMD') {
  archFilter.value = val
}

function clearFilter(which: 'status' | 'arch' | 'query' | 'all') {
  if (which === 'status' || which === 'all') statusFilter.value = 'ALL'
  if (which === 'arch' || which === 'all') archFilter.value = 'ALL'
  if (which === 'query' || which === 'all') query.value = ''
}

function toggleColPopover() {
  colPopOpen.value = !colPopOpen.value
}

function toggleCol(col: string) {
  if (hiddenCols.value.includes(col)) {
    hiddenCols.value = hiddenCols.value.filter(c => c !== col)
  } else {
    hiddenCols.value = [...hiddenCols.value, col]
  }
}

function toggleAllCheck(event: Event) {
  const checked = (event.target as HTMLInputElement).checked
  if (checked) {
    selectedIds.value = visibleRows.value.map(r => r.id)
  } else {
    selectedIds.value = []
  }
}

function toggleRowCheck(id: string) {
  if (selectedIds.value.includes(id)) {
    selectedIds.value = selectedIds.value.filter(item => item !== id)
  } else {
    selectedIds.value = [...selectedIds.value, id]
  }
}

function clearSelection() {
  selectedIds.value = []
}

async function copySelectedIps() {
  const ips = rows.value
    .filter(r => selectedIds.value.includes(r.id) && r.publicIps)
    .map(r => r.publicIps)
  if (!ips.length) return
  try {
    await navigator.clipboard.writeText(ips.join('\n'))
    ElMessage.success(t('instances.copied'))
  } catch {
    ElMessage.error(t('instances.copyFailed'))
  }
}

function toggleNames() {
  showAllNames.value = !showAllNames.value
}

function openInstanceDetail(row: InstanceRow) {
  scope.cacheInstanceRow(row)
  void router.push({
    path: `/redwood/instance/${encodeURIComponent(row.id)}`,
    query: tenantId.value ? { tenantId: tenantId.value } : undefined,
  })
}

function openSsh(row: InstanceRow) {
  void router.push({ path: '/oci/terminal', query: { instanceId: row.id } })
}

function openTerminate(row: InstanceRow) {
  if (!allowsInstanceAction(row.permissionContext, 'terminate')) return
  selectedRow.value = row
  operationDefaultPolling.value = false
  operation.value = 'terminate'
}

function openQuickStart(row: InstanceRow, defaultPolling = false) {
  if (!allowsInstanceAction(row.permissionContext, 'start')) return
  selectedRow.value = row
  operationDefaultPolling.value = defaultPolling
  operation.value = 'start'
}

function firstResource(row: InstanceRow) {
  if (['TERMINATED', 'TERMINATING'].includes(stateCode(row))) return
  if (allowsInstanceAction(row.permissionContext, 'config')) return 'config'
  if (allowsInstanceAction(row.permissionContext, 'volume')) return 'volume'
}

function openQuickConfig(row: InstanceRow) {
  const action = firstResource(row)
  if (!action) return
  selectedRow.value = row
  operationDefaultPolling.value = false
  operation.value = action
}

function openCreateBoot() {
  void router.push({
    path: '/tenants/bootPage',
    query: tenantId.value ? { tenantId: tenantId.value, cloudType: '1' } : { cloudType: '1' },
  })
}

function openExport() {
  exportOpen.value = true
}

function closeDialogs() {
  operation.value = ''
  operationDefaultPolling.value = false
  networkAction.value = ''
  reinstallOpen.value = false
  exportOpen.value = false
  selectedRow.value = null
}

async function loadRows() {
  const current = ++sequence
  controller?.abort()
  controller = new AbortController()
  listError.value = null
  if (invalidFilter.value) {
    rows.value = []
    total.value = 0
    loading.value = false
    return
  }
  loading.value = true
  try {
    const res = await getInstances(pageIndex.value, size.value, tenantId.value, controller.signal)
    if (disposed || current !== sequence) return
    rows.value = res.rows
    for (const item of res.rows) scope.cacheInstanceRow(item)
    total.value = res.total
    loaded.value = true
    selectedIds.value = []
  } catch (cause) {
    if (!disposed && current === sequence && !isCancel(cause)) {
      listError.value = cause
    }
  } finally {
    if (!disposed && current === sequence) loading.value = false
  }
}

function changePage(nextPage: number) {
  if (loading.value || nextPage - 1 === pageIndex.value) return
  void router.push({
    path: route.path,
    query: { ...route.query, page: String(nextPage - 1), size: String(size.value), tenantId: tenantId.value || undefined },
  })
}

function changeSize(nextSize: number) {
  if (loading.value || nextSize === size.value) return
  void router.push({
    path: route.path,
    query: { ...route.query, page: '0', size: String(nextSize), tenantId: tenantId.value || undefined },
  })
}

function handleOutsideClick(event: MouseEvent) {
  if (colPopOpen.value && !colWrapRef.value?.contains(event.target as Node)) {
    colPopOpen.value = false
  }
}

watch(
  tenantId,
  () => {
    query.value = ''
    statusFilter.value = 'ALL'
    archFilter.value = 'ALL'
  },
)

watch(
  () => `${route.path}|${tenantId.value}|${pageIndex.value}|${size.value}`,
  () => {
    void loadRows()
  },
  { immediate: true },
)

onMounted(() => {
  document.addEventListener('click', handleOutsideClick)
})

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  document.removeEventListener('click', handleOutsideClick)
})
</script>

<template>
  <section class="rw-card rw-inst-view">
    <div class="rw-toolbar" role="toolbar" :aria-label="t('nav.instances')">
      <div class="rw-search-box">
        <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
        <input
          v-model="query"
          type="search"
          class="rw-input"
          :placeholder="t('redwood.instances.searchPlaceholder')"
          :aria-label="t('redwood.instances.searchPlaceholder')"
        />
      </div>

      <div class="rw-chip-group" role="group" :aria-label="t('redwood.instances.colState')">
        <button type="button" :aria-pressed="statusFilter === 'ALL'" @click="setStatusFilter('ALL')">{{ t('redwood.instances.statusAll') }}</button>
        <button type="button" :aria-pressed="statusFilter === 'RUNNING'" @click="setStatusFilter('RUNNING')">{{ t('instances.states.RUNNING') }}</button>
        <button type="button" :aria-pressed="statusFilter === 'STOPPED'" @click="setStatusFilter('STOPPED')">{{ t('instances.states.STOPPED') }}</button>
        <button type="button" :aria-pressed="statusFilter === 'PROVISIONING'" @click="setStatusFilter('PROVISIONING')">{{ t('instances.states.PROVISIONING') }}</button>
      </div>

      <div class="rw-chip-group" role="group" aria-label="Architecture">
        <button type="button" :aria-pressed="archFilter === 'ALL'" @click="setArchFilter('ALL')">{{ t('redwood.instances.archAll') }}</button>
        <button type="button" :aria-pressed="archFilter === 'ARM'" @click="setArchFilter('ARM')">ARM</button>
        <button type="button" :aria-pressed="archFilter === 'AMD'" @click="setArchFilter('AMD')">AMD</button>
      </div>

      <div class="rw-toolbar-spacer" />

      <div ref="colWrapRef" class="rw-col-wrap">
        <button type="button" class="rw-btn" :aria-expanded="colPopOpen" @click.stop="toggleColPopover">
          <i class="i-mdi-view-column-outline" aria-hidden="true" />
          <span>{{ t('redwood.instances.columnsBtn') }}</span>
        </button>
        <div v-if="colPopOpen" class="rw-col-pop" @click.stop>
          <div class="rw-col-pop-title">{{ t('redwood.instances.columnsTitle') }}</div>
          <label class="rw-col-opt">
            <input type="checkbox" class="rw-check" :checked="showVolCol" @change="toggleCol('vol')" />
            <span>{{ t('redwood.instances.colVolume') }}</span>
          </label>
          <label class="rw-col-opt">
            <input type="checkbox" class="rw-check" :checked="showIpv6Col" @change="toggleCol('ipv6')" />
            <span>{{ t('redwood.instances.colIpv6') }}</span>
          </label>
          <label class="rw-col-opt">
            <input type="checkbox" class="rw-check" :checked="showCreatedCol" @change="toggleCol('created')" />
            <span>{{ t('redwood.instances.colCreated') }}</span>
          </label>
        </div>
      </div>

      <button
        v-if="!hideAccountCol"
        type="button"
        class="rw-btn"
        :aria-pressed="showAllNames"
        :title="t(showAllNames ? 'instances.hideNames' : 'instances.showNames')"
        @click="toggleNames"
      >
        <i :class="showAllNames ? 'i-mdi-eye-outline' : 'i-mdi-eye-off-outline'" aria-hidden="true" />
      </button>

      <button type="button" class="rw-btn" @click="openExport">
        <i class="i-mdi-tray-arrow-down" aria-hidden="true" />
        <span>{{ t('redwood.instances.exportBtn') }}</span>
      </button>

      <button type="button" class="rw-btn" :disabled="loading" @click="loadRows">
        <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
        <span>{{ t('instances.refresh') }}</span>
      </button>

      <button type="button" class="rw-btn rw-btn-primary" @click="openCreateBoot">
        <i class="i-mdi-plus" aria-hidden="true" />
        <span>{{ t('redwood.instances.createBoot') }}</span>
      </button>
    </div>

    <!-- Removable Active Filter Chips -->
    <div v-if="activeFilterChips.length" class="rw-filter-chips">
      <span class="rw-chips-label">{{ t('redwood.instances.activeFilters') }}</span>
      <span v-for="chip in activeFilterChips" :key="chip.key" class="rw-filter-chip">
        <span>{{ chip.label }}</span>
        <button type="button" :aria-label="chip.label" @click="clearFilter(chip.key)">×</button>
      </span>
      <button type="button" class="rw-link-btn rw-clear-all" @click="clearFilter('all')">{{ t('redwood.instances.clearAll') }}</button>
    </div>

    <!-- Contextual Batch Bar -->
    <div v-if="selectedIds.length" class="rw-batch-bar">
      <strong>{{ t('redwood.instances.selectedCount', { count: selectedIds.length }) }}</strong>
      <span class="rw-sep" />
      <button type="button" class="rw-btn rw-btn-sm" @click="copySelectedIps">
        <i class="i-mdi-content-copy" aria-hidden="true" />
        <span>{{ t('redwood.instances.copySelectedIps') }}</span>
      </button>
      <div class="rw-toolbar-spacer" />
      <button type="button" class="rw-link-btn" @click="clearSelection">{{ t('redwood.instances.clearSelection') }}</button>
    </div>

    <div v-if="listError" class="rw-error-pad">
      <PageErrorNotice>
        <p>{{ instanceError(listError) }}</p>
        <GhostBtn @click="loadRows">{{ t('tenant.common.retry') }}</GhostBtn>
      </PageErrorNotice>
    </div>

    <div class="rw-table-wrap" v-loading="loading" :element-loading-text="t('instances.loading')">
      <table class="rw-table">
        <thead>
          <tr>
            <th scope="col" style="width:36px;padding-right:4px;">
              <input type="checkbox" class="rw-check" :checked="allVisibleChecked" @change="toggleAllCheck" />
            </th>
            <th scope="col">
              <button type="button" class="rw-th-sort" @click="toggleSort('displayName')">
                <span>{{ t('redwood.instances.colInstance') }}</span>
                <span class="rw-sort-arrow">{{ sortIndicator('displayName') }}</span>
              </button>
            </th>
            <th v-if="!hideAccountCol" scope="col">{{ t('redwood.instances.colAccount') }}</th>
            <th scope="col">
              <button type="button" class="rw-th-sort" @click="toggleSort('state')">
                <span>{{ t('redwood.instances.colState') }}</span>
                <span class="rw-sort-arrow">{{ sortIndicator('state') }}</span>
              </button>
            </th>
            <th scope="col">
              <button type="button" class="rw-th-sort" @click="toggleSort('ocpus')">
                <span>{{ t('redwood.instances.colShape') }}</span>
                <span class="rw-sort-arrow">{{ sortIndicator('ocpus') }}</span>
              </button>
            </th>
            <th v-if="showVolCol" scope="col">{{ t('redwood.instances.colVolume') }}</th>
            <th scope="col">{{ t('redwood.instances.colIpv4') }}</th>
            <th v-if="showIpv6Col" scope="col">{{ t('redwood.instances.colIpv6') }}</th>
            <th v-if="showCreatedCol" scope="col">
              <button type="button" class="rw-th-sort" @click="toggleSort('createTime')">
                <span>{{ t('redwood.instances.colCreated') }}</span>
                <span class="rw-sort-arrow">{{ sortIndicator('createTime') }}</span>
              </button>
            </th>
            <th scope="col">{{ t('redwood.instances.colActions') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in visibleRows" :key="row.id">
            <td style="padding-right:4px;">
              <input
                type="checkbox"
                class="rw-check"
                :checked="selectedIds.includes(row.id)"
                @change="toggleRowCheck(row.id)"
              />
            </td>
            <th scope="row">
              <button type="button" class="rw-link-btn" @click="openInstanceDetail(row)">
                {{ row.displayName || t('instances.unnamed') }}
              </button>
              <span class="rw-subtext">{{ row.remark && row.remark !== '未设置' ? row.remark : t('instances.noRemark') }}</span>
            </th>

            <td v-if="!hideAccountCol">
              <span class="rw-acc-chip">
                <span>{{ accountMask(row) }}</span>
                <code v-if="row.regionCode" class="rw-mono">{{ row.regionCode }}</code>
              </span>
            </td>

            <td>
              <span class="rw-status" :class="stateBadgeClass(row.state)">
                <i :class="stateIconClass(row.state)" aria-hidden="true" />
                <span>{{ stateLabel(row.state) }}</span>
              </span>
            </td>

            <td>
              <span class="rw-mono">{{ row.ocpus ?? '—' }}C / {{ row.memoryInGBs ?? '—' }}GB</span>
              <span class="rw-subtext rw-mono">{{ row.shape || '—' }}</span>
            </td>

            <td v-if="showVolCol" class="rw-mono">
              {{ row.bootVolumeSizeInGBs != null ? `${row.bootVolumeSizeInGBs} GB` : '—' }}
              <span v-if="row.vpusPerGB != null" class="rw-subtext">{{ row.vpusPerGB }} VPU</span>
            </td>

            <td class="rw-nowrap">
              <RedwoodCopyValue v-if="row.publicIps" :value="row.publicIps" compact :head-chars="20" :tail-chars="8" />
              <span v-else class="rw-muted">—</span>
            </td>

            <td v-if="showIpv6Col" class="rw-nowrap">
              <RedwoodCopyValue v-if="row.ipv6Addresses" :value="row.ipv6Addresses" compact :head-chars="10" :tail-chars="8" />
              <span v-else class="rw-muted">—</span>
            </td>

            <td v-if="showCreatedCol" class="rw-mono rw-muted">
              {{ createdAt(row.createTime) }}
            </td>

            <td>
              <div class="rw-row-actions">
                <button type="button" class="rw-btn rw-btn-sm rw-btn-pine" @click="openInstanceDetail(row)">
                  {{ t('redwood.instances.detail') }}
                </button>
                <button
                  v-if="stateCode(row) === 'STOPPED' && allowsInstanceAction(row.permissionContext, 'start')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  title="立即启动或加入后台轮询启动"
                  @click="openQuickStart(row)"
                >
                  {{ t('instances.start') }}
                </button>
                <button
                  v-if="firstResource(row)"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  :title="t('instanceOperations.titles.resources')"
                  @click="openQuickConfig(row)"
                >
                  {{ t('instances.configure') }}
                </button>
                <button
                  v-if="allowsInstanceAction(row.permissionContext, 'ssh')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  @click="openSsh(row)"
                >
                  SSH
                </button>
                <button
                  v-if="allowsInstanceAction(row.permissionContext, 'terminate')"
                  type="button"
                  class="rw-btn rw-btn-sm rw-btn-danger"
                  :disabled="stateCode(row) === 'TERMINATED' || stateCode(row) === 'TERMINATING'"
                  @click="openTerminate(row)"
                >
                  {{ t('instances.terminate') }}
                </button>
              </div>
            </td>
          </tr>

          <tr v-if="!visibleRows.length">
            <td :colspan="colSpan" class="rw-empty-cell">
              {{ loading ? t('instances.loading') : rows.length ? t('redwood.instances.emptyFiltered') : t('instances.empty') }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="rw-table-footer">
      <span class="rw-footer-count">{{ t('redwood.tenants.totalRecords', { count: total }) }}</span>
      <PagePagination
        :disabled="loading || invalidFilter || !loaded"
        :current-page="pageIndex + 1"
        :page-size="size"
        :total="total"
        :page-sizes="pageSizes"
        @current-change="changePage"
        @size-change="changeSize"
      />
    </div>

    <!-- Reuse Real Existing Instance Dialogs -->
    <InstanceOperationDialog
      v-if="selectedRow && operation"
      :key="`${selectedRow.id}-${operation}-${operationDefaultPolling}`"
      :row="selectedRow"
      :action="operation"
      resource-tabs
      :default-polling="operationDefaultPolling"
      @close="closeDialogs"
      @changed="loadRows"
    />
    <InstanceNetworkDialog
      v-if="selectedRow && networkAction"
      :key="`${selectedRow.id}-${networkAction}`"
      :row="selectedRow"
      :action="networkAction"
      @close="closeDialogs"
      @changed="loadRows"
    />
    <InstanceReinstallDialog
      v-if="selectedRow && reinstallOpen"
      :key="selectedRow.id"
      :row="selectedRow"
      @close="closeDialogs"
      @changed="loadRows"
    />
    <InstanceExportDialog v-if="exportOpen" @close="closeDialogs" />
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
.rw-search-box {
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
  min-width: 220px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
}
.rw-input:focus {
  outline: 2px solid var(--rw-pine);
  outline-offset: -1px;
  border-color: var(--rw-pine);
}
.rw-chip-group {
  display: inline-flex;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  overflow: hidden;
}
.rw-chip-group button {
  height: 30px;
  padding: 0 10px;
  border: 0;
  border-right: 1px solid var(--rw-border);
  background: var(--rw-surface);
  color: var(--rw-text-2);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
}
.rw-chip-group button:last-child {
  border-right: 0;
}
.rw-chip-group button:hover {
  background: var(--rw-surface-hover);
}
.rw-chip-group button[aria-pressed='true'] {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-weight: 700;
}
.rw-toolbar-spacer {
  flex: 1;
}

.rw-col-wrap {
  position: relative;
}
.rw-col-pop {
  position: absolute;
  inset: calc(100% + 6px) 0 auto auto;
  z-index: 65;
  width: 196px;
  padding: 8px 10px;
  background: var(--rw-surface);
  border: 1px solid var(--rw-border-strong);
  border-radius: 6px;
  box-shadow: var(--rw-shadow-pop);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rw-col-pop-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--rw-text-muted);
  padding-bottom: 4px;
  border-bottom: 1px solid var(--rw-divider);
}
.rw-col-opt {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  cursor: pointer;
  padding: 2px 0;
}

.rw-filter-chips {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  padding: 7px 16px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-divider);
  font-size: 12px;
}
.rw-chips-label {
  color: var(--rw-text-muted);
  font-weight: 600;
}
.rw-filter-chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 7px;
  border-radius: 3px;
  border: 1px solid var(--rw-pine-border);
  background: var(--rw-surface);
  color: var(--rw-text);
}
.rw-filter-chip button {
  border: 0;
  background: transparent;
  color: var(--rw-text-muted);
  cursor: pointer;
  padding: 0 2px;
}
.rw-filter-chip button:hover {
  color: var(--rw-danger);
}
.rw-clear-all {
  font-size: 12px;
  margin-left: 4px;
}

.rw-batch-bar {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  padding: 8px 16px;
  background: var(--rw-pine-bg);
  border-bottom: 1px solid var(--rw-pine-border);
  font-size: 13px;
}
.rw-sep {
  width: 0;
  height: 18px;
  border-left: 1px solid var(--rw-pine-border);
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
.rw-th-sort {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  padding: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
}
.rw-th-sort:hover {
  color: var(--rw-pine);
}
.rw-sort-arrow {
  opacity: 0.7;
  font-size: 11px;
}
.rw-check {
  width: 15px;
  height: 15px;
  accent-color: var(--rw-pine);
  cursor: pointer;
}
.rw-link-btn {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-weight: 600;
  cursor: pointer;
  text-align: left;
}
.rw-link-btn:hover {
  text-decoration: underline;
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
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-acc-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 7px;
  border-radius: 3px;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface-subtle);
  font-size: 12px;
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
.rw-status.ok { color: var(--rw-ok); background: var(--rw-ok-bg); }
.rw-status.warn { color: var(--rw-warn); background: var(--rw-warn-bg); }
.rw-status.danger { color: var(--rw-danger); background: var(--rw-danger-bg); }
.rw-status.neutral { color: var(--rw-text-2); background: var(--rw-surface-subtle); }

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
.rw-btn:hover:not(:disabled) { background: var(--rw-surface-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 27px; padding: 0 9px; font-size: 12.5px; }
.rw-btn-primary { background: var(--brand-solid); border-color: var(--brand-solid); color: var(--text-on-solid); }
.rw-btn-primary:hover:not(:disabled) { background: var(--brand-solid-hover); border-color: var(--brand-solid-hover); color: var(--text-on-solid); }
.rw-btn-pine { background: var(--rw-pine); border-color: var(--rw-pine); color: #ffffff; }
.rw-btn-pine:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #ffffff; }
.rw-btn-danger { color: var(--rw-danger); }
.rw-btn-danger:hover:not(:disabled) { background: var(--rw-danger-bg); border-color: var(--rw-danger); }
.rw-row-actions { display: inline-flex; align-items: center; gap: 6px; }
.rw-nowrap { white-space: nowrap; }
.rw-empty-cell { text-align: center; padding: 36px 16px !important; color: var(--rw-text-muted); }

.rw-table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 16px;
  border-top: 1px solid var(--rw-divider);
}
.rw-footer-count {
  font-size: 12.5px;
  color: var(--rw-text-muted);
}
.is-spinning { animation: rw-spin 0.9s linear infinite; }
@keyframes rw-spin { to { transform: rotate(360deg); } }
</style>
