<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createOciNlb,
  createOciNlbBackend,
  createOciNlbBackendSet,
  createOciNlbListener,
  deleteOciNlb,
  deleteOciNlbBackend,
  deleteOciNlbBackendSet,
  deleteOciNlbListener,
  getOciNlbDetail,
  getOciNlbOverview,
  type OciNlbItem,
  type OciNlbOverview,
} from '@/api/ociNetworkLoadBalancer'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const tenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const activeAccountLabel = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return tenantId.value ? `#${tenantId.value}` : ''
})

const loading = ref(false)
const detailLoading = ref(false)
const errorMsg = ref('')
const overview = ref<OciNlbOverview | null>(null)
const selectedNlb = ref<OciNlbItem | null>(null)
const activeTab = ref<'listeners' | 'backendSets'>('listeners')

// Drawers
const createNlbOpen = ref(false)
const createNlbSubmitting = ref(false)
const nlbForm = ref({
  displayName: '',
  subnetId: '',
  isPrivate: false,
  reservedIpId: '',
  isPreserveSourceDestination: false,
})

const createBsOpen = ref(false)
const createBsSubmitting = ref(false)
const bsForm = ref({
  name: 'bs-default',
  policy: 'FIVE_TUPLE',
  isPreserveSource: true,
  healthProtocol: 'TCP',
  healthPort: 80,
  healthUrlPath: '/',
  intervalInMillis: 10000,
  timeoutInMillis: 3000,
  retries: 3,
})

const createListenerOpen = ref(false)
const createListenerSubmitting = ref(false)
const listenerForm = ref({
  name: 'listener-tcp-80',
  protocol: 'TCP',
  port: 80,
  defaultBackendSetName: '',
})

const addBackendOpen = ref(false)
const addBackendSubmitting = ref(false)
const addBackendSetName = ref('')
const backendForm = ref({
  mode: 'instance' as 'instance' | 'manual',
  selectedInstanceIp: '',
  ipAddress: '',
  port: 80,
  weight: 1,
})

let disposed = false
let seq = 0

const canManage = computed(() => Boolean(overview.value?.canManage))
const totalListenersAndBackends = computed(() => {
  const list = overview.value?.nlbs || []
  const listeners = list.reduce((acc, item) => acc + (item.listenerCount || 0), 0)
  const backends = list.reduce((acc, item) => acc + (item.backendCount || 0), 0)
  return { listeners, backends }
})

function formatDate(value: string | null | undefined) {
  if (!value) return '—'
  const d = new Date(value)
  if (Number.isNaN(d.getTime())) return value
  return new Intl.DateTimeFormat(locale.value, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(d)
}

function stateTone(state: string | null | undefined): 'ok' | 'warn' | 'danger' | 'neutral' {
  const s = (state || '').toUpperCase()
  if (s === 'ACTIVE' || s === 'OK') return 'ok'
  if (s === 'CREATING' || s === 'UPDATING' || s === 'WARNING') return 'warn'
  if (s === 'FAILED' || s === 'CRITICAL' || s === 'DELETING') return 'danger'
  return 'neutral'
}

async function loadOverview(preserveSelected = true) {
  const tid = tenantId.value
  if (!tid) {
    overview.value = null
    selectedNlb.value = null
    return
  }
  const current = ++seq
  loading.value = true
  errorMsg.value = ''
  const prevId = preserveSelected ? selectedNlb.value?.id : null
  try {
    const data = await getOciNlbOverview(tid)
    if (disposed || current !== seq) return
    overview.value = data
    const list = data.nlbs || []
    const matched = prevId ? list.find(n => n.id === prevId) : null
    selectedNlb.value = matched || list[0] || null
  } catch (err: unknown) {
    if (disposed || current !== seq) return
    errorMsg.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to load Network Load Balancers' : '加载网络负载均衡器失败')
  } finally {
    if (!disposed && current === seq) loading.value = false
  }
}

async function refreshSelectedDetail() {
  const tid = tenantId.value
  const cur = selectedNlb.value
  if (!tid || !cur) return
  detailLoading.value = true
  try {
    const fresh = await getOciNlbDetail(tid, cur.id)
    if (disposed) return
    selectedNlb.value = fresh
    if (overview.value) {
      const idx = overview.value.nlbs.findIndex(item => item.id === fresh.id)
      if (idx >= 0) overview.value.nlbs[idx] = fresh
    }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Refresh failed' : '刷新详情失败'))
  } finally {
    if (!disposed) detailLoading.value = false
  }
}

function openCreateNlbDrawer() {
  const subnets = overview.value?.subnets || []
  const pubSubnet = subnets.find(s => s.isPublic) || subnets[0]
  nlbForm.value = {
    displayName: `nlb-${new Date().toISOString().slice(5, 10).replace('-', '')}`,
    subnetId: pubSubnet?.id || '',
    isPrivate: false,
    reservedIpId: '',
    isPreserveSourceDestination: false,
  }
  createNlbOpen.value = true
}

async function submitCreateNlb() {
  const tid = tenantId.value
  if (!tid || createNlbSubmitting.value) return
  if (!nlbForm.value.displayName.trim() || !nlbForm.value.subnetId) {
    ElMessage.warning(isEn.value ? 'Name and Subnet are required' : '请填写名称并选择子网')
    return
  }
  createNlbSubmitting.value = true
  try {
    await createOciNlb({
      tenantId: tid,
      displayName: nlbForm.value.displayName.trim(),
      subnetId: nlbForm.value.subnetId,
      isPrivate: nlbForm.value.isPrivate,
      reservedIpId: !nlbForm.value.isPrivate && nlbForm.value.reservedIpId ? nlbForm.value.reservedIpId : undefined,
      isPreserveSourceDestination: nlbForm.value.isPreserveSourceDestination,
    })
    createNlbOpen.value = false
    ElMessage.success(isEn.value ? 'NLB creation submitted (provisioning ~1 min)' : '已提交创建 NLB 请求（约 1 分钟就绪）')
    void loadOverview(false)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Create failed' : '创建失败'))
  } finally {
    if (!disposed) createNlbSubmitting.value = false
  }
}

async function handleDeleteNlb(nlb: OciNlbItem) {
  const tid = tenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete Network Load Balancer "${nlb.displayName}"?` : `确认删除网络负载均衡器「${nlb.displayName}」？删除后将释放其临时公网 IP。`,
      isEn.value ? 'Delete NLB' : '删除网络负载均衡器',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciNlb({ tenantId: tid, nlbId: nlb.id })
    ElMessage.success(isEn.value ? 'Deletion submitted' : '已提交删除请求')
    void loadOverview(false)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除失败'))
  }
}

function openCreateBsDrawer() {
  bsForm.value = {
    name: `bs-${(selectedNlb.value?.backendSets.length || 0) + 1}`,
    policy: 'FIVE_TUPLE',
    isPreserveSource: true,
    healthProtocol: 'TCP',
    healthPort: 80,
    healthUrlPath: '/',
    intervalInMillis: 10000,
    timeoutInMillis: 3000,
    retries: 3,
  }
  createBsOpen.value = true
}

async function submitCreateBs() {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb || createBsSubmitting.value) return
  createBsSubmitting.value = true
  try {
    await createOciNlbBackendSet({
      tenantId: tid,
      nlbId: nlb.id,
      name: bsForm.value.name.trim(),
      policy: bsForm.value.policy,
      isPreserveSource: bsForm.value.isPreserveSource,
      healthProtocol: bsForm.value.healthProtocol,
      healthPort: Number(bsForm.value.healthPort),
      healthUrlPath: bsForm.value.healthUrlPath.trim() || '/',
      intervalInMillis: Number(bsForm.value.intervalInMillis),
      timeoutInMillis: Number(bsForm.value.timeoutInMillis),
      retries: Number(bsForm.value.retries),
    })
    createBsOpen.value = false
    ElMessage.success(isEn.value ? 'Backend set creation submitted' : '已提交创建后端集请求，请稍后刷新查看')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Create failed' : '创建后端集失败'))
  } finally {
    if (!disposed) createBsSubmitting.value = false
  }
}

async function handleDeleteBs(bsName: string) {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete backend set "${bsName}"? Make sure no listener references it.` : `确认删除后端集「${bsName}」？请先确保没有监听器绑定该后端集。`,
      isEn.value ? 'Delete Backend Set' : '删除后端集',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciNlbBackendSet({ tenantId: tid, nlbId: nlb.id, backendSetName: bsName })
    ElMessage.success(isEn.value ? 'Backend set deletion submitted' : '已提交删除后端集请求')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除后端集失败'))
  }
}

function openCreateListenerDrawer() {
  const firstBs = selectedNlb.value?.backendSets?.[0]?.name || ''
  listenerForm.value = {
    name: `listener-${(selectedNlb.value?.listeners.length || 0) + 1}`,
    protocol: 'TCP',
    port: 80,
    defaultBackendSetName: firstBs,
  }
  createListenerOpen.value = true
}

async function submitCreateListener() {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb || createListenerSubmitting.value) return
  if (!listenerForm.value.defaultBackendSetName) {
    ElMessage.warning(isEn.value ? 'Create a Backend Set first' : '请先创建一个后端集后再添加监听器')
    return
  }
  createListenerSubmitting.value = true
  try {
    await createOciNlbListener({
      tenantId: tid,
      nlbId: nlb.id,
      name: listenerForm.value.name.trim(),
      defaultBackendSetName: listenerForm.value.defaultBackendSetName,
      port: Number(listenerForm.value.port),
      protocol: listenerForm.value.protocol,
    })
    createListenerOpen.value = false
    ElMessage.success(isEn.value ? 'Listener creation submitted' : '已提交创建监听器请求')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Create failed' : '创建监听器失败'))
  } finally {
    if (!disposed) createListenerSubmitting.value = false
  }
}

async function handleDeleteListener(listenerName: string) {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete listener "${listenerName}"?` : `确认删除监听器「${listenerName}」？`,
      isEn.value ? 'Delete Listener' : '删除监听器',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciNlbListener({ tenantId: tid, nlbId: nlb.id, listenerName })
    ElMessage.success(isEn.value ? 'Listener deletion submitted' : '已提交删除监听器请求')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Delete failed' : '删除监听器失败'))
  }
}

function openAddBackendDrawer(bsName: string) {
  addBackendSetName.value = bsName
  const targets = overview.value?.instanceTargets || []
  backendForm.value = {
    mode: targets.length > 0 ? 'instance' : 'manual',
    selectedInstanceIp: targets[0]?.privateIp || '',
    ipAddress: '',
    port: 80,
    weight: 1,
  }
  addBackendOpen.value = true
}

async function submitAddBackend() {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb || addBackendSubmitting.value) return
  const ip = backendForm.value.mode === 'instance'
    ? backendForm.value.selectedInstanceIp.trim()
    : backendForm.value.ipAddress.trim()
  if (!ip) {
    ElMessage.warning(isEn.value ? 'Backend IP is required' : '请选择实例或输入后端内网 IP')
    return
  }
  addBackendSubmitting.value = true
  try {
    await createOciNlbBackend({
      tenantId: tid,
      nlbId: nlb.id,
      backendSetName: addBackendSetName.value,
      ipAddress: ip,
      port: Number(backendForm.value.port),
      weight: Number(backendForm.value.weight),
    })
    addBackendOpen.value = false
    ElMessage.success(isEn.value ? 'Backend addition submitted' : '已提交添加后端节点请求')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Add failed' : '添加后端节点失败'))
  } finally {
    if (!disposed) addBackendSubmitting.value = false
  }
}

async function handleDeleteBackend(bsName: string, backendName: string) {
  const tid = tenantId.value
  const nlb = selectedNlb.value
  if (!tid || !nlb) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Remove backend "${backendName}" from "${bsName}"?` : `确认从后端集「${bsName}」移除节点「${backendName}」？`,
      isEn.value ? 'Remove Backend' : '移除后端节点',
      { type: 'warning', confirmButtonText: isEn.value ? 'Remove' : '确认移除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  try {
    await deleteOciNlbBackend({ tenantId: tid, nlbId: nlb.id, backendSetName: bsName, backendName })
    ElMessage.success(isEn.value ? 'Backend removal submitted' : '已提交移除后端节点请求')
    setTimeout(() => void refreshSelectedDetail(), 2500)
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Remove failed' : '移除节点失败'))
  }
}

watch(tenantId, () => {
  void loadOverview(false)
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <div class="rw-nlb-wrap">
    <!-- Top Banner -->
    <header class="rw-nlb-banner">
      <div class="rw-nlb-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-scale-balance" />
        </div>
        <div>
          <div class="rw-head-title-wrap">
            <h1>{{ t('redwood.nav.networkLoadBalancer') }}</h1>
            <span class="rw-pill ok">Always Free · 1x NLB</span>
          </div>
          <p class="rw-nlb-sub">
            <span>{{ isEn
              ? 'Layer-4 TCP/UDP flexible Network Load Balancer with unlimited throughput, health checks, and Reserved IP support.'
              : '管理四层网络负载均衡器（每账号免费 1 个不限带宽），支持 TCP / UDP / ANY 转发、保留公网 IP 绑定、健康检查与后端实例池。' }}</span>
            <span v-if="activeAccountLabel && overview" class="rw-meta-chip rw-mono">
              {{ activeAccountLabel }} · {{ overview.region }}
            </span>
          </p>
        </div>
      </div>

      <div class="rw-nlb-actions">
        <button type="button" class="rw-btn rw-btn-sm" :disabled="!tenantId || loading" @click="loadOverview(true)">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
        </button>
        <button
          v-if="canManage"
          type="button"
          class="rw-btn rw-btn-sm rw-btn-primary"
          :disabled="!tenantId || loading"
          @click="openCreateNlbDrawer"
        >
          <i class="i-mdi-plus" aria-hidden="true" />
          <span>{{ isEn ? 'Create NLB' : '创建 NLB' }}</span>
        </button>
      </div>
    </header>

    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-scale-balance rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a Cloud Account & Region in the top bar' : '请先在顶部导航栏选择目标租户与区域' }}</strong>
      <p>{{ isEn ? 'Network Load Balancers are scoped to a region and subnet.' : '切换顶部租户或订阅区域后将自动加载该区域的四层网络负载均衡器。' }}</p>
    </div>

    <template v-else>
      <!-- KPI Strip -->
      <section class="rw-kpi-grid">
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'NLB Quota (Always Free)' : 'NLB 数量 / 免费额度' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? `${overview.summary.totalCount} / ${overview.summary.freeLimit}` : '—' }}</div>
          <div class="rw-kpi-sub">{{ isEn ? '1 free flexible NLB per tenancy' : '每个租户可免费创建 1 个不限带宽 NLB' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Active NLBs' : '运行中 (ACTIVE)' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.activeCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? (isEn ? `${overview.summary.publicCount} public · ${overview.summary.privateCount} private` : `公网 ${overview.summary.publicCount} 个 · 私网 ${overview.summary.privateCount} 个`) : '—' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Total Listeners' : '监听器总数' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? totalListenersAndBackends.listeners : '—' }}</div>
          <div class="rw-kpi-sub">{{ isEn ? 'TCP / UDP / TCP_AND_UDP / ANY' : '支持 TCP / UDP / 全端口转发' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Backend Targets' : '后端挂载节点' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? totalListenersAndBackends.backends : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? (isEn ? `${overview.instanceTargets.length} instances available in region` : `区域内 ${overview.instanceTargets.length} 台实例可直接挂载`) : '—' }}</div>
        </article>
      </section>

      <div v-if="errorMsg" class="rw-err-banner" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ errorMsg }}</span>
        <button type="button" class="rw-btn rw-btn-xs" @click="loadOverview(true)">{{ isEn ? 'Retry' : '重试' }}</button>
      </div>

      <!-- Master-Detail Workspace -->
      <div class="rw-nlb-split">
        <!-- Left Rail: NLB List -->
        <aside class="rw-card rw-nlb-rail" v-loading="loading">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ isEn ? 'Load Balancers' : '负载均衡器列表' }}</h3>
              <span class="rw-count-badge rw-mono">{{ overview?.nlbs.length || 0 }}</span>
            </div>
          </div>

          <div class="rw-nlb-list">
            <div v-if="!loading && !(overview?.nlbs.length)" class="rw-sub-empty rw-sub-empty-col">
              <i class="i-mdi-scale-balance rw-empty-ic" aria-hidden="true" />
              <span>{{ isEn ? 'No Network Load Balancers in this region' : '当前区域暂无网络负载均衡器' }}</span>
              <button v-if="canManage" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateNlbDrawer">
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ isEn ? 'Create Free NLB' : '创建免费 NLB' }}</span>
              </button>
            </div>

            <div
              v-for="nlb in (overview?.nlbs || [])"
              :key="nlb.id"
              class="rw-nlb-item"
              :class="{ active: selectedNlb?.id === nlb.id }"
            >
              <button type="button" class="rw-nlb-main" @click="selectedNlb = nlb">
                <div class="rw-nlb-top">
                  <span class="rw-nlb-name">{{ nlb.displayName }}</span>
                  <span class="rw-pill" :class="stateTone(nlb.lifecycleState)">{{ nlb.lifecycleState }}</span>
                </div>
                <div class="rw-nlb-meta rw-mono">
                  <span>{{ nlb.ipAddresses[0]?.ipAddress || 'Pending IP' }}</span>
                  <span v-if="nlb.healthStatus" class="rw-pill" :class="stateTone(nlb.healthStatus)">{{ nlb.healthStatus }}</span>
                </div>
                <div class="rw-nlb-meta">
                  <span>{{ nlb.isPrivate ? (isEn ? 'Private' : '私网') : (isEn ? 'Public' : '公网') }}</span>
                  <span class="rw-mono">{{ nlb.listenerCount }}L · {{ nlb.backendSetCount }}BS</span>
                </div>
              </button>
              <button
                v-if="canManage"
                type="button"
                class="rw-icon-act rw-danger-act"
                :title="isEn ? 'Delete NLB' : '删除 NLB'"
                @click="handleDeleteNlb(nlb)"
              >
                <i class="i-mdi-trash-can-outline" aria-hidden="true" />
              </button>
            </div>
          </div>
        </aside>

        <!-- Right Pane: Selected NLB Detail -->
        <section class="rw-card rw-nlb-detail" v-loading="detailLoading">
          <div v-if="!selectedNlb" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-lan-connect rw-empty-ic" aria-hidden="true" />
            <span>{{ isEn ? 'Select a Network Load Balancer on the left to manage its listeners and backend sets.' : '请在左侧选择一个负载均衡器，管理监听器与后端服务器池。' }}</span>
          </div>

          <template v-else>
            <div class="rw-card-head rw-detail-head">
              <div class="rw-detail-title">
                <div class="rw-head-title-wrap">
                  <h3>{{ selectedNlb.displayName }}</h3>
                  <span class="rw-pill" :class="stateTone(selectedNlb.lifecycleState)">{{ selectedNlb.lifecycleState }}</span>
                  <span v-if="selectedNlb.healthStatus" class="rw-pill" :class="stateTone(selectedNlb.healthStatus)">
                    {{ isEn ? 'Health:' : '健康：' }} {{ selectedNlb.healthStatus }}
                  </span>
                </div>
                <div class="rw-detail-chips">
                  <RedwoodCopyValue :value="selectedNlb.id" compact :head-chars="14" :tail-chars="8" />
                  <span v-for="ip in selectedNlb.ipAddresses" :key="ip.ipAddress" class="rw-inline-kv">
                    <span class="rw-pill" :class="ip.isPublic ? 'ok' : 'neutral'">{{ ip.isPublic ? (isEn ? 'Public' : '公网') : (isEn ? 'Private' : '私网') }}</span>
                    <RedwoodCopyValue :value="ip.ipAddress" compact :head-chars="20" :tail-chars="6" />
                  </span>
                </div>
              </div>

              <div class="rw-detail-tools">
                <button type="button" class="rw-btn rw-btn-xs" :disabled="detailLoading" @click="refreshSelectedDetail">
                  <i class="i-mdi-refresh" :class="{ 'rw-spin': detailLoading }" aria-hidden="true" />
                  <span>{{ isEn ? 'Refresh' : '刷新详情' }}</span>
                </button>
                <button
                  v-if="canManage && activeTab === 'listeners'"
                  type="button"
                  class="rw-btn rw-btn-xs rw-btn-primary"
                  @click="openCreateListenerDrawer"
                >
                  <i class="i-mdi-plus" aria-hidden="true" />
                  <span>{{ isEn ? 'Add Listener' : '添加监听器' }}</span>
                </button>
                <button
                  v-if="canManage && activeTab === 'backendSets'"
                  type="button"
                  class="rw-btn rw-btn-xs rw-btn-primary"
                  @click="openCreateBsDrawer"
                >
                  <i class="i-mdi-plus" aria-hidden="true" />
                  <span>{{ isEn ? 'Create Backend Set' : '新建后端集' }}</span>
                </button>
              </div>
            </div>

            <!-- Underline Tabs -->
            <div class="rw-tabs" role="tablist">
              <button type="button" class="rw-tab" :class="{ active: activeTab === 'listeners' }" @click="activeTab = 'listeners'">
                <span>{{ isEn ? 'Listeners' : '监听器 (Listeners)' }}</span>
                <span class="rw-tab-cnt rw-mono">{{ selectedNlb.listeners.length }}</span>
              </button>
              <button type="button" class="rw-tab" :class="{ active: activeTab === 'backendSets' }" @click="activeTab = 'backendSets'">
                <span>{{ isEn ? 'Backend Sets & Backends' : '后端集与服务器池 (Backend Sets)' }}</span>
                <span class="rw-tab-cnt rw-mono">{{ selectedNlb.backendSets.length }}</span>
              </button>
            </div>

            <!-- Listeners Table -->
            <div v-if="activeTab === 'listeners'" class="rw-tab-body">
              <div v-if="!selectedNlb.listeners.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
                <i class="i-mdi-ear-hearing rw-empty-ic" aria-hidden="true" />
                <span>{{ isEn ? 'No listeners configured yet. Create a Backend Set first, then add a Listener.' : '暂无监听器。建议先创建后端集并挂载实例，再添加监听器转发流量。' }}</span>
                <div class="rw-empty-btns">
                  <button v-if="canManage && !selectedNlb.backendSets.length" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="activeTab = 'backendSets'; openCreateBsDrawer()">
                    {{ isEn ? '1. Create Backend Set' : '1. 先新建后端集' }}
                  </button>
                  <button v-if="canManage && selectedNlb.backendSets.length" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateListenerDrawer">
                    {{ isEn ? 'Add Listener' : '添加监听器' }}
                  </button>
                </div>
              </div>

              <div v-else class="rw-table-wrap">
                <table class="rw-data-table">
                  <thead>
                    <tr>
                      <th>{{ isEn ? 'Listener Name' : '监听器名称' }}</th>
                      <th>{{ isEn ? 'Protocol' : '协议' }}</th>
                      <th>{{ isEn ? 'Port' : '监听端口' }}</th>
                      <th>{{ isEn ? 'Backend Set' : '关联后端集' }}</th>
                      <th v-if="canManage" class="act">{{ isEn ? 'Actions' : '操作' }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="l in selectedNlb.listeners" :key="l.name">
                      <td class="rw-mono rw-strong">{{ l.name }}</td>
                      <td><span class="rw-pill">{{ l.protocol }}</span></td>
                      <td class="rw-mono">{{ l.port === 0 ? (isEn ? '0 (Any Port)' : '0（全端口）') : l.port }}</td>
                      <td class="rw-mono">{{ l.defaultBackendSetName }}</td>
                      <td v-if="canManage" class="act">
                        <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" @click="handleDeleteListener(l.name)">
                          {{ isEn ? 'Delete' : '删除' }}
                        </button>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Backend Sets & Backends -->
            <div v-else class="rw-tab-body rw-bs-body">
              <div v-if="!selectedNlb.backendSets.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
                <i class="i-mdi-server-network rw-empty-ic" aria-hidden="true" />
                <span>{{ isEn ? 'No backend sets configured yet.' : '暂无后端集，点击右上角「新建后端集」开始配置健康检查与后端实例。' }}</span>
              </div>

              <div v-else class="rw-bs-stack">
                <article v-for="bs in selectedNlb.backendSets" :key="bs.name" class="rw-bs-card">
                  <div class="rw-bs-head">
                    <div>
                      <div class="rw-head-title-wrap">
                        <strong class="rw-mono">{{ bs.name }}</strong>
                        <span class="rw-pill">{{ bs.policy }}</span>
                        <span v-if="bs.isPreserveSource" class="rw-pill ok">{{ isEn ? 'Preserve Source IP' : '保留源 IP' }}</span>
                      </div>
                      <div v-if="bs.healthChecker" class="rw-bs-sub rw-mono">
                        {{ isEn ? 'Health Check:' : '健康检查：' }}
                        {{ bs.healthChecker.protocol }}:{{ bs.healthChecker.port }}
                        <template v-if="bs.healthChecker.urlPath"> ({{ bs.healthChecker.urlPath }})</template>
                        · {{ (bs.healthChecker.intervalInMillis || 10000) / 1000 }}s
                      </div>
                    </div>
                    <div v-if="canManage" class="rw-row-acts">
                      <button type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="openAddBackendDrawer(bs.name)">
                        <i class="i-mdi-server-plus" aria-hidden="true" />
                        <span>{{ isEn ? 'Add Backend' : '添加后端节点' }}</span>
                      </button>
                      <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" @click="handleDeleteBs(bs.name)">
                        <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                      </button>
                    </div>
                  </div>

                  <div v-if="!bs.backends.length" class="rw-bs-empty">
                    {{ isEn ? 'No backend servers attached to this backend set.' : '该后端集尚未挂载任何后端节点。' }}
                  </div>
                  <table v-else class="rw-data-table rw-compact-table">
                    <thead>
                      <tr>
                        <th>{{ isEn ? 'Backend Name' : '节点名称' }}</th>
                        <th>{{ isEn ? 'IP Address' : '内网 IP' }}</th>
                        <th>{{ isEn ? 'Port' : '端口' }}</th>
                        <th>{{ isEn ? 'Weight' : '权重' }}</th>
                        <th v-if="canManage" class="act">{{ isEn ? 'Actions' : '操作' }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="b in bs.backends" :key="b.name">
                        <td class="rw-mono">{{ b.name }}</td>
                        <td class="rw-mono">{{ b.ipAddress || '—' }}</td>
                        <td class="rw-mono">{{ b.port }}</td>
                        <td class="rw-mono">{{ b.weight }}</td>
                        <td v-if="canManage" class="act">
                          <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" @click="handleDeleteBackend(bs.name, b.name)">
                            {{ isEn ? 'Remove' : '移除' }}
                          </button>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </article>
              </div>
            </div>
          </template>
        </section>
      </div>
    </template>

    <!-- Drawer 1: Create NLB -->
    <el-drawer v-model="createNlbOpen" direction="rtl" size="480px" append-to-body :title="isEn ? 'Create Network Load Balancer' : '创建四层网络负载均衡器 (NLB)'">
      <form class="rw-drawer-form" @submit.prevent="submitCreateNlb">
        <div class="rw-field">
          <label>{{ isEn ? 'Display Name *' : '负载均衡器名称 *' }}</label>
          <el-input v-model="nlbForm.displayName" :disabled="createNlbSubmitting" placeholder="free-nlb" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Visibility' : '访问类型' }}</label>
          <el-radio-group v-model="nlbForm.isPrivate" :disabled="createNlbSubmitting">
            <el-radio :value="false">{{ isEn ? 'Public (Internet-facing)' : '公网 (Public)' }}</el-radio>
            <el-radio :value="true">{{ isEn ? 'Private (Internal VCN only)' : '私网 (Private)' }}</el-radio>
          </el-radio-group>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Subnet *' : '所在子网 *' }}</label>
          <el-select v-model="nlbForm.subnetId" filterable style="width: 100%" :disabled="createNlbSubmitting">
            <el-option
              v-for="s in (overview?.subnets || [])"
              :key="s.id"
              :value="s.id"
              :label="`${s.displayName} (${s.cidrBlock} · ${s.isPublic ? (isEn ? 'Public' : '公有') : (isEn ? 'Private' : '私有')})`"
            />
          </el-select>
        </div>
        <div v-if="!nlbForm.isPrivate" class="rw-field">
          <label>{{ isEn ? 'Reserved Public IP (optional)' : '绑定保留公网 IP（可选，留空自动分配临时 IP）' }}</label>
          <el-select v-model="nlbForm.reservedIpId" clearable style="width: 100%" :disabled="createNlbSubmitting" :placeholder="isEn ? 'Auto-assign ephemeral IP' : '自动分配公网 IP'">
            <el-option
              v-for="ip in (overview?.reservedIps || [])"
              :key="ip.id"
              :value="ip.id"
              :label="`${ip.ipAddress} (${ip.displayName})`"
            />
          </el-select>
        </div>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="createNlbSubmitting" @click="createNlbOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="createNlbSubmitting">
            {{ createNlbSubmitting ? (isEn ? 'Creating…' : '提交中…') : (isEn ? 'Create NLB' : '确认创建') }}
          </button>
        </div>
      </form>
    </el-drawer>

    <!-- Drawer 2: Create Backend Set -->
    <el-drawer v-model="createBsOpen" direction="rtl" size="480px" append-to-body :title="isEn ? 'Create Backend Set' : '新建后端集 (Backend Set)'">
      <form class="rw-drawer-form" @submit.prevent="submitCreateBs">
        <div class="rw-field">
          <label>{{ isEn ? 'Backend Set Name *' : '后端集名称 *' }}</label>
          <el-input v-model="bsForm.name" :disabled="createBsSubmitting" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Load Balancing Policy' : '负载分发策略' }}</label>
          <el-select v-model="bsForm.policy" style="width: 100%">
            <el-option value="FIVE_TUPLE" label="5-Tuple Hash (Src/Dst IP + Port + Proto)" />
            <el-option value="THREE_TUPLE" label="3-Tuple Hash (Src/Dst IP + Proto)" />
            <el-option value="TWO_TUPLE" label="2-Tuple Hash (Src/Dst IP)" />
          </el-select>
        </div>
        <div class="rw-field rw-switch-field">
          <label>{{ isEn ? 'Preserve Source IP' : '透传客户端真实源 IP' }}</label>
          <el-switch v-model="bsForm.isPreserveSource" />
        </div>
        <div class="rw-form-row">
          <div class="rw-field">
            <label>{{ isEn ? 'Health Check Protocol' : '健康检查协议' }}</label>
            <el-select v-model="bsForm.healthProtocol" style="width: 100%">
              <el-option value="TCP" label="TCP" />
              <el-option value="HTTP" label="HTTP" />
              <el-option value="HTTPS" label="HTTPS" />
              <el-option value="UDP" label="UDP" />
            </el-select>
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'Health Port' : '检查端口' }}</label>
            <el-input-number v-model="bsForm.healthPort" :min="0" :max="65535" style="width: 100%" />
          </div>
        </div>
        <div v-if="bsForm.healthProtocol === 'HTTP' || bsForm.healthProtocol === 'HTTPS'" class="rw-field">
          <label>{{ isEn ? 'URL Path' : 'HTTP 检查路径' }}</label>
          <el-input v-model="bsForm.healthUrlPath" placeholder="/" />
        </div>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="createBsSubmitting" @click="createBsOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="createBsSubmitting">
            {{ createBsSubmitting ? (isEn ? 'Creating…' : '提交中…') : (isEn ? 'Create' : '确认创建') }}
          </button>
        </div>
      </form>
    </el-drawer>

    <!-- Drawer 3: Create Listener -->
    <el-drawer v-model="createListenerOpen" direction="rtl" size="460px" append-to-body :title="isEn ? 'Add Listener' : '添加监听器 (Listener)'">
      <form class="rw-drawer-form" @submit.prevent="submitCreateListener">
        <div class="rw-field">
          <label>{{ isEn ? 'Listener Name *' : '监听器名称 *' }}</label>
          <el-input v-model="listenerForm.name" :disabled="createListenerSubmitting" />
        </div>
        <div class="rw-form-row">
          <div class="rw-field">
            <label>{{ isEn ? 'Protocol' : '转发协议' }}</label>
            <el-select v-model="listenerForm.protocol" style="width: 100%">
              <el-option value="TCP" label="TCP" />
              <el-option value="UDP" label="UDP" />
              <el-option value="TCP_AND_UDP" label="TCP & UDP" />
              <el-option value="ANY" label="ANY (All Protocols)" />
            </el-select>
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'Port (0 for ANY)' : '监听端口 (ANY 可填 0)' }}</label>
            <el-input-number v-model="listenerForm.port" :min="0" :max="65535" style="width: 100%" />
          </div>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Target Backend Set *' : '关联后端集 *' }}</label>
          <el-select v-model="listenerForm.defaultBackendSetName" style="width: 100%">
            <el-option v-for="bs in (selectedNlb?.backendSets || [])" :key="bs.name" :value="bs.name" :label="bs.name" />
          </el-select>
        </div>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="createListenerSubmitting" @click="createListenerOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="createListenerSubmitting">
            {{ createListenerSubmitting ? (isEn ? 'Submitting…' : '提交中…') : (isEn ? 'Add Listener' : '确认添加') }}
          </button>
        </div>
      </form>
    </el-drawer>

    <!-- Drawer 4: Add Backend -->
    <el-drawer v-model="addBackendOpen" direction="rtl" size="460px" append-to-body :title="isEn ? `Add Backend to ${addBackendSetName}` : `添加后端节点 · ${addBackendSetName}`">
      <form class="rw-drawer-form" @submit.prevent="submitAddBackend">
        <div class="rw-field">
          <label>{{ isEn ? 'Target Mode' : '选择方式' }}</label>
          <el-radio-group v-model="backendForm.mode">
            <el-radio value="instance">{{ isEn ? 'Select Region Instance' : '从当前区域实例选择' }}</el-radio>
            <el-radio value="manual">{{ isEn ? 'Manual Private IP' : '手动填写内网 IP' }}</el-radio>
          </el-radio-group>
        </div>
        <div v-if="backendForm.mode === 'instance'" class="rw-field">
          <label>{{ isEn ? 'Instance *' : '目标实例 *' }}</label>
          <el-select v-model="backendForm.selectedInstanceIp" filterable style="width: 100%">
            <el-option
              v-for="inst in (overview?.instanceTargets || [])"
              :key="`${inst.instanceId}-${inst.privateIp}`"
              :value="inst.privateIp"
              :label="`${inst.displayName} (${inst.privateIp}${inst.publicIp ? ' / ' + inst.publicIp : ''})`"
            />
          </el-select>
        </div>
        <div v-else class="rw-field">
          <label>{{ isEn ? 'Backend Private IP *' : '后端内网 IP *' }}</label>
          <el-input v-model="backendForm.ipAddress" placeholder="10.0.0.10" />
        </div>
        <div class="rw-form-row">
          <div class="rw-field">
            <label>{{ isEn ? 'Backend Port *' : '后端服务端口 *' }}</label>
            <el-input-number v-model="backendForm.port" :min="0" :max="65535" style="width: 100%" />
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'Weight (1-100)' : '权重 (1-100)' }}</label>
            <el-input-number v-model="backendForm.weight" :min="1" :max="100" style="width: 100%" />
          </div>
        </div>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn rw-btn-sm" :disabled="addBackendSubmitting" @click="addBackendOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="addBackendSubmitting">
            {{ addBackendSubmitting ? (isEn ? 'Submitting…' : '提交中…') : (isEn ? 'Add Backend' : '确认添加') }}
          </button>
        </div>
      </form>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-nlb-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-nlb-banner {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
}
.rw-nlb-title-group { display: flex; align-items: flex-start; gap: 14px; min-width: 0; flex: 1; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-nlb-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-nlb-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; line-height: 1.5; }
.rw-meta-chip {
  display: inline-flex; align-items: center; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-nlb-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card { padding: 14px 16px; border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface); display: flex; flex-direction: column; gap: 6px; }
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.rw-err-banner {
  display: flex; align-items: center; gap: 8px; padding: 10px 14px; border-radius: 4px;
  border: 1px solid rgba(196, 54, 37, 0.3); background: rgba(196, 54, 37, 0.06); color: #c43625; font-size: 13px;
}
.rw-err-banner > span { flex: 1; }

.rw-card { border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface); display: flex; flex-direction: column; min-width: 0; overflow: hidden; }
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 48px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); }

.rw-nlb-split { display: grid; grid-template-columns: 320px minmax(0, 1fr); gap: 16px; align-items: stretch; min-height: 460px; }
.rw-card-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner); }
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; flex-wrap: wrap; min-width: 0; }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-count-badge { padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600; }

.rw-nlb-list { flex: 1; overflow-y: auto; max-height: 540px; }
.rw-nlb-item { display: flex; align-items: center; border-bottom: 1px solid var(--rw-divider); border-left: 3px solid transparent; transition: background-color 140ms ease; }
.rw-nlb-item:hover { background: var(--rw-hover); }
.rw-nlb-item.active { background: var(--rw-pine-bg); border-left-color: var(--rw-pine); }
.rw-nlb-main { flex: 1; min-width: 0; padding: 11px 12px; border: 0; background: transparent; text-align: left; cursor: pointer; display: flex; flex-direction: column; gap: 5px; }
.rw-nlb-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-nlb-name { font-size: 13.5px; font-weight: 600; color: var(--rw-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-nlb-meta { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 11.5px; color: var(--rw-text-muted); }

.rw-detail-title { display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.rw-detail-chips { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; font-size: 12px; }
.rw-inline-kv { display: inline-flex; align-items: center; gap: 5px; }
.rw-detail-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-tabs { display: flex; align-items: center; gap: 4px; padding: 0 16px; border-bottom: 1px solid var(--rw-border); background: var(--rw-surface); }
.rw-tab {
  display: inline-flex; align-items: center; gap: 6px; padding: 10px 12px; border: 0; border-bottom: 2px solid transparent;
  background: transparent; color: var(--rw-text-2); font: inherit; font-size: 13px; font-weight: 600; cursor: pointer;
}
.rw-tab.active { color: var(--rw-pine); border-bottom-color: var(--rw-pine); }
.rw-tab-cnt { padding: 0 6px; border-radius: 999px; font-size: 11px; line-height: 18px; background: var(--rw-banner); border: 1px solid var(--rw-border); }

.rw-tab-body { flex: 1; display: flex; flex-direction: column; }
.rw-bs-body { padding: 16px; }
.rw-bs-stack { display: flex; flex-direction: column; gap: 14px; }
.rw-bs-card { border: 1px solid var(--rw-border); border-radius: 6px; overflow: hidden; background: var(--rw-surface); }
.rw-bs-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; padding: 12px 14px; background: var(--rw-banner); border-bottom: 1px solid var(--rw-divider); }
.rw-bs-sub { font-size: 12px; color: var(--rw-text-muted); margin-top: 4px; }
.rw-bs-empty { padding: 18px 14px; font-size: 12.5px; color: var(--rw-text-muted); text-align: center; }

.rw-table-wrap { flex: 1; overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th { text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-2); border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap; }
.rw-data-table td { padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-compact-table th, .rw-compact-table td { padding: 8px 14px; font-size: 12.5px; }
.rw-strong { font-weight: 600; }
.rw-row-acts { display: inline-flex; align-items: center; gap: 6px; }

.rw-pill { display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600; white-space: nowrap; border: 1px solid var(--rw-border); background: var(--rw-surface); color: var(--rw-text-2); }
.rw-pill.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-pill.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-pill.danger { border-color: rgba(196, 54, 37, 0.35); background: rgba(196, 54, 37, 0.1); color: #c43625; }

.rw-btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text); font: inherit; font-weight: 600; cursor: pointer; white-space: nowrap; }
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 32px; padding: 0 12px; font-size: 13px; }
.rw-btn-xs { height: 26px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }
.rw-btn-pine-outline { border-color: var(--rw-pine-border); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-btn-danger-outline { border-color: rgba(196, 54, 37, 0.35); color: #c43625; }
.rw-btn-danger-outline:hover:not(:disabled) { background: rgba(196, 54, 37, 0.08); border-color: #c43625; }

.rw-icon-act { width: 28px; height: 28px; display: grid; place-items: center; margin-right: 6px; border: 0; border-radius: 4px; background: transparent; color: var(--rw-text-muted); cursor: pointer; }
.rw-danger-act:hover { color: #c43625; background: rgba(196, 54, 37, 0.08); }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; flex: 1; }
.rw-sub-empty-col { flex-direction: column; gap: 10px; text-align: center; }
.rw-empty-lg { padding: 48px 18px; }
.rw-empty-ic { font-size: 32px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-empty-btns { display: flex; gap: 8px; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-drawer-form { display: flex; flex-direction: column; gap: 16px; }
.rw-form-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field label { font-size: 13px; font-weight: 600; color: var(--rw-text); }
.rw-switch-field { flex-direction: row; align-items: center; justify-content: space-between; }
.rw-drawer-foot { display: flex; align-items: center; justify-content: flex-end; gap: 8px; padding-top: 12px; border-top: 1px solid var(--rw-divider); }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-nlb-split { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
