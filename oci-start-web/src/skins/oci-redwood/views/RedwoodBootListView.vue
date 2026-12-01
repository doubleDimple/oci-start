<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import {
  bootTaskError,
  bootTaskGroupKey,
  getBootTasks,
  isBootTaskId,
  type BootTaskAction,
  type BootTaskError,
  type BootTaskGroup,
  type BootTaskType,
} from '@/api/bootTasks'
import { getInstanceParent, getInstanceTenants } from '@/api/instances'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PagePagination from '@/components/PagePagination.vue'
import { resolveOciRegionCode } from '@/utils/cloudConsoleLinks'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const BootTaskActionDialog = defineAsyncComponent(
  () => import('@/views/boot/components/BootTaskActionDialog.vue'),
)
const BootTaskDetailsDialog = defineAsyncComponent(
  () => import('@/views/boot/components/BootTaskDetailsDialog.vue'),
)

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const rows = ref<BootTaskGroup[]>([])
const loading = ref(false)
const loaded = ref(false)
const problem = ref<BootTaskError | null>(null)
const navError = ref('')
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)

// Client-side instant refinements
const query = ref('')
const taskTypeFilter = ref<'ALL' | BootTaskType>('ALL')
const statusFilter = ref<'ALL' | 'ACTIVE' | 'IDLE'>('ALL')
const archFilter = ref<'ALL' | 'ARM' | 'AMD'>('ALL')
const showNames = ref(false)
const visibleNames = ref(new Set<string>())

// Dialog state
const operation = ref<{ action: BootTaskAction; target?: BootTaskGroup } | null>(null)
const operationBusy = ref(false)
const detailBusy = ref(false)
const details = ref<BootTaskGroup | null>(null)
const navigatingId = ref('')

const groupActions = ['clone', 'start', 'stop', 'manual', 'delete'] as const

let listController: AbortController | undefined
let navController: AbortController | undefined
let listGeneration = 0
let disposed = false

const tenantId = computed(() => {
  const fromQuery = typeof route.query.tenantId === 'string' ? route.query.tenantId : ''
  return fromQuery || scope.effectiveTenantId || ''
})
const invalidTenant = computed(() => Boolean(tenantId.value) && !isBootTaskId(tenantId.value))
const overlay = computed(() => operation.value !== null || details.value !== null)
const errorText = computed(() =>
  invalidTenant.value
    ? t('bootTasks.errors.invalidId')
    : problem.value
      ? problem.value.detail || t(`bootTasks.errors.${problem.value.key}`)
      : navError.value,
)

function formatNumber(value: string | number): string {
  try {
    return new Intl.NumberFormat(locale.value === 'zh' ? 'zh-CN' : 'en-US').format(
      typeof value === 'string' ? BigInt(value) : value,
    )
  } catch {
    return String(value ?? 0)
  }
}

function cleanLabel(value?: string): string {
  return value === '未设置' || !value ? t('bootTasks.unset') : value === '未知' ? t('bootTasks.unknown') : value
}

function rowKey(row: BootTaskGroup): string {
  return bootTaskGroupKey(row)
}

function taskTypeLabel(type?: BootTaskType): string {
  if (type === 'RESIZE') return '扩容轮询'
  if (type === 'START') return '停机启动'
  return '新建抢机'
}

function taskTypeIcon(type?: BootTaskType): string {
  if (type === 'RESIZE') return 'i-mdi-arrow-expand-all'
  if (type === 'START') return 'i-mdi-power'
  return 'i-mdi-rocket-launch-outline'
}

function openTargetInstance(row: BootTaskGroup) {
  if (!row.targetInstanceDetailId) return
  void router.push({
    path: `/redwood/instance/${encodeURIComponent(row.targetInstanceDetailId)}`,
    query: row.tenantId ? { tenantId: row.tenantId } : undefined,
  })
}

function isNameVisible(row: BootTaskGroup): boolean {
  return showNames.value || visibleNames.value.has(rowKey(row))
}

function displayAccount(row: BootTaskGroup): string {
  const raw = cleanLabel(row.defName || row.tenancyName)
  if (isNameVisible(row)) return raw
  const chars = Array.from(raw)
  return chars.length > 2 ? `${chars[0]}***${chars[chars.length - 1]}` : '***'
}

function archBucket(row: BootTaskGroup): 'ARM' | 'AMD' | 'OTHER' {
  const txt = String(row.architecture || '').toUpperCase()
  if (txt.includes('ARM') || txt.includes('AARCH') || txt.includes('A1')) return 'ARM'
  if (txt.includes('AMD') || txt.includes('X86') || txt.includes('E2') || txt.includes('E3') || txt.includes('E4')) return 'AMD'
  return 'OTHER'
}

function formatDate(value?: string): string {
  if (!value) return '—'
  const parsed = new Date(`${value.replace(' ', 'T')}Z`)
  return Number.isFinite(parsed.getTime())
    ? new Intl.DateTimeFormat(locale.value === 'zh' ? 'zh-CN' : 'en-US', {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
      }).format(parsed)
    : value
}

function groupActionIcon(act: string): string {
  switch (act) {
    case 'clone':
      return 'i-mdi-content-copy'
    case 'start':
      return 'i-mdi-play-outline'
    case 'stop':
      return 'i-mdi-stop-circle-outline'
    case 'manual':
      return 'i-mdi-flash-outline'
    case 'delete':
      return 'i-mdi-delete-outline'
    default:
      return 'i-mdi-dots-horizontal'
  }
}

const visibleRows = computed(() => {
  const q = query.value.trim().toLowerCase()
  return rows.value.filter(row => {
    if (taskTypeFilter.value !== 'ALL' && (row.taskType || 'CREATE') !== taskTypeFilter.value) return false
    if (statusFilter.value === 'ACTIVE' && !row.openBootFlag) return false
    if (statusFilter.value === 'IDLE' && row.openBootFlag) return false
    if (archFilter.value !== 'ALL' && archBucket(row) !== archFilter.value) return false
    if (!q) return true
    const code = resolveOciRegionCode({ region: row.regionName })
    return `${row.defName} ${row.tenancyName} ${row.regionName} ${code} ${row.architecture} ${row.targetInstanceName} ${row.targetInstanceId} ${taskTypeLabel(row.taskType)}`
      .toLowerCase()
      .includes(q)
  })
})

function setTaskTypeFilter(next: 'ALL' | BootTaskType) {
  taskTypeFilter.value = next
}

function setStatusFilter(next: 'ALL' | 'ACTIVE' | 'IDLE') {
  statusFilter.value = next
}

function setArchFilter(next: 'ALL' | 'ARM' | 'AMD') {
  archFilter.value = next
}

function toggleNames() {
  showNames.value = !showNames.value
  visibleNames.value = new Set()
}

function toggleRowName(row: BootTaskGroup) {
  if (showNames.value) {
    showNames.value = false
    visibleNames.value = new Set(rows.value.filter(item => rowKey(item) !== rowKey(row)).map(rowKey))
    return
  }
  const next = new Set(visibleNames.value)
  const key = rowKey(row)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  visibleNames.value = next
}

async function load() {
  listController?.abort()
  const active = new AbortController()
  listController = active
  const current = ++listGeneration
  problem.value = null
  navError.value = ''
  visibleNames.value = new Set()

  if (invalidTenant.value) {
    rows.value = []
    total.value = 0
    loading.value = false
    return
  }

  loading.value = true
  try {
    const res = await getBootTasks(page.value - 1, pageSize.value, tenantId.value, active.signal)
    if (disposed || current !== listGeneration || active.signal.aborted) return
    if (res.total > 0 && page.value > res.totalPages) {
      page.value = Math.max(1, res.totalPages)
      return
    }
    if (res.total === 0 && page.value > 1) {
      page.value = 1
      return
    }
    rows.value = res.rows
    total.value = res.total
    loaded.value = true
  } catch (cause) {
    if (!disposed && current === listGeneration && !active.signal.aborted) {
      problem.value = bootTaskError(cause)
    }
  } finally {
    if (!disposed && current === listGeneration) loading.value = false
  }
}

function openDetails(row: BootTaskGroup) {
  if (overlay.value || navigatingId.value) return
  details.value = row
}

function closeDetails() {
  details.value = null
}

function openAction(act: BootTaskAction, target?: BootTaskGroup) {
  if (overlay.value || loading.value || navigatingId.value) return
  operation.value = { action: act, target }
}

function closeAction() {
  operation.value = null
}

function handleBatchCommand(cmd: unknown) {
  if (typeof cmd === 'string' && ['batchStart', 'batchStop', 'resetFailures'].includes(cmd)) {
    openAction(cmd as BootTaskAction)
  }
}

function handleRowCommand(cmd: unknown, row: BootTaskGroup) {
  if (cmd === 'add') {
    void addConfiguration(row)
    return
  }
  if (typeof cmd === 'string' && groupActions.includes(cmd as (typeof groupActions)[number])) {
    openAction(cmd as BootTaskAction, row)
  }
}

async function addConfiguration(row: BootTaskGroup) {
  if (navigatingId.value || overlay.value) return
  navigatingId.value = row.id
  navError.value = ''
  navController?.abort()
  const active = new AbortController()
  navController = active
  try {
    const accounts = scope.accounts.length ? scope.accounts : await getInstanceTenants(active.signal)
    const parent = await getInstanceParent(row.tenantId, accounts, active.signal)
    if (disposed || active.signal.aborted) return
    if (!parent) {
      navError.value = t('bootTasks.errors.parentUnavailable')
      return
    }
    await router.push({
      path: '/tenants/bootPage',
      query: { tenantId: parent, regionId: row.tenantId, cloudType: '1' },
    })
  } catch (cause) {
    if (!disposed && !active.signal.aborted) {
      const err = bootTaskError(cause)
      navError.value = err.detail || t(`bootTasks.errors.${err.key}`)
    }
  } finally {
    if (!disposed) navigatingId.value = ''
  }
}

function openCreateBoot() {
  const targetId = scope.activeAccountId || tenantId.value || scope.accounts[0]?.id || ''
  void router.push({
    path: '/tenants/bootPage',
    query: targetId ? { tenantId: targetId, cloudType: '1' } : { cloudType: '1' },
  })
}

function handlePageChange(next: number) {
  page.value = next
}

function handleSizeChange(next: number) {
  pageSize.value = next
  page.value = 1
}

function setOperationBusy(val: boolean) {
  operationBusy.value = val
}

function setDetailBusy(val: boolean) {
  detailBusy.value = val
}

watch(tenantId, () => {
  page.value = 1
  details.value = null
  operation.value = null
  void load()
}, { immediate: true })

watch([page, pageSize], () => {
  void load()
})

onBeforeRouteLeave(() => !operationBusy.value && !detailBusy.value)
onBeforeRouteUpdate(() => !operationBusy.value && !detailBusy.value)

onBeforeUnmount(() => {
  disposed = true
  listGeneration++
  listController?.abort()
  navController?.abort()
})
</script>

<template>
  <section class="rw-card rw-boot-view">
    <div class="rw-toolbar" role="toolbar" :aria-label="t('bootTasks.title')">
      <div class="rw-search-box">
        <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
        <input
          v-model="query"
          type="search"
          class="rw-input"
          :placeholder="t('redwood.bootTasks.searchPlaceholder')"
          :aria-label="t('redwood.bootTasks.searchPlaceholder')"
        />
      </div>

      <div class="rw-chip-group" role="group" aria-label="任务类型">
        <button type="button" :aria-pressed="taskTypeFilter === 'ALL'" @click="setTaskTypeFilter('ALL')">
          全部类型
        </button>
        <button type="button" :aria-pressed="taskTypeFilter === 'CREATE'" @click="setTaskTypeFilter('CREATE')">
          新建抢机
        </button>
        <button type="button" :aria-pressed="taskTypeFilter === 'RESIZE'" @click="setTaskTypeFilter('RESIZE')">
          扩容轮询
        </button>
        <button type="button" :aria-pressed="taskTypeFilter === 'START'" @click="setTaskTypeFilter('START')">
          停机启动
        </button>
      </div>

      <div class="rw-chip-group" role="group" :aria-label="t('redwood.bootTasks.colStatus')">
        <button type="button" :aria-pressed="statusFilter === 'ALL'" @click="setStatusFilter('ALL')">
          {{ t('redwood.bootTasks.statusAll') }}
        </button>
        <button type="button" :aria-pressed="statusFilter === 'ACTIVE'" @click="setStatusFilter('ACTIVE')">
          {{ t('redwood.bootTasks.statusActive') }}
        </button>
        <button type="button" :aria-pressed="statusFilter === 'IDLE'" @click="setStatusFilter('IDLE')">
          {{ t('redwood.bootTasks.statusIdle') }}
        </button>
      </div>

      <div class="rw-chip-group" role="group" :aria-label="t('redwood.bootTasks.colArch')">
        <button type="button" :aria-pressed="archFilter === 'ALL'" @click="setArchFilter('ALL')">
          {{ t('redwood.instances.archAll') }}
        </button>
        <button type="button" :aria-pressed="archFilter === 'ARM'" @click="setArchFilter('ARM')">ARM</button>
        <button type="button" :aria-pressed="archFilter === 'AMD'" @click="setArchFilter('AMD')">AMD</button>
      </div>

      <div class="rw-toolbar-spacer" />

      <el-dropdown
        trigger="click"
        placement="bottom-end"
        :disabled="overlay || loading || Boolean(navigatingId)"
        @command="handleBatchCommand"
      >
        <button type="button" class="rw-btn" :disabled="overlay || loading || Boolean(navigatingId)">
          <i class="i-mdi-layers-triple-outline" aria-hidden="true" />
          <span>{{ t('bootTasks.batchActions') }}</span>
          <i class="i-mdi-chevron-down" aria-hidden="true" />
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="batchStart">
              <i class="i-mdi-play-outline" aria-hidden="true" />
              <span>{{ t('bootTasks.actions.batchStart') }}</span>
            </el-dropdown-item>
            <el-dropdown-item command="batchStop">
              <i class="i-mdi-stop-circle-outline" aria-hidden="true" />
              <span>{{ t('bootTasks.actions.batchStop') }}</span>
            </el-dropdown-item>
            <el-dropdown-item command="resetFailures" divided>
              <i class="i-mdi-refresh" aria-hidden="true" />
              <span>{{ t('bootTasks.actions.resetFailures') }}</span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <button
        type="button"
        class="rw-btn"
        :aria-pressed="showNames"
        :title="t(showNames ? 'bootTasks.hideNames' : 'bootTasks.showNames')"
        @click="toggleNames"
      >
        <i :class="showNames ? 'i-mdi-eye-outline' : 'i-mdi-eye-off-outline'" aria-hidden="true" />
      </button>

      <button type="button" class="rw-btn" :disabled="loading || overlay" @click="load">
        <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
        <span>{{ t('bootTasks.refresh') }}</span>
      </button>

      <button type="button" class="rw-btn rw-btn-primary" @click="openCreateBoot">
        <i class="i-mdi-plus" aria-hidden="true" />
        <span>{{ t('redwood.instances.createBoot') }}</span>
      </button>
    </div>

    <div v-if="errorText" class="rw-error-pad">
      <PageErrorNotice>
        <p>{{ errorText }}</p>
        <button type="button" class="rw-btn rw-btn-sm" @click="load">{{ t('bootTasks.retry') }}</button>
      </PageErrorNotice>
    </div>

    <div class="rw-table-wrap" v-loading="loading" :element-loading-text="t('pageLoading.loading')">
      <table class="rw-table">
        <thead>
          <tr>
            <th scope="col">{{ t('redwood.bootTasks.colAccount') }}</th>
            <th scope="col">任务类型 / 目标</th>
            <th scope="col">{{ t('redwood.bootTasks.colStatus') }}</th>
            <th scope="col">{{ t('redwood.bootTasks.colConfigs') }}</th>
            <th scope="col">{{ t('redwood.bootTasks.colAttempts') }}</th>
            <th scope="col">{{ t('redwood.bootTasks.colResult') }}</th>
            <th scope="col">{{ t('redwood.bootTasks.colCreated') }}</th>
            <th scope="col" class="rw-col-actions">{{ t('redwood.bootTasks.colActions') }}</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="row in visibleRows" :key="rowKey(row)">
            <th scope="row">
              <div class="rw-acc-cell">
                <button
                  type="button"
                  class="rw-acc-btn"
                  :title="t(isNameVisible(row) ? 'bootTasks.hideName' : 'bootTasks.showName')"
                  @click="toggleRowName(row)"
                >
                  <strong>{{ displayAccount(row) }}</strong>
                  <i :class="isNameVisible(row) ? 'i-mdi-eye-outline' : 'i-mdi-eye-off-outline'" aria-hidden="true" />
                </button>
                <span class="rw-subtext rw-mono">
                  {{ cleanLabel(row.regionName) }}
                  <template v-if="resolveOciRegionCode({ region: row.regionName })">
                    ({{ resolveOciRegionCode({ region: row.regionName }) }})
                  </template>
                </span>
              </div>
            </th>

            <td>
              <div class="rw-type-cell">
                <div class="rw-type-row">
                  <span class="rw-type-tag" :class="(row.taskType || 'CREATE').toLowerCase()">
                    <i :class="taskTypeIcon(row.taskType)" aria-hidden="true" />
                    <span>{{ taskTypeLabel(row.taskType) }}</span>
                  </span>
                  <span class="rw-arch-tag" :class="archBucket(row).toLowerCase()">
                    {{ row.architecture || '—' }}
                  </span>
                </div>
                <div v-if="row.taskType === 'RESIZE' || row.taskType === 'START'" class="rw-target-line">
                  <button
                    v-if="row.targetInstanceDetailId"
                    type="button"
                    class="rw-target-link"
                    :title="row.targetInstanceId || row.targetInstanceName"
                    @click="openTargetInstance(row)"
                  >
                    {{ row.targetInstanceName || row.targetInstanceId }}
                  </button>
                  <span v-else class="rw-subtext rw-mono">
                    {{ row.targetInstanceName || row.targetInstanceId || '—' }}
                  </span>
                  <span v-if="row.taskType === 'RESIZE' && row.ocpu > 0" class="rw-spec-chip rw-mono">
                    → {{ row.ocpu }}C / {{ row.memory }}G
                  </span>
                </div>
              </div>
            </td>

            <td>
              <span class="rw-status" :class="row.openBootFlag ? 'ok' : 'neutral'">
                <span class="rw-dot" aria-hidden="true" />
                <span>{{ t(row.openBootFlag ? 'bootTasks.statuses.active' : 'bootTasks.statuses.idle') }}</span>
              </span>
            </td>

            <td class="rw-mono">
              <strong>{{ formatNumber(row.executingCount) }}</strong>
              <span class="rw-muted"> / {{ formatNumber(row.recordCount) }}</span>
              <span class="rw-subtext">{{ t('bootTasks.columns.totalCount') }}: {{ formatNumber(row.totalCount) }}</span>
            </td>

            <td class="rw-mono">
              <span>{{ formatNumber(row.yesterdayAttemptCount) }}</span>
              <span class="rw-muted"> / {{ formatNumber(row.currentAttemptCount) }}</span>
            </td>

            <td class="rw-mono">
              <span class="rw-ok-num">{{ formatNumber(row.successCount) }}</span>
              <span class="rw-muted"> / </span>
              <span :class="Number(row.failCount) > 0 ? 'rw-danger-num' : 'rw-muted'">
                {{ formatNumber(row.failCount) }}
              </span>
            </td>

            <td class="rw-mono rw-muted-cell">{{ formatDate(row.createdAt) }}</td>

            <td>
              <div class="rw-row-actions">
                <button type="button" class="rw-btn rw-btn-sm" @click="openDetails(row)">
                  {{ t('redwood.bootTasks.details') }}
                </button>
                <button
                  type="button"
                  class="rw-btn rw-btn-sm"
                  :disabled="overlay || loading || Boolean(navigatingId)"
                  @click="openAction(row.openBootFlag ? 'stop' : 'start', row)"
                >
                  <i :class="row.openBootFlag ? 'i-mdi-stop-circle-outline' : 'i-mdi-play-outline'" aria-hidden="true" />
                  <span>{{ t(row.openBootFlag ? 'bootTasks.actions.stop' : 'bootTasks.actions.start') }}</span>
                </button>
                <el-dropdown
                  trigger="click"
                  placement="bottom-end"
                  :disabled="overlay || loading || Boolean(navigatingId)"
                  @command="(cmd: unknown) => handleRowCommand(cmd, row)"
                >
                  <button
                    type="button"
                    class="rw-btn rw-btn-sm rw-btn-icon"
                    :aria-label="t('bootTasks.columns.actions')"
                  >
                    <i class="i-mdi-dots-horizontal" aria-hidden="true" />
                  </button>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-if="(row.taskType || 'CREATE') === 'CREATE'" command="add">
                        <i class="i-mdi-plus" aria-hidden="true" />
                        <span>{{ t('redwood.bootTasks.addConfig') }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item
                        v-for="act in groupActions.filter(item => item !== 'delete' && ((row.taskType || 'CREATE') === 'CREATE' || item !== 'clone'))"
                        :key="act"
                        :command="act"
                      >
                        <i :class="groupActionIcon(act)" aria-hidden="true" />
                        <span>{{ t(`bootTasks.actions.${act}`) }}</span>
                      </el-dropdown-item>
                      <el-dropdown-item command="delete" divided class="rw-menu-danger">
                        <i class="i-mdi-delete-outline" aria-hidden="true" />
                        <span>{{ t('bootTasks.actions.delete') }}</span>
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </td>
          </tr>

          <tr v-if="!visibleRows.length">
            <td colspan="8" class="rw-empty-cell">
              {{ loading ? t('pageLoading.loading') : rows.length ? t('redwood.bootTasks.emptyFiltered') : t('bootTasks.emptyHint') }}
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <div class="rw-table-footer">
      <span class="rw-footer-meta">
        {{ t('bootTasks.records', { count: formatNumber(total) }) }}
        <template v-if="tenantId"> · {{ t('redwood.bootTasks.scopedHint') }}</template>
      </span>
      <PagePagination
        embedded
        :disabled="loading || overlay || !loaded"
        :current-page="page"
        :page-size="pageSize"
        :total="total"
        :page-sizes="[10, 20, 50, 100]"
        @current-change="handlePageChange"
        @size-change="handleSizeChange"
      />
    </div>

    <BootTaskActionDialog
      v-if="operation"
      :key="`${operation.action}:${operation.target?.id || 'all'}`"
      :action="operation.action"
      :target="operation.target"
      @close="closeAction"
      @changed="load"
      @busy="setOperationBusy"
    />
    <BootTaskDetailsDialog
      v-if="details"
      :key="rowKey(details)"
      :group="details"
      @close="closeDetails"
      @changed="load"
      @busy="setDetailBusy"
    />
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
.rw-btn-icon {
  width: 27px;
  padding: 0;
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

.rw-acc-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-acc-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-text);
  font: inherit;
  cursor: pointer;
}
.rw-acc-btn:hover {
  color: var(--rw-pine);
}
.rw-acc-btn i {
  font-size: 13px;
  color: var(--rw-text-muted);
}
.rw-subtext {
  display: block;
  font-size: 11.5px;
  color: var(--rw-text-muted);
  font-weight: 400;
}
.rw-mono {
  font-family: var(--mono);
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
}
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-muted-cell {
  color: var(--rw-text-2);
}
.rw-ok-num {
  color: var(--rw-ok);
  font-weight: 700;
}
.rw-danger-num {
  color: var(--rw-danger);
  font-weight: 700;
}
.rw-arch-tag {
  display: inline-flex;
  align-items: center;
  padding: 2px 7px;
  border-radius: 3px;
  font-family: var(--mono);
  font-size: 11.5px;
  font-weight: 700;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
  border: 1px solid var(--rw-border);
}
.rw-arch-tag.arm {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  border-color: var(--rw-pine-border);
}
.rw-type-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rw-type-row {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}
.rw-type-tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 7px;
  border-radius: 3px;
  font-size: 11.5px;
  font-weight: 700;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
}
.rw-type-tag.create {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  border-color: var(--rw-pine-border);
}
.rw-type-tag.resize {
  background: rgba(180, 106, 4, 0.11);
  color: #9a5700;
  border-color: rgba(180, 106, 4, 0.28);
}
.rw-type-tag.start {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
  border-color: rgba(36, 107, 90, 0.28);
}
.rw-target-line {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
}
.rw-target-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-target-link:hover {
  text-decoration: underline;
}
.rw-spec-chip {
  font-size: 11px;
  color: var(--rw-text-2);
  padding: 0 5px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  border: 1px solid var(--rw-border);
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
.rw-row-actions {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}
.rw-col-actions {
  width: 190px;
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
.is-spinning {
  animation: rw-spin 900ms linear infinite;
}
@keyframes rw-spin {
  to {
    transform: rotate(360deg);
  }
}
:global(.rw-menu-danger) {
  color: var(--rw-danger) !important;
}
</style>
