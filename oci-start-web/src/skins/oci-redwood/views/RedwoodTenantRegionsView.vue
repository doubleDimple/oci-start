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

    <div class="rw-table-wrap">
      <table class="rw-table">
        <thead>
          <tr>
            <th scope="col">{{ t('redwood.tenantRegions.colRegion') }}</th>
            <th scope="col">{{ t('redwood.tenantRegions.colSync') }}</th>
            <th scope="col">{{ t('redwood.tenantRegions.colBoot') }}</th>
            <th scope="col">{{ t('redwood.tenantRegions.colCreated') }}</th>
            <th scope="col">{{ t('redwood.tenantRegions.colResources') }}</th>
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
                </div>
                <span v-if="resolveOciRegionCode(row)" class="rw-subtext rw-mono">
                  {{ resolveOciRegionCode(row) }}
                </span>
              </div>
            </th>

            <td>
              <span class="rw-status" :class="row.apiSynced ? 'ok' : 'neutral'">
                <span class="rw-dot" aria-hidden="true" />
                <span>{{ t(row.apiSynced ? 'tenantRegions.list.synced' : 'tenantRegions.list.unsynced') }}</span>
              </span>
            </td>

            <td>
              <span class="rw-status" :class="row.openBootFlag ? 'ok' : 'neutral'">
                <span class="rw-dot" aria-hidden="true" />
                <span>{{ t(row.openBootFlag ? 'tenantRegions.list.booting' : 'tenantRegions.list.noTasks') }}</span>
              </span>
            </td>

            <td class="rw-mono rw-muted-cell">{{ formatCreatedAt(row) }}</td>

            <td>
              <div class="rw-res-actions">
                <button
                  v-if="canRow(row, 'BASIC_READ')"
                  type="button"
                  class="rw-btn rw-btn-sm rw-btn-pine-soft"
                  @click="openInstances(row)"
                >
                  <i class="i-mdi-server" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actInstances') }}</span>
                </button>
                <button
                  v-if="canRow(row, 'INSTANCE_CREATE')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  @click="openBoot(row)"
                >
                  <i class="i-mdi-play" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actBoot') }}</span>
                </button>
                <button
                  v-if="canRow(row, 'BASIC_READ')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  @click="openDialog('volumes', row)"
                >
                  <i class="i-mdi-harddisk" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actVolumes') }}</span>
                </button>
                <button
                  v-if="canRow(row, 'NETWORK_MANAGE')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  @click="openDialog('security', row)"
                >
                  <i class="i-mdi-shield-check-outline" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actSecurity') }}</span>
                </button>
                <button
                  v-if="canRow(row, 'MYSQL_READ')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  @click="openDialog('mysql', row)"
                >
                  <i class="i-mdi-database-outline" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actMysql') }}</span>
                </button>
                <button
                  v-if="canRow(row, 'BASIC_READ')"
                  type="button"
                  class="rw-btn rw-btn-sm"
                  :disabled="syncState === 'running'"
                  @click="startSync(row)"
                >
                  <i class="i-mdi-sync" aria-hidden="true" />
                  <span>{{ t('redwood.tenantRegions.actSync') }}</span>
                </button>
              </div>
            </td>
          </tr>

          <tr v-if="!visibleRows.length">
            <td colspan="5" class="rw-empty-cell">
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
