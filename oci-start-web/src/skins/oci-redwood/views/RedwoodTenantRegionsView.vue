<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { isAxiosError, isCancel } from 'axios'
import { tenantGet, type TenantRow } from '@/api/tenant'
import { hasTenantPermission, type TenantPermission } from '@/utils/tenantPermissions'
import { resolveOciRegionCode } from '@/utils/cloudConsoleLinks'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PagePagination from '@/components/PagePagination.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const TenantRegionSecurityDialog = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantRegionSecurityDialog.vue'),
)
const TenantRegionVolumesDialog = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantRegionVolumesDialog.vue'),
)
const TenantRegionMysqlDialog = defineAsyncComponent(
  () => import('@/views/tenants/components/TenantRegionMysqlDialog.vue'),
)

type FilterMode = 'ALL' | 'HOME' | 'SYNCED' | 'BOOTING'

const { t, locale } = useI18n()
const isEn = computed(() => locale.value.startsWith('en'))
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const rows = ref<TenantRow[]>([])
const loading = ref(false)
const loaded = ref(false)
const error = ref('')
const keyword = ref('')
const filterMode = ref<FilterMode>('ALL')
const page = ref(1)
const pageSize = ref(20)

const selected = ref<TenantRow | null>(null)
const action = ref<'' | 'volumes' | 'security' | 'mysql'>('')
const syncTenant = ref<TenantRow | null>(null)
const syncState = ref<'idle' | 'running' | 'success' | 'error'>('idle')
const syncMessage = ref('')

let listController: AbortController | undefined
let syncController: AbortController | undefined
let listRequest = 0
let syncRequest = 0
let disposed = false

const tenantId = computed(() => {
  const fromQuery = String(route.query.tenantId || '')
  if (/^[1-9]\d*$/.test(fromQuery)) return fromQuery
  return scope.activeAccountId || ''
})

function extractError(cause: unknown): string {
  if (isAxiosError(cause)) return cause.response?.data?.message || t('tenantRegions.common.requestFailed')
  const val = cause as { message?: string; msg?: string }
  return val?.message || val?.msg || t('tenantRegions.common.requestFailed')
}

function resolveMessage(value: string): string {
  return value.startsWith('tenantRegions.') ? t(value) : value
}

function formatCreatedAt(row: TenantRow): string {
  const value = row.createdAtStr || row.createdAt
  if (!value) return '—'
  const d = Array.isArray(value)
    ? new Date(value[0], value[1] - 1, value[2], value[3] || 0, value[4] || 0, value[5] || 0)
    : new Date(String(value).replace(' ', 'T'))
  return Number.isNaN(d.getTime())
    ? String(value)
    : d.toLocaleString(locale.value, { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })
}

function canRow(row: TenantRow, permission: TenantPermission): boolean {
  return hasTenantPermission(row, permission)
}

const filteredRows = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return rows.value.filter(row => {
    if (filterMode.value === 'HOME' && !row.isHomeRegion) return false
    if (filterMode.value === 'SYNCED' && !row.apiSynced) return false
    if (filterMode.value === 'BOOTING' && !row.openBootFlag) return false
    if (!q) return true
    const code = resolveOciRegionCode(row)
    return `${row.region} ${row.regionEn} ${code} ${row.defName} ${row.tenancyName}`.toLowerCase().includes(q)
  })
})

const visibleRows = computed(() =>
  filteredRows.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value),
)

const summaryStats = computed(() => {
  let totalInstances = 0
  let runningInstances = 0
  let totalOcpus = 0
  let totalMemoryGb = 0
  let totalBootVolumeGb = 0
  let totalMysql = 0
  let runningBootTasks = 0
  for (const row of rows.value) {
    totalInstances += Number(row.instanceCount || 0)
    runningInstances += Number(row.runningInstanceCount || 0)
    totalOcpus += Number(row.totalOcpus || 0)
    totalMemoryGb += Number(row.totalMemoryGb || 0)
    totalBootVolumeGb += Number(row.totalBootVolumeGb || 0)
    totalMysql += Number(row.mysqlCount || 0)
    runningBootTasks += Number(row.runningBootTaskCount || 0)
  }
  return {
    regionCount: rows.value.length,
    totalInstances,
    runningInstances,
    totalOcpus,
    totalMemoryGb,
    totalBootVolumeGb,
    totalMysql,
    runningBootTasks,
  }
})

function setFilterMode(mode: FilterMode) {
  filterMode.value = mode
  page.value = 1
}

async function load() {
  const req = ++listRequest
  listController?.abort()
  error.value = ''
  if (!tenantId.value) {
    rows.value = []
    loading.value = false
    loaded.value = false
    error.value = t('tenantRegions.list.missingTenant')
    return
  }
  const active = new AbortController()
  listController = active
  loading.value = true
  try {
    const result = await tenantGet<Record<string, any>[]>(
      '/tenants/regionList/json',
      { tenantId: tenantId.value },
      { signal: active.signal },
    )
    if (disposed || req !== listRequest) return
    if (!Array.isArray(result)) throw new Error(t('tenantRegions.list.invalidResponse'))
    rows.value = result.map(item => {
      const id = String(item.idStr || item.id || '')
      return { ...item, id } as TenantRow
    })
    loaded.value = true
    page.value = Math.min(page.value, Math.max(1, Math.ceil(filteredRows.value.length / pageSize.value)))
  } catch (cause) {
    if (!disposed && req === listRequest && !isCancel(cause)) error.value = extractError(cause)
  } finally {
    if (!disposed && req === listRequest) loading.value = false
  }
}

function openInstances(row: TenantRow) {
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, row.id)
  } else {
    void scope.syncFromRouteTenantId(row.id)
  }
  void router.push({ path: '/oci/list', query: { tenantId: row.id, cloudType: '1' } })
}

function openBoot(row: TenantRow) {
  void router.push({
    path: '/tenants/bootPage',
    query: { tenantId: scope.activeAccountId || tenantId.value, regionId: row.id, cloudType: '1' },
  })
}

function openNetwork(row: TenantRow) {
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, row.id)
  } else {
    void scope.syncFromRouteTenantId(row.id)
  }
  void router.push({ path: '/redwood/network', query: { tenantId: row.id, cloudType: '1' } })
}

function openBlockStorage(row: TenantRow) {
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, row.id)
  } else {
    void scope.syncFromRouteTenantId(row.id)
  }
  void router.push({ path: '/redwood/block-storage', query: { tenantId: row.id, cloudType: '1' } })
}

function openContainerRegistry(row: TenantRow) {
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, row.id)
  } else {
    void scope.syncFromRouteTenantId(row.id)
  }
  void router.push({ path: '/redwood/container-registry', query: { tenantId: row.id, cloudType: '1' } })
}

function openScopedPath(row: TenantRow, path: string) {
  const validParent =
    scope.activeAccountId && scope.accounts.some(item => item.id === scope.activeAccountId)
      ? scope.activeAccountId
      : ''
  if (validParent) {
    scope.selectAccount(validParent, row.id)
  } else {
    void scope.syncFromRouteTenantId(row.id)
  }
  void router.push({ path, query: { tenantId: row.id, cloudType: '1' } })
}

function handleRowCommand(row: TenantRow, cmd: string) {
  if (cmd === 'instances') openInstances(row)
  else if (cmd === 'boot') openBoot(row)
  else if (cmd === 'volumes') openDialog('volumes', row)
  else if (cmd === 'blockStorage') openBlockStorage(row)
  else if (cmd === 'containerRegistry') openContainerRegistry(row)
  else if (cmd === 'nlb') openScopedPath(row, '/redwood/nlb')
  else if (cmd === 'monitoring') openScopedPath(row, '/redwood/monitoring')
  else if (cmd === 'security') openDialog('security', row)
  else if (cmd === 'mysql') openDialog('mysql', row)
  else if (cmd === 'network') openNetwork(row)
  else if (cmd === 'sync') void startSync(row)
}

function openDialog(kind: 'volumes' | 'security' | 'mysql', row: TenantRow) {
  selected.value = row
  action.value = kind
}

function closeDialog() {
  action.value = ''
  selected.value = null
}

async function startSync(row: TenantRow) {
  if (syncState.value === 'running') return
  syncTenant.value = row
  syncState.value = 'running'
  syncMessage.value = 'tenantRegions.sync.progress'
  const req = ++syncRequest
  syncController?.abort()
  const active = new AbortController()
  syncController = active
  try {
    const res = await tenantGet<{ status: string; message?: string }>(
      '/tenants/syncOci',
      { tenantId: row.id },
      { signal: active.signal, timeout: 180000 },
    )
    if (disposed || req !== syncRequest) return
    if (res?.status !== 'success') throw new Error(res?.message || t('tenantRegions.sync.invalidResponse'))
    syncState.value = 'success'
    syncMessage.value = 'tenantRegions.sync.success'
    await load()
  } catch (cause) {
    if (disposed || req !== syncRequest || isCancel(cause)) return
    syncState.value = 'error'
    syncMessage.value = (cause as { code?: string }).code === 'ECONNABORTED'
      ? 'tenantRegions.sync.timeout'
      : extractError(cause)
  }
}

function closeSync() {
  if (syncState.value === 'running') return
  syncTenant.value = null
  syncState.value = 'idle'
}

function handlePageChange(next: number) {
  page.value = next
}

function handleSizeChange(next: number) {
  pageSize.value = next
  page.value = 1
}

watch(tenantId, () => {
  page.value = 1
  void load()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  listController?.abort()
  syncController?.abort()
})
</script>

<template>
  <section class="rw-card rw-tr-view">
    <div class="rw-toolbar" role="toolbar" :aria-label="t('redwood.nav.tenantWorkspace')">
      <div class="rw-search-box">
        <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
        <input
          v-model="keyword"
          type="search"
          class="rw-input"
          :placeholder="t('redwood.tenantRegions.searchPlaceholder')"
          :aria-label="t('redwood.tenantRegions.searchPlaceholder')"
        />
      </div>

      <div class="rw-chip-group" role="group">
        <button type="button" :aria-pressed="filterMode === 'ALL'" @click="setFilterMode('ALL')">
          {{ t('redwood.tenantRegions.filterAll') }}
        </button>
        <button type="button" :aria-pressed="filterMode === 'HOME'" @click="setFilterMode('HOME')">
          {{ t('redwood.tenantRegions.filterHome') }}
        </button>
        <button type="button" :aria-pressed="filterMode === 'SYNCED'" @click="setFilterMode('SYNCED')">
          {{ t('redwood.tenantRegions.filterSynced') }}
        </button>
        <button type="button" :aria-pressed="filterMode === 'BOOTING'" @click="setFilterMode('BOOTING')">
          {{ t('redwood.tenantRegions.filterBooting') }}
        </button>
      </div>

      <div class="rw-toolbar-spacer" />

      <button type="button" class="rw-btn" :disabled="loading || !tenantId" @click="load">
        <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
        <span>{{ t('tenantRegions.list.refresh') }}</span>
      </button>
    </div>

    <div v-if="error" class="rw-error-pad">
      <PageErrorNotice>
        <p>{{ error }}</p>
        <GhostBtn v-if="tenantId" :disabled="loading" @click="load">{{ t('tenantRegions.common.retry') }}</GhostBtn>
      </PageErrorNotice>
    </div>

    <div v-if="rows.length" class="rw-summary-strip">
      <div class="rw-summary-item">
        <span class="rw-summary-k">{{ isEn ? 'Regions' : '订阅区域' }}</span>
        <strong class="rw-summary-v rw-mono">{{ summaryStats.regionCount }}</strong>
      </div>
      <span class="rw-summary-div" aria-hidden="true" />
      <div class="rw-summary-item">
        <span class="rw-summary-k">{{ isEn ? 'Instances' : '计算实例' }}</span>
        <strong class="rw-summary-v rw-mono">
          {{ summaryStats.totalInstances }}
          <span v-if="summaryStats.runningInstances > 0" class="rw-summary-ok">({{ isEn ? `${summaryStats.runningInstances} running` : `${summaryStats.runningInstances} 运行中` }})</span>
        </strong>
      </div>
      <span class="rw-summary-div" aria-hidden="true" />
      <div class="rw-summary-item">
        <span class="rw-summary-k">{{ isEn ? 'Compute' : '总算力' }}</span>
        <strong class="rw-summary-v rw-mono">{{ summaryStats.totalOcpus }} OCPU · {{ summaryStats.totalMemoryGb }} GB</strong>
      </div>
      <span class="rw-summary-div" aria-hidden="true" />
      <div class="rw-summary-item">
        <span class="rw-summary-k">{{ isEn ? 'Boot Volumes' : '引导卷总量' }}</span>
        <strong class="rw-summary-v rw-mono">{{ summaryStats.totalBootVolumeGb }} GB</strong>
      </div>
      <span class="rw-summary-div" aria-hidden="true" />
      <div class="rw-summary-item">
        <span class="rw-summary-k">MySQL</span>
        <strong class="rw-summary-v rw-mono">{{ summaryStats.totalMysql }}</strong>
      </div>
    </div>

    <div class="rw-table-wrap" v-loading="loading" :element-loading-text="t('tenantRegions.list.loading')">
      <table class="rw-table">
        <thead>
          <tr>
            <th scope="col">{{ t('redwood.tenantRegions.colRegion') }}</th>
            <th scope="col">{{ isEn ? 'Instances' : '计算实例' }}</th>
            <th scope="col">{{ isEn ? 'Compute & Storage' : '算力与引导卷' }}</th>
            <th scope="col">{{ isEn ? 'Database' : '数据库' }}</th>
            <th scope="col">{{ isEn ? 'Boot Tasks' : '开机任务' }}</th>
            <th scope="col">{{ isEn ? 'Sync & Added' : '同步状态' }}</th>
            <th scope="col" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in visibleRows" :key="row.id">
            <th scope="row">
              <div class="rw-region-cell">
                <div class="rw-region-line">
                  <button type="button" class="rw-region-link" @click="openInstances(row)">
                    {{ row.region || row.regionEn || '—' }}
                  </button>
                  <span v-if="row.isHomeRegion" class="rw-home-pill">{{ t('redwood.homeBadge') }}</span>
                  <span v-if="row.supportAI === 1" class="rw-ai-pill">AI</span>
                </div>
                <span v-if="resolveOciRegionCode(row)" class="rw-subtext rw-mono">
                  {{ resolveOciRegionCode(row) }}
                </span>
              </div>
            </th>

            <td>
              <button
                v-if="canRow(row, 'BASIC_READ')"
                type="button"
                class="rw-metric-link rw-mono"
                @click="openInstances(row)"
              >
                <span class="rw-metric-num">{{ Number(row.instanceCount || 0) }}</span>
                <span class="rw-metric-unit">{{ isEn ? 'instances' : '台实例' }}</span>
              </button>
              <span v-else class="rw-mono">{{ Number(row.instanceCount || 0) }}</span>
              <div v-if="Number(row.instanceCount || 0) > 0" class="rw-subtext">
                <span class="rw-run-dot" aria-hidden="true" />
                {{ isEn ? `${Number(row.runningInstanceCount || 0)} running` : `${Number(row.runningInstanceCount || 0)} 台运行中` }}
              </div>
            </td>

            <td class="rw-mono">
              <template v-if="Number(row.totalOcpus || 0) > 0 || Number(row.totalMemoryGb || 0) > 0 || Number(row.totalBootVolumeGb || 0) > 0">
                <div class="rw-spec-primary">{{ Number(row.totalOcpus || 0) }} OCPU · {{ Number(row.totalMemoryGb || 0) }} GB</div>
                <div class="rw-subtext">{{ isEn ? `${Number(row.totalBootVolumeGb || 0)} GB boot vol` : `${Number(row.totalBootVolumeGb || 0)} GB 引导卷` }}</div>
              </template>
              <span v-else class="rw-muted-cell">—</span>
            </td>

            <td>
              <button
                v-if="canRow(row, 'MYSQL_READ')"
                type="button"
                class="rw-inline-meta-btn rw-mono"
                @click="openDialog('mysql', row)"
              >
                MySQL {{ Number(row.mysqlCount || 0) }}
              </button>
              <span v-else class="rw-subtext rw-mono">MySQL {{ Number(row.mysqlCount || 0) }}</span>
            </td>

            <td>
              <span class="rw-status" :class="row.openBootFlag || Number(row.runningBootTaskCount || 0) > 0 ? 'ok' : 'neutral'">
                <span class="rw-dot" aria-hidden="true" />
                <span>
                  {{
                    Number(row.runningBootTaskCount || 0) > 0
                      ? (isEn ? `${row.runningBootTaskCount} booting` : `开机中 (${row.runningBootTaskCount})`)
                      : t(row.openBootFlag ? 'tenantRegions.list.booting' : 'tenantRegions.list.noTasks')
                  }}
                </span>
              </span>
            </td>

            <td>
              <div class="rw-sync-cell">
                <span class="rw-status" :class="row.apiSynced ? 'ok' : 'neutral'">
                  <span class="rw-dot" aria-hidden="true" />
                  <span>{{ t(row.apiSynced ? 'tenantRegions.list.synced' : 'tenantRegions.list.unsynced') }}</span>
                </span>
                <span class="rw-subtext rw-mono">{{ formatCreatedAt(row) }}</span>
              </div>
            </td>

            <td class="rw-col-act">
              <div class="rw-row-acts">
                <button
                  v-if="canRow(row, 'BASIC_READ')"
                  type="button"
                  class="rw-btn rw-btn-sm rw-btn-pine-soft"
                  @click="openInstances(row)"
                >
                  <span>{{ t('redwood.tenantRegions.actInstances') }}</span>
                </button>
                <el-dropdown trigger="click" placement="bottom-end" @command="cmd => handleRowCommand(row, String(cmd))">
                  <button
                    type="button"
                    class="rw-btn rw-btn-sm rw-more-btn"
                    :aria-label="isEn ? 'More region actions' : '更多区域操作'"
                  >
                    <span>{{ isEn ? 'More' : '更多' }}</span>
                    <i class="i-mdi-chevron-down" aria-hidden="true" />
                  </button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="canRow(row, 'INSTANCE_CREATE')" command="boot">
                        <i class="i-mdi-play-circle-outline rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Create Boot Task' : '创建开机任务' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'BASIC_READ')" command="blockStorage">
                        <i class="i-mdi-harddisk rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Block Storage & Snapshots' : '块存储与快照' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'BASIC_READ')" command="volumes">
                        <i class="i-mdi-disc rw-dd-ic" aria-hidden="true" />
                        <span>{{ t('redwood.tenantRegions.actVolumes') }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'NETWORK_MANAGE')" command="security">
                        <i class="i-mdi-shield-check-outline rw-dd-ic" aria-hidden="true" />
                        <span>{{ t('redwood.tenantRegions.actSecurity') }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'MYSQL_READ')" command="mysql">
                        <i class="i-mdi-database-outline rw-dd-ic" aria-hidden="true" />
                        <span>{{ t('redwood.tenantRegions.actMysql') }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'BASIC_READ')" command="network">
                        <i class="i-mdi-lan rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Networking (VCN)' : '网络管理 (VCN)' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'BASIC_READ')" command="containerRegistry">
                        <i class="i-mdi-docker rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Container Registry (OCIR)' : '容器镜像仓库 (OCIR)' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'BASIC_READ')" command="nlb">
                        <i class="i-mdi-scale-balance rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Network Load Balancer (NLB)' : '负载均衡 (NLB)' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item v-if="canRow(row, 'TRAFFIC_READ')" command="monitoring">
                        <i class="i-mdi-bell-ring-outline rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Cloud Monitoring & Alarms' : '云监控与告警' }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item
                        v-if="canRow(row, 'BASIC_READ')"
                        divided
                        command="sync"
                        :disabled="syncState === 'running'"
                      >
                        <i class="i-mdi-sync rw-dd-ic" aria-hidden="true" />
                        <span>{{ isEn ? 'Sync Region Resources' : '同步当前区域资源' }}</span>
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </td>
          </tr>

          <tr v-if="!visibleRows.length">
            <td colspan="7" class="rw-empty-cell">
              {{ loading ? t('tenantRegions.list.loading') : rows.length ? t('redwood.tenantRegions.emptyFiltered') : t('tenantRegions.list.empty') }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="rw-table-footer">
      <span class="rw-footer-meta">
        {{ t('redwood.tenants.totalRecords', { count: filteredRows.length }) }}
      </span>
      <PagePagination
        embedded
        :disabled="loading || !loaded"
        :current-page="page"
        :page-size="pageSize"
        :total="filteredRows.length"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="handlePageChange"
        @size-change="handleSizeChange"
      />
    </div>

    <TenantRegionSecurityDialog
      v-if="action === 'security' && selected"
      :key="selected.id"
      :tenant="selected"
      @close="closeDialog"
      @changed="load"
    />
    <TenantRegionVolumesDialog
      v-if="action === 'volumes' && selected"
      :key="selected.id"
      :tenant="selected"
      @close="closeDialog"
      @changed="load"
    />
    <TenantRegionMysqlDialog
      v-if="action === 'mysql' && selected"
      :key="selected.id"
      :tenant="selected"
      @close="closeDialog"
      @changed="load"
    />

    <el-dialog
      :model-value="Boolean(syncTenant)"
      :title="t('tenantRegions.sync.title')"
      width="min(420px, calc(100vw - 32px))"
      :close-on-click-modal="false"
      :close-on-press-escape="syncState !== 'running'"
      :show-close="syncState !== 'running'"
      append-to-body
      @close="closeSync"
    >
      <PageErrorNotice v-if="syncState === 'error'">
        <strong>{{ syncTenant?.region || syncTenant?.regionEn }}</strong>
        <p>{{ resolveMessage(syncMessage) }}</p>
      </PageErrorNotice>
      <div v-else class="rw-sync-box" role="status" aria-live="polite">
        <i
          :class="syncState === 'running' ? 'i-mdi-loading is-spinning' : 'i-mdi-check-circle-outline'"
          class="rw-sync-ic"
          aria-hidden="true"
        />
        <div>
          <strong>{{ syncTenant?.region || syncTenant?.regionEn }}</strong>
          <p>{{ resolveMessage(syncMessage) }}</p>
        </div>
      </div>
      <template #footer>
        <GhostBtn :disabled="syncState === 'running'" @click="closeSync">
          {{ syncState === 'running' ? t('tenantRegions.sync.running') : t('tenantRegions.common.close') }}
        </GhostBtn>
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
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-border);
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
.rw-btn-pine-soft {
  color: var(--rw-pine);
  border-color: var(--rw-pine-border);
  background: var(--rw-pine-bg);
}
.rw-btn-pine-soft:hover:not(:disabled) {
  border-color: var(--rw-pine);
  background: color-mix(in srgb, var(--rw-pine) 16%, var(--rw-surface));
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

.rw-region-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-region-line {
  display: inline-flex;
  align-items: center;
  gap: 7px;
}
.rw-region-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font: inherit;
  font-weight: 700;
  cursor: pointer;
}
.rw-region-link:hover {
  text-decoration: underline;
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
.rw-ai-pill {
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  border: 1px solid var(--rw-border);
}
.rw-summary-strip {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 10px 16px;
  padding: 9px 16px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-divider);
}
.rw-summary-item {
  display: inline-flex;
  align-items: baseline;
  gap: 6px;
}
.rw-summary-k {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-summary-v {
  font-size: 13px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-summary-ok {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-ok);
  margin-left: 3px;
}
.rw-summary-div {
  width: 1px;
  height: 14px;
  background: var(--rw-border);
}
.rw-metric-link {
  display: inline-flex;
  align-items: baseline;
  gap: 4px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  cursor: pointer;
}
.rw-metric-link:hover {
  text-decoration: underline;
}
.rw-metric-num {
  font-size: 14px;
  font-weight: 700;
}
.rw-metric-unit {
  font-size: 12px;
  font-weight: 500;
  color: var(--rw-text-2);
}
.rw-run-dot {
  display: inline-block;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--rw-ok);
  margin-right: 4px;
  vertical-align: middle;
}
.rw-spec-primary {
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
}
.rw-db-boot-cell,
.rw-sync-cell {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
}
.rw-inline-meta-btn {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.rw-inline-meta-btn:hover {
  text-decoration: underline;
}
.rw-col-act {
  text-align: right;
  width: 1%;
}
.rw-row-acts {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}
.rw-more-btn {
  gap: 3px;
}
.rw-dd-ic {
  font-size: 15px;
  margin-right: 6px;
  color: var(--rw-text-muted);
}
.rw-subtext {
  font-size: 11.5px;
  color: var(--rw-text-muted);
  font-weight: 400;
}
.rw-mono {
  font-family: var(--mono);
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}
.rw-muted-cell {
  color: var(--rw-text-2);
}
.rw-status {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 8px;
  border-radius: 3px;
  font-size: 12px;
  font-weight: 600;
}
.rw-status.ok {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-status.neutral {
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
}
.rw-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}
.rw-res-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 5px;
}
.rw-empty-cell {
  padding: 40px 16px !important;
  text-align: center;
  color: var(--rw-text-muted);
}
.rw-table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 10px 16px;
  background: var(--rw-banner);
  border-top: 1px solid var(--rw-border);
}
.rw-footer-meta {
  font-size: 12.5px;
  color: var(--rw-text-muted);
}
.rw-sync-box {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 4px 0;
}
.rw-sync-ic {
  font-size: 24px;
  color: var(--rw-pine);
  flex-shrink: 0;
}
.rw-sync-box p {
  margin: 6px 0 0;
  font-size: 13px;
  color: var(--rw-text-2);
  line-height: 1.55;
}
.is-spinning {
  animation: rw-spin 900ms linear infinite;
}
@keyframes rw-spin {
  to {
    transform: rotate(360deg);
  }
}
</style>
