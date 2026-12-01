<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { isCancel } from 'axios'
import { allowsInstanceAction } from '@/utils/tenantPermissions'
import { getInstances, type InstanceRow } from '@/api/instances'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const RedwoodRunCommandPanel = defineAsyncComponent(
  () => import('../components/RedwoodRunCommandPanel.vue'),
)
const RedwoodInstanceAgentPanel = defineAsyncComponent(
  () => import('../components/RedwoodInstanceAgentPanel.vue'),
)
const InstanceOperationDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceOperationDialog.vue'),
)
const InstanceNetworkDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceNetworkDialog.vue'),
)
const InstanceReinstallDialog = defineAsyncComponent(
  () => import('@/views/instances/components/InstanceReinstallDialog.vue'),
)

type Operation = 'start' | 'stop' | 'terminate' | 'remark' | 'name' | 'config' | 'volume' | 'vpu' | 'delete'
type DetailTab = 'overview' | 'network' | 'storage' | 'monitoring' | 'runCommand' | 'tools'

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()

const instanceId = computed(() => String(route.params.id || ''))
const row = ref<InstanceRow | null>(null)
const loading = ref(false)
const VALID_TABS: DetailTab[] = ['overview', 'network', 'storage', 'monitoring', 'runCommand', 'tools']
function normalizeTab(value: unknown): DetailTab {
  return typeof value === 'string' && VALID_TABS.includes(value as DetailTab) ? (value as DetailTab) : 'overview'
}
const activeTab = ref<DetailTab>(normalizeTab(route.query.tab))

const operation = ref<Operation | ''>('')
const operationDefaultPolling = ref(false)
const networkAction = ref<'ip' | 'ipv6' | ''>('')
const reinstallOpen = ref(false)

let controller: AbortController | undefined
let disposed = false

const stateCode = computed(() => (row.value?.state || '').toUpperCase())
const tileClass = computed(() => {
  if (stateCode.value === 'RUNNING') return 'ok'
  if (['PROVISIONING', 'STARTING', 'STOPPING'].includes(stateCode.value)) return 'warn'
  if (['TERMINATED', 'TERMINATING'].includes(stateCode.value)) return 'danger'
  return 'neutral'
})
const tileIcon = computed(() => {
  if (stateCode.value === 'RUNNING') return 'i-mdi-check-circle-outline'
  if (['PROVISIONING', 'STARTING', 'STOPPING'].includes(stateCode.value)) return 'i-mdi-clock-outline'
  if (['TERMINATED', 'TERMINATING'].includes(stateCode.value)) return 'i-mdi-close-circle-outline'
  return 'i-mdi-minus-circle-outline'
})
const stateLabel = computed(() => {
  const code = stateCode.value
  return ['RUNNING', 'STOPPED', 'STARTING', 'STOPPING', 'TERMINATING', 'TERMINATED', 'PROVISIONING'].includes(code)
    ? t(`instances.states.${code}`)
    : row.value?.state || t('instances.states.UNKNOWN')
})
const createdAtText = computed(() => {
  const value = row.value?.createTime
  if (value == null || value === '') return '—'
  const parsed = new Date(typeof value === 'string' ? value.replace(' ', 'T') : value)
  return Number.isNaN(parsed.getTime())
    ? String(value)
    : new Intl.DateTimeFormat(locale.value, { year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' }).format(parsed)
})

const tabs = computed<{ id: DetailTab; label: string }[]>(() => [
  { id: 'overview', label: t('redwood.instanceDetail.tabOverview') },
  { id: 'network', label: t('redwood.instanceDetail.tabNetwork') },
  { id: 'storage', label: t('redwood.instanceDetail.tabStorage') },
  { id: 'monitoring', label: '监控与云代理' },
  { id: 'runCommand', label: t('redwood.instanceDetail.tabRunCommand') },
  { id: 'tools', label: t('redwood.instanceDetail.tabTools') },
])

function canDo(act: string): boolean {
  return Boolean(row.value) && allowsInstanceAction(row.value?.permissionContext, act)
}

async function loadInstance(force = false) {
  const id = instanceId.value
  if (!id) return
  if (!force && scope.instanceDetailCache[id]) {
    row.value = scope.instanceDetailCache[id]!
    return
  }
  controller?.abort()
  controller = new AbortController()
  loading.value = true
  try {
    const scopeTid = typeof route.query.tenantId === 'string' ? route.query.tenantId : scope.effectiveTenantId
    const res = await getInstances(0, 50, scopeTid, controller.signal)
    if (disposed) return
    for (const item of res.rows) scope.cacheInstanceRow(item)
    row.value = res.rows.find(item => item.id === id) || scope.instanceDetailCache[id] || null
  } catch (cause) {
    if (!disposed && !isCancel(cause)) row.value = scope.instanceDetailCache[id] || null
  } finally {
    if (!disposed) loading.value = false
  }
}

function selectTab(tab: DetailTab) {
  if (tab === activeTab.value) return
  const prevTab = activeTab.value
  activeTab.value = tab
  const baseQuery: Record<string, string | null | (string | null)[]> = { ...route.query }
  if (tab === 'overview') {
    delete baseQuery.tab
    const historyBack = typeof window.history.state?.back === 'string' ? window.history.state.back : ''
    const expectedOverview = router.resolve({ path: route.path, query: baseQuery }).fullPath
    if (historyBack === expectedOverview) {
      router.back()
    } else {
      void router.replace({ path: route.path, query: baseQuery })
    }
    return
  }
  const nextLocation = { path: route.path, query: { ...baseQuery, tab } }
  if (prevTab === 'overview') {
    void router.push(nextLocation)
  } else {
    void router.replace(nextLocation)
  }
}

function backToList() {
  const tid = typeof route.query.tenantId === 'string' ? route.query.tenantId : scope.effectiveTenantId
  void router.push({ path: '/oci/list', query: tid ? { tenantId: tid, cloudType: '1' } : undefined })
}

function openOp(op: Operation, defaultPolling = false) {
  if (!canDo(op)) return
  operationDefaultPolling.value = defaultPolling
  operation.value = op
}

function openNetworkOp(act: 'ip' | 'ipv6') {
  if (!canDo(act)) return
  networkAction.value = act
}

function openReinstall() {
  if (!canDo('reinstall')) return
  reinstallOpen.value = true
}

function openSsh() {
  if (!row.value) return
  void router.push({
    path: '/oci/terminal',
    query: { instanceId: row.value.id, fromInstanceId: row.value.id, ...(row.value.tenantId ? { tenantId: String(row.value.tenantId) } : {}) },
  })
}

function openConsole() {
  if (!row.value) return
  void router.push({
    path: `/oci/console/terminal/${encodeURIComponent(row.value.id)}`,
    query: { fromInstanceId: row.value.id, ...(row.value.tenantId ? { tenantId: String(row.value.tenantId) } : {}) },
  })
}

function openVnicManager() {
  if (!row.value?.instanceId) return
  void router.push({
    path: '/oci/vnic/manage',
    query: {
      instanceId: row.value.instanceId,
      fromInstanceId: row.value.id,
      ...(row.value.tenantId ? { tenantId: String(row.value.tenantId) } : {}),
    },
  })
}

function openMetrics() {
  void router.push({
    path: '/oci/metricsPage',
    query: row.value ? { fromInstanceId: row.value.id, ...(row.value.tenantId ? { tenantId: String(row.value.tenantId) } : {}) } : undefined,
  })
}

function openAccountWorkspace() {
  if (!row.value?.tenantId) return
  void router.push({ path: `/redwood/tenant/${encodeURIComponent(row.value.tenantId)}`, query: { tab: 'info' } })
}

function openCloudMonitoring() {
  const tid = row.value?.tenantId || (typeof route.query.tenantId === 'string' ? route.query.tenantId : scope.effectiveTenantId)
  void router.push({
    path: '/redwood/monitoring',
    query: tid ? { tenantId: String(tid), cloudType: '1' } : { cloudType: '1' },
  })
}

function openBlockStorage() {
  const tid = row.value?.tenantId || (typeof route.query.tenantId === 'string' ? route.query.tenantId : scope.effectiveTenantId)
  if (!tid) return
  void router.push({ path: '/redwood/block-storage', query: { tenantId: String(tid), cloudType: '1' } })
}

function closeDialogs() {
  operation.value = ''
  operationDefaultPolling.value = false
  networkAction.value = ''
  reinstallOpen.value = false
}

function handleChanged() {
  void loadInstance(true)
}

watch(
  () => route.query.tab,
  next => {
    activeTab.value = normalizeTab(next)
  },
)

watch(instanceId, () => {
  activeTab.value = normalizeTab(route.query.tab)
  void loadInstance()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})
</script>

<template>
  <div class="rw-inst-detail">
    <div v-if="loading && !row" v-loading="true" :element-loading-text="t('pageLoading.loading')" class="rw-card rw-empty-box" />

    <div v-else-if="!row" class="rw-card rw-empty-box">
      <p>{{ t('redwood.instanceDetail.notFound') }}</p>
      <button type="button" class="rw-btn rw-btn-primary" @click="backToList">{{ t('redwood.instanceDetail.backToList') }}</button>
    </div>

    <template v-else>
      <!-- Official OCI Redwood Unified Resource Header + Integrated Horizontal Primary Tabs -->
      <section class="rw-detail-banner">
        <header class="rw-detail-header">
          <nav class="rw-crumbs" :aria-label="t('header.breadcrumbs')">
            <span>{{ t('redwood.instanceDetail.crumbCompute') }}</span>
            <span aria-hidden="true">/</span>
            <button type="button" class="rw-crumb-link" @click="backToList">{{ t('redwood.instanceDetail.crumbList') }}</button>
            <span aria-hidden="true">/</span>
            <span aria-current="page" class="rw-crumb-current">{{ row.displayName || t('instances.unnamed') }}</span>
          </nav>

          <div class="rw-detail-header-row">
            <div class="rw-detail-title-group">
              <div class="rw-res-tile" :class="tileClass" aria-hidden="true">
                <i :class="tileIcon" />
              </div>
              <div class="rw-detail-titles">
                <div class="rw-detail-name-line">
                  <h1>{{ row.displayName || t('instances.unnamed') }}</h1>
                  <span class="rw-status" :class="tileClass">
                    <i :class="tileIcon" aria-hidden="true" />
                    <span>{{ stateLabel }}</span>
                  </span>
                </div>
                <div class="rw-detail-meta rw-mono">
                  {{ row.shape || '—' }} · {{ row.ocpus ?? '—' }} OCPU / {{ row.memoryInGBs ?? '—' }} GB · {{ row.regionCode || row.regionName || '—' }}<span v-if="row.availabilityDomain"> · {{ row.availabilityDomain }}</span>
                </div>
              </div>
            </div>

            <div class="rw-detail-actions" role="toolbar" :aria-label="t('redwood.instances.colActions')">
              <button
                v-if="stateCode === 'STOPPED' && canDo('start')"
                type="button"
                class="rw-btn rw-btn-sm rw-btn-primary"
                @click="openOp('start')"
              >
                {{ t('instances.start') }}
              </button>
              <button
                v-if="stateCode === 'STOPPED' && canDo('start')"
                type="button"
                class="rw-btn rw-btn-sm"
                title="容量紧张时交由后台定时重试启动"
                @click="openOp('start', true)"
              >
                <i class="i-mdi-autorenew" aria-hidden="true" />
                <span>轮询启动</span>
              </button>
              <button
                v-if="stateCode === 'RUNNING' && canDo('stop')"
                type="button"
                class="rw-btn rw-btn-sm rw-btn-primary"
                @click="openOp('stop')"
              >
                {{ t('instances.stop') }}
              </button>
              <button v-if="canDo('ssh')" type="button" class="rw-btn rw-btn-sm" @click="openSsh">
                <i class="i-mdi-console" aria-hidden="true" />
                <span>SSH</span>
              </button>
              <button v-if="canDo('console')" type="button" class="rw-btn rw-btn-sm" @click="openConsole">
                <i class="i-mdi-monitor" aria-hidden="true" />
                <span>{{ t('instances.console') }}</span>
              </button>
              <button v-if="canDo('reinstall')" type="button" class="rw-btn rw-btn-sm" @click="openReinstall">
                <i class="i-mdi-restore" aria-hidden="true" />
                <span>{{ t('instances.reinstall') }}</span>
              </button>
              <button
                v-if="canDo('terminate')"
                type="button"
                class="rw-btn rw-btn-sm rw-btn-danger"
                :disabled="stateCode === 'TERMINATED' || stateCode === 'TERMINATING'"
                @click="openOp('terminate')"
              >
                {{ t('instances.terminate') }}
              </button>
            </div>
          </div>
        </header>

        <nav class="rw-detail-tabs" role="tablist">
          <button
            v-for="tab in tabs"
            :key="tab.id"
            type="button"
            role="tab"
            class="rw-detail-tab"
            :aria-selected="activeTab === tab.id"
            @click="selectTab(tab.id)"
          >
            {{ tab.label }}
          </button>
        </nav>
      </section>

      <!-- TAB 1: Overview Aligned 2×2 Structured Layout -->
      <template v-if="activeTab === 'overview'">
        <!-- Row 1: General Information + Instance Access (Equal height stretched) -->
        <div class="rw-detail-grid">
          <section class="rw-card">
            <div class="rw-card-head">
              <h2>{{ t('redwood.instanceDetail.generalInfo') }}</h2>
              <span class="rw-card-id rw-mono">#{{ row.id }}</span>
            </div>
            <div class="rw-card-body">
              <dl class="rw-kv-grid">
                <div>
                  <dt>{{ t('redwood.instanceDetail.account') }}</dt>
                  <dd>
                    <button type="button" class="rw-link-btn" @click="openAccountWorkspace">
                      {{ row.tenancyName || row.userName || `#${row.tenantId}` }}
                    </button>
                  </dd>
                </div>
                <div><dt>{{ t('redwood.instanceDetail.region') }}</dt><dd class="rw-mono">{{ row.regionName || row.regionCode || '—' }} <span v-if="row.regionCode && row.regionName">({{ row.regionCode }})</span></dd></div>
                <div><dt>{{ t('redwood.instanceDetail.ad') }}</dt><dd class="rw-mono">{{ row.availabilityDomain || '—' }}</dd></div>
                <div><dt>{{ t('redwood.instanceDetail.shape') }}</dt><dd class="rw-mono">{{ row.shape || '—' }}</dd></div>
                <div><dt>{{ t('redwood.instanceDetail.spec') }}</dt><dd class="rw-mono">{{ row.ocpus ?? '—' }} OCPU · {{ row.memoryInGBs ?? '—' }} GB</dd></div>
                <div><dt>{{ t('redwood.instanceDetail.arch') }}</dt><dd class="rw-mono">{{ row.architecture || row.processorDescription || '—' }}</dd></div>
                <div><dt>{{ t('redwood.instanceDetail.created') }}</dt><dd class="rw-mono">{{ createdAtText }}</dd></div>
                <div>
                  <dt>{{ t('redwood.instanceDetail.remark') }}</dt>
                  <dd>
                    <button v-if="canDo('remark')" type="button" class="rw-link-btn" @click="openOp('remark')">
                      {{ row.remark && row.remark !== '未设置' ? row.remark : t('instances.noRemark') }}
                    </button>
                    <span v-else>{{ row.remark && row.remark !== '未设置' ? row.remark : t('instances.noRemark') }}</span>
                  </dd>
                </div>
                <div v-if="row.instanceId" class="rw-kv-full">
                  <dt>{{ t('redwood.instanceDetail.ocid') }}</dt>
                  <dd><RedwoodCopyValue :value="row.instanceId" truncate show-copy-label /></dd>
                </div>
                <div v-if="row.compartmentId" class="rw-kv-full">
                  <dt>{{ t('redwood.instanceDetail.compartment') }}</dt>
                  <dd><RedwoodCopyValue :value="row.compartmentId" truncate show-copy-label /></dd>
                </div>
              </dl>
            </div>
            <div class="rw-card-foot">
              <div class="rw-foot-actions">
                <button v-if="canDo('name')" type="button" class="rw-btn rw-btn-xs" @click="openOp('name')">
                  <i class="i-mdi-pencil-outline" aria-hidden="true" />
                  <span>{{ t('instances.rename') }}</span>
                </button>
                <button v-if="canDo('remark')" type="button" class="rw-btn rw-btn-xs" @click="openOp('remark')">
                  <i class="i-mdi-note-edit-outline" aria-hidden="true" />
                  <span>{{ t('instances.remark') }}</span>
                </button>
                <button v-if="canDo('config')" type="button" class="rw-btn rw-btn-xs" @click="openOp('config')">
                  <i class="i-mdi-chip" aria-hidden="true" />
                  <span>{{ t('instances.config') }}</span>
                </button>
              </div>
              <button v-if="canDo('delete')" type="button" class="rw-danger-link" @click="openOp('delete')">
                <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                <span>{{ t('instances.delete') }}</span>
              </button>
            </div>
          </section>

          <section class="rw-card">
            <div class="rw-card-head">
              <h2>{{ t('redwood.instanceDetail.instanceAccess') }}</h2>
              <button
                v-if="canDo('network') && row.instanceId"
                type="button"
                class="rw-link-btn rw-head-link"
                @click="openVnicManager"
              >
                {{ t('redwood.instanceDetail.manageNetworkLink') }} →
              </button>
            </div>
            <div class="rw-card-body">
              <dl class="rw-kv-grid rw-kv-single">
                <div>
                  <dt>{{ t('redwood.instanceDetail.publicIpv4') }}</dt>
                  <dd>
                    <RedwoodCopyValue v-if="row.publicIps" :value="row.publicIps" show-copy-label />
                    <span v-else class="rw-muted">—</span>
                  </dd>
                </div>
                <div>
                  <dt>{{ t('redwood.instanceDetail.privateIpv4') }}</dt>
                  <dd>
                    <RedwoodCopyValue v-if="row.privateIps" :value="row.privateIps" show-copy-label />
                    <span v-else class="rw-muted">—</span>
                  </dd>
                </div>
                <div>
                  <dt>{{ t('redwood.instanceDetail.ipv6') }}</dt>
                  <dd class="rw-ipv6-dd">
                    <RedwoodCopyValue v-if="row.ipv6Addresses" :value="row.ipv6Addresses" show-copy-label />
                    <template v-else>
                      <span class="rw-muted">{{ t('redwood.instanceDetail.notEnabled') }}</span>
                      <button v-if="canDo('ipv6')" type="button" class="rw-link-btn rw-inline-act" @click="openNetworkOp('ipv6')">
                        {{ t('instances.enableIpv6') }}
                      </button>
                    </template>
                  </dd>
                </div>
              </dl>
            </div>
            <div class="rw-card-foot">
              <div class="rw-foot-actions">
                <button v-if="canDo('ssh')" type="button" class="rw-btn rw-btn-xs rw-btn-pine" @click="openSsh">
                  <i class="i-mdi-console" aria-hidden="true" />
                  <span>{{ t('redwood.instanceDetail.openSsh') }}</span>
                </button>
                <button v-if="canDo('ip')" type="button" class="rw-btn rw-btn-xs" @click="openNetworkOp('ip')">
                  {{ t('instances.changeIp') }}
                </button>
              </div>
              <button type="button" class="rw-link-btn rw-foot-link" @click="selectTab('network')">
                {{ t('redwood.instanceDetail.tabNetwork') }} →
              </button>
            </div>
          </section>
        </div>

        <!-- Row 2: Boot Volume + Operations & Console (Same exact 1.45:1 rails) -->
        <div class="rw-detail-grid">
          <section class="rw-card">
            <div class="rw-card-head">
              <h2>{{ t('redwood.instanceDetail.bootVolumeTitle') }}</h2>
              <div class="rw-head-actions">
                <button v-if="canDo('volume')" type="button" class="rw-btn rw-btn-xs" @click="openOp('volume')">
                  {{ t('instances.resize') }}
                </button>
                <button
                  v-if="canDo('vpu') && row.bootVolumeId && row.bootVolumeId !== '-1'"
                  type="button"
                  class="rw-btn rw-btn-xs"
                  @click="openOp('vpu')"
                >
                  {{ t('instances.vpu') }}
                </button>
              </div>
            </div>
            <div class="rw-card-body">
              <dl class="rw-kv-grid">
                <div>
                  <dt>{{ t('redwood.instanceDetail.bootVolumeName') }}</dt>
                  <dd class="rw-mono">{{ row.bootVolumeName || `${row.displayName} (Boot Volume)` }}</dd>
                </div>
                <div>
                  <dt>{{ t('redwood.instanceDetail.bootVolumeSize') }}</dt>
                  <dd class="rw-mono">{{ row.bootVolumeSizeInGBs != null ? `${row.bootVolumeSizeInGBs} GB` : '—' }}</dd>
                </div>
                <div>
                  <dt>{{ t('redwood.instanceDetail.bootVolumeVpu') }}</dt>
                  <dd class="rw-mono">{{ row.vpusPerGB != null ? `${row.vpusPerGB} VPU/GB` : '—' }}</dd>
                </div>
                <div v-if="row.bootVolumeId && row.bootVolumeId !== '-1'" class="rw-kv-full">
                  <dt>{{ t('redwood.instanceDetail.bootVolumeId') }}</dt>
                  <dd><RedwoodCopyValue :value="row.bootVolumeId" truncate show-copy-label /></dd>
                </div>
              </dl>
            </div>
            <div class="rw-card-foot">
              <button type="button" class="rw-link-btn rw-foot-link" @click="selectTab('storage')">
                <span>{{ t('redwood.instanceDetail.viewStorageTab') }}</span>
                <i class="i-mdi-arrow-right" aria-hidden="true" />
              </button>
            </div>
          </section>

          <section class="rw-card">
            <div class="rw-card-head">
              <h2>{{ t('redwood.instanceDetail.computeCard') }}</h2>
            </div>
            <div class="rw-ops-list">
              <button v-if="canDo('console')" type="button" class="rw-ops-row" @click="openConsole">
                <span class="rw-ops-tile" aria-hidden="true"><i class="i-mdi-monitor" /></span>
                <span class="rw-ops-copy">
                  <strong>{{ t('redwood.instanceDetail.openConsole') }}</strong>
                  <small>{{ t('redwood.instanceDetail.opsConsoleDesc') }}</small>
                </span>
                <i class="i-mdi-chevron-right rw-ops-arrow" aria-hidden="true" />
              </button>

              <button v-if="canDo('reinstall')" type="button" class="rw-ops-row" @click="openReinstall">
                <span class="rw-ops-tile" aria-hidden="true"><i class="i-mdi-restore" /></span>
                <span class="rw-ops-copy">
                  <strong>{{ t('instances.reinstall') }}</strong>
                  <small>{{ t('redwood.instanceDetail.opsReinstallDesc') }}</small>
                </span>
                <i class="i-mdi-chevron-right rw-ops-arrow" aria-hidden="true" />
              </button>

              <button v-if="canDo('network') && row.instanceId" type="button" class="rw-ops-row" @click="openVnicManager">
                <span class="rw-ops-tile" aria-hidden="true"><i class="i-mdi-lan-connect" /></span>
                <span class="rw-ops-copy">
                  <strong>{{ t('redwood.instanceDetail.openVnic') }}</strong>
                  <small>{{ t('redwood.instanceDetail.opsVnicDesc') }}</small>
                </span>
                <i class="i-mdi-chevron-right rw-ops-arrow" aria-hidden="true" />
              </button>

              <button type="button" class="rw-ops-row" @click="openMetrics">
                <span class="rw-ops-tile" aria-hidden="true"><i class="i-mdi-chart-line" /></span>
                <span class="rw-ops-copy">
                  <strong>{{ t('redwood.instanceDetail.openMetrics') }}</strong>
                  <small>{{ t('redwood.instanceDetail.opsMetricsDesc') }}</small>
                </span>
                <i class="i-mdi-chevron-right rw-ops-arrow" aria-hidden="true" />
              </button>
            </div>
          </section>
        </div>

        <!-- Row 3: Quick Instance Monitoring Switch -->
        <RedwoodInstanceAgentPanel
          :instance-id="String(row.id)"
          :instance-state="row.state"
          compact
          @open-monitoring="openCloudMonitoring"
        />
      </template>

      <!-- TAB 2: Network VNIC & IP -->
      <section v-else-if="activeTab === 'network'" class="rw-card">
        <div class="rw-card-head">
          <h2>{{ t('redwood.instanceDetail.networkTitle') }}</h2>
          <div class="rw-head-actions">
            <button v-if="canDo('ip')" type="button" class="rw-btn rw-btn-sm" @click="openNetworkOp('ip')">{{ t('instances.changeIp') }}</button>
            <button v-if="canDo('ipv6')" type="button" class="rw-btn rw-btn-sm" @click="openNetworkOp('ipv6')">{{ row.ipv6Addresses ? t('instances.manageIpv6') : t('instances.enableIpv6') }}</button>
            <button v-if="canDo('network') && row.instanceId" type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openVnicManager">
              {{ t('redwood.instanceDetail.openVnic') }}
            </button>
          </div>
        </div>
        <div class="rw-card-body">
          <dl class="rw-kv-grid">
            <div><dt>{{ t('redwood.instanceDetail.publicIpv4') }}</dt><dd><RedwoodCopyValue v-if="row.publicIps" :value="row.publicIps" show-copy-label /><span v-else>—</span></dd></div>
            <div><dt>{{ t('redwood.instanceDetail.privateIpv4') }}</dt><dd><RedwoodCopyValue v-if="row.privateIps" :value="row.privateIps" show-copy-label /><span v-else>—</span></dd></div>
            <div class="rw-kv-full"><dt>{{ t('redwood.instanceDetail.ipv6') }}</dt><dd><RedwoodCopyValue v-if="row.ipv6Addresses" :value="row.ipv6Addresses" show-copy-label /><span v-else class="rw-muted">{{ t('redwood.instanceDetail.notEnabled') }}</span></dd></div>
          </dl>
        </div>
      </section>

      <!-- TAB 3: Storage & Boot Volume -->
      <section v-else-if="activeTab === 'storage'" class="rw-card">
        <div class="rw-card-head">
          <h2>{{ t('redwood.instanceDetail.bootVolumeTitle') }}</h2>
          <div class="rw-head-actions">
            <button type="button" class="rw-btn rw-btn-sm" @click="openBlockStorage">
              <i class="i-mdi-harddisk" aria-hidden="true" />
              <span>{{ t('redwood.nav.blockStorage') }}</span>
            </button>
            <button v-if="canDo('volume')" type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openOp('volume')">{{ t('instances.resize') }}</button>
            <button v-if="canDo('vpu') && row.bootVolumeId && row.bootVolumeId !== '-1'" type="button" class="rw-btn rw-btn-sm" @click="openOp('vpu')">{{ t('instances.vpu') }}</button>
          </div>
        </div>
        <div class="rw-card-body">
          <dl class="rw-kv-grid">
            <div><dt>{{ t('redwood.instanceDetail.bootVolumeName') }}</dt><dd class="rw-mono">{{ row.bootVolumeName || `${row.displayName} (Boot Volume)` }}</dd></div>
            <div><dt>{{ t('redwood.instanceDetail.bootVolumeSize') }}</dt><dd class="rw-mono">{{ row.bootVolumeSizeInGBs != null ? `${row.bootVolumeSizeInGBs} GB` : '—' }}</dd></div>
            <div><dt>{{ t('redwood.instanceDetail.bootVolumeVpu') }}</dt><dd class="rw-mono">{{ row.vpusPerGB != null ? `${row.vpusPerGB} VPU/GB` : '—' }}</dd></div>
            <div v-if="row.bootVolumeId && row.bootVolumeId !== '-1'" class="rw-kv-full">
              <dt>{{ t('redwood.instanceDetail.bootVolumeId') }}</dt>
              <dd><RedwoodCopyValue :value="row.bootVolumeId" truncate show-copy-label /></dd>
            </div>
          </dl>
        </div>
      </section>

      <!-- TAB 4: Instance Monitoring & Cloud Agent Plugins -->
      <RedwoodInstanceAgentPanel
        v-else-if="activeTab === 'monitoring'"
        :instance-id="String(row.id)"
        :instance-state="row.state"
        @open-monitoring="openCloudMonitoring"
      />

      <!-- TAB 5: Cloud Run Command (No SSH) -->
      <RedwoodRunCommandPanel
        v-else-if="activeTab === 'runCommand'"
        :instance-id="String(row.id)"
        :instance-state="row.state"
      />

      <!-- TAB 5: Reinstall & Remote Console -->
      <section v-else class="rw-card">
        <div class="rw-card-head">
          <h2>{{ t('redwood.instanceDetail.reinstallTitle') }}</h2>
        </div>
        <div class="rw-card-body">
          <p class="rw-tools-desc">{{ t('redwood.instanceDetail.reinstallDesc') }}</p>
          <div class="rw-action-row">
            <button v-if="canDo('reinstall')" type="button" class="rw-btn rw-btn-primary" @click="openReinstall">
              <i class="i-mdi-restore" aria-hidden="true" />
              <span>{{ t('instances.reinstall') }}</span>
            </button>
            <button v-if="canDo('ssh')" type="button" class="rw-btn" @click="openSsh">
              <i class="i-mdi-console" aria-hidden="true" />
              <span>{{ t('redwood.instanceDetail.openSsh') }}</span>
            </button>
            <button v-if="canDo('console')" type="button" class="rw-btn" @click="openConsole">
              <i class="i-mdi-monitor" aria-hidden="true" />
              <span>{{ t('redwood.instanceDetail.openConsole') }}</span>
            </button>
            <button type="button" class="rw-btn" @click="openMetrics">
              <i class="i-mdi-chart-line" aria-hidden="true" />
              <span>{{ t('redwood.instanceDetail.openMetrics') }}</span>
            </button>
          </div>
        </div>
      </section>

      <!-- Real Existing Instance Dialogs -->
      <InstanceOperationDialog
        v-if="operation"
        :key="`${row.id}-${operation}-${operationDefaultPolling}`"
        :row="row"
        :action="operation"
        :default-polling="operationDefaultPolling"
        @close="closeDialogs"
        @changed="handleChanged"
      />
      <InstanceNetworkDialog
        v-if="networkAction"
        :key="`${row.id}-${networkAction}`"
        :row="row"
        :action="networkAction"
        @close="closeDialogs"
        @changed="handleChanged"
      />
      <InstanceReinstallDialog
        v-if="reinstallOpen"
        :key="row.id"
        :row="row"
        @close="closeDialogs"
        @changed="handleChanged"
      />
    </template>
  </div>
</template>

<style scoped>
.rw-inst-detail {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.rw-detail-banner {
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  overflow: hidden;
  background: var(--rw-surface);
}
.rw-detail-header {
  padding: 13px 18px 14px;
  background: var(--rw-banner);
}
.rw-crumbs {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 12.5px;
  color: var(--rw-text-muted);
  margin-bottom: 10px;
}
.rw-crumb-link {
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-pine);
  font-size: inherit;
  cursor: pointer;
}
.rw-crumb-link:hover {
  text-decoration: underline;
}
.rw-crumb-current {
  color: var(--rw-text-2);
  font-weight: 600;
}
.rw-detail-header-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
}
.rw-detail-title-group {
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
.rw-res-tile.warn { background: #b46a04; }
.rw-res-tile.danger { background: #b3261e; }
.rw-res-tile.neutral { background: #5c5752; }

.rw-detail-titles {
  min-width: 0;
}
.rw-detail-name-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-detail-name-line h1 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  line-height: 1.25;
}
.rw-detail-meta {
  font-size: 12px;
  color: var(--rw-text-muted);
  margin-top: 2px;
}
.rw-detail-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.rw-detail-tabs {
  display: flex;
  align-items: center;
  gap: 2px;
  border-top: 1px solid var(--rw-divider);
  background: var(--rw-surface);
  padding: 0 12px;
  overflow-x: auto;
  scrollbar-width: none;
}
.rw-detail-tab {
  position: relative;
  flex: none;
  padding: 11px 14px;
  border: 0;
  background: transparent;
  color: var(--rw-text-2);
  font-size: 13.5px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
}
.rw-detail-tab:hover {
  color: var(--rw-text);
  background: var(--rw-surface-subtle);
}
.rw-detail-tab[aria-selected='true'] {
  color: var(--rw-pine);
}
.rw-detail-tab[aria-selected='true']::after {
  content: '';
  position: absolute;
  inset: auto 8px 0 8px;
  border-block-end: 3px solid var(--rw-pine);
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
  flex-wrap: wrap;
  gap: 10px;
  padding: 11px 16px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-border);
  flex-shrink: 0;
}
.rw-card-head h2 {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
}
.rw-card-id {
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-head-link {
  font-size: 12.5px;
}
.rw-head-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-card-body {
  padding: 16px;
  flex: 1;
}
.rw-card-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px;
  padding: 9px 16px;
  background: var(--rw-banner);
  border-top: 1px solid var(--rw-divider);
  margin-top: auto;
  flex-shrink: 0;
}
.rw-foot-actions {
  display: inline-flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-foot-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12.5px;
}
.rw-danger-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  padding: 0;
  background: transparent;
  color: var(--rw-danger);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}
.rw-danger-link:hover {
  text-decoration: underline;
}
.rw-ipv6-dd {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-inline-act {
  font-size: 12.5px;
}
.rw-ops-list {
  display: flex;
  flex-direction: column;
  flex: 1;
}
.rw-ops-row {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding: 12px 16px;
  border: 0;
  border-bottom: 1px solid var(--rw-divider);
  background: transparent;
  color: var(--rw-text);
  text-align: left;
  cursor: pointer;
  transition: background-color 140ms ease;
}
.rw-ops-row:last-child {
  border-bottom: 0;
}
.rw-ops-row:hover {
  background: var(--rw-surface-hover);
}
.rw-ops-tile {
  width: 32px;
  height: 32px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  border: 1px solid var(--rw-divider);
  color: var(--rw-text-2);
  display: grid;
  place-items: center;
  font-size: 17px;
  flex-shrink: 0;
  transition: background-color 140ms ease, border-color 140ms ease, color 140ms ease;
}
.rw-ops-row:hover .rw-ops-tile {
  background: var(--rw-pine-bg);
  border-color: var(--rw-pine-border);
  color: var(--rw-pine);
}
.rw-ops-copy {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-ops-copy strong {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--rw-text);
  line-height: 1.35;
}
.rw-ops-row:hover .rw-ops-copy strong {
  color: var(--rw-pine);
}
.rw-ops-copy small {
  font-size: 12px;
  color: var(--rw-text-muted);
  line-height: 1.4;
}
.rw-ops-arrow {
  font-size: 17px;
  color: var(--rw-text-muted);
  flex-shrink: 0;
  transition: transform 140ms ease, color 140ms ease;
}
.rw-ops-row:hover .rw-ops-arrow {
  color: var(--rw-pine);
  transform: translateX(2px);
}
.rw-btn-xs {
  height: 25px;
  padding: 0 8px;
  font-size: 12px;
}
.rw-kv-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 18px;
  margin: 0;
}
.rw-kv-single {
  grid-template-columns: 1fr;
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
.rw-muted {
  color: var(--rw-text-muted);
}
.rw-link-btn {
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
.rw-action-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 14px;
}
.rw-quick-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.rw-tools-desc {
  margin: 0;
  font-size: 13px;
  color: var(--rw-text-2);
}
.rw-empty-box {
  padding: 40px 20px;
  text-align: center;
  color: var(--rw-text-muted);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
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
}
.rw-btn:hover:not(:disabled) { background: var(--rw-surface-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 28px; padding: 0 10px; font-size: 12.5px; }
.rw-btn-primary { background: var(--brand-solid); border-color: var(--brand-solid); color: var(--text-on-solid); }
.rw-btn-primary:hover:not(:disabled) { background: var(--brand-solid-hover); border-color: var(--brand-solid-hover); color: var(--text-on-solid); }
.rw-btn-pine { background: var(--rw-pine); border-color: var(--rw-pine); color: #ffffff; }
.rw-btn-pine:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #ffffff; }
.rw-btn-danger { color: var(--rw-danger); }
.rw-btn-danger:hover:not(:disabled) { background: var(--rw-danger-bg); border-color: var(--rw-danger); }

@media (max-width: 960px) {
  .rw-detail-grid {
    grid-template-columns: 1fr;
  }
}
@media (max-width: 640px) {
  .rw-inst-banner {
    padding: 14px;
  }
  .rw-kv-grid {
    grid-template-columns: 1fr;
  }
}
</style>
