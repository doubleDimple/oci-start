<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listHealthGuardTenants,
  listTenantRegionOptions,
  type HealthGuardTenantOption,
} from '@/api/ociHealthGuard'
import {
  addOciDnsRecord,
  addOciLbBackend,
  createOciAdb,
  createOciDnsZone,
  createOciLoadBalancer,
  deleteOciAdb,
  deleteOciDnsRecord,
  deleteOciDnsZone,
  deleteOciLoadBalancer,
  getOciAdbOverview,
  getOciDnsZoneRecords,
  getOciLoadBalancerOverview,
  listOciDnsZones,
  removeOciLbBackend,
  restartOciAdb,
  startOciAdb,
  stopOciAdb,
  type OciAutonomousDbItem,
  type OciAutonomousDbOverview,
  type OciDnsRecordItem,
  type OciDnsZoneItem,
  type OciDnsZoneRecordsResponse,
  type OciDnsZonesOverview,
  type OciLoadBalancerItem,
  type OciLoadBalancerOverview,
} from '@/api/ociCloudServices'
import { isRedwoodSkin } from '@/composables/useUiSkin'
import { accountDisplayName, useRedwoodScopeStore } from '@/skins/oci-redwood/stores/useRedwoodScope'
import GovernanceHintButton from './components/GovernanceHintButton.vue'

type TabKey = 'loadBalancer' | 'dns' | 'adb'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()

const activeTab = ref<TabKey>('loadBalancer')
const tabKeys: TabKey[] = ['loadBalancer', 'dns', 'adb']

// ---- Tenant selection ----
const parentTenants = ref<HealthGuardTenantOption[]>([])
const regionOptions = ref<HealthGuardTenantOption[]>([])
const selectedParentId = ref('')
const selectedLocalTenantId = ref('')
const tenantsLoading = ref(false)

const effectiveTenantId = computed(() => {
  if (isRedwoodSkin.value && scope.effectiveTenantId) {
    return scope.effectiveTenantId
  }
  if (selectedLocalTenantId.value) {
    return selectedLocalTenantId.value
  }
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const redwoodAccountTag = computed(() => {
  if (!isRedwoodSkin.value || !scope.activeAccount) return ''
  return accountDisplayName(scope.activeAccount)
})

const tabList = computed(() => [
  { key: 'loadBalancer' as TabKey, label: t('cloudServices.tabs.loadBalancer'), icon: 'i-mdi-scale-balance' },
  { key: 'dns' as TabKey, label: t('cloudServices.tabs.dns'), icon: 'i-mdi-dns-outline' },
  { key: 'adb' as TabKey, label: t('cloudServices.tabs.adb'), icon: 'i-mdi-database-check-outline' },
])

let disposed = false
let lbSeq = 0
let dnsSeq = 0
let adbSeq = 0

// ---- 1. Flexible LB state ----
const lbLoading = ref(false)
const lbError = ref('')
const lbOverview = ref<OciLoadBalancerOverview | null>(null)
const lbMutatingId = ref('')
const createLbOpen = ref(false)
const createLbSubmitting = ref(false)
const lbForm = ref({
  displayName: '',
  selectedSubnets: [] as string[],
  manualSubnets: '',
  isPrivate: false,
  minBandwidthMbps: 10,
  maxBandwidthMbps: 10,
  listenerPort: 80,
  listenerProtocol: 'HTTP',
  backendIp: '',
  backendPort: 80,
  healthCheckPath: '/',
})

const backendsDrawerOpen = ref(false)
const activeLbForBackends = ref<OciLoadBalancerItem | null>(null)
const backendSubmitting = ref(false)
const newBackendForm = ref({
  backendSetName: '',
  ipAddress: '',
  port: 80,
  weight: 1,
})

// ---- 2. OCI DNS state ----
const dnsLoading = ref(false)
const dnsError = ref('')
const dnsOverview = ref<OciDnsZonesOverview | null>(null)
const createZoneOpen = ref(false)
const createZoneSubmitting = ref(false)
const newZoneName = ref('')

const recordsDrawerOpen = ref(false)
const recordsLoading = ref(false)
const activeZone = ref<OciDnsZoneItem | null>(null)
const zoneRecordsData = ref<OciDnsZoneRecordsResponse | null>(null)
const recordRtypeFilter = ref('ALL')
const recordKeyword = ref('')

const addRecordOpen = ref(false)
const addRecordSubmitting = ref(false)
const recordForm = ref({
  domain: '@',
  rtype: 'A',
  ttl: 300,
  rdata: '',
})

const dnsRtypes = ['A', 'AAAA', 'CNAME', 'TXT', 'MX', 'NS', 'SRV', 'CAA']

// ---- 3. Autonomous DB state ----
const adbLoading = ref(false)
const adbError = ref('')
const adbOverview = ref<OciAutonomousDbOverview | null>(null)
const adbMutatingId = ref('')
const createAdbOpen = ref(false)
const createAdbSubmitting = ref(false)
const adbForm = ref({
  displayName: '',
  dbName: '',
  dbWorkload: 'OLTP',
  adminPassword: '',
  isFreeTier: true,
  isMtlsConnectionRequired: true,
})

const connDrawerOpen = ref(false)
const activeAdbForConn = ref<OciAutonomousDbItem | null>(null)

// ---- Helpers ----
function formatDate(value: string | null | undefined): string {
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

async function copyText(value: string | null | undefined) {
  if (!value) return
  try {
    await navigator.clipboard.writeText(value)
    ElMessage.success(t('cloudServices.copied'))
  } catch {
    ElMessage.error(t('cloudServices.copyFailed'))
  }
}

function selectTab(key: TabKey) {
  activeTab.value = key
  const tabEl = document.getElementById(`cs-tab-${key}`)
  tabEl?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  void loadTabData(key)
}

function handleTabKeydown(event: KeyboardEvent, idx: number) {
  let nextIdx = idx
  if (event.key === 'ArrowRight') nextIdx = (idx + 1) % tabKeys.length
  else if (event.key === 'ArrowLeft') nextIdx = (idx - 1 + tabKeys.length) % tabKeys.length
  else if (event.key === 'Home') nextIdx = 0
  else if (event.key === 'End') nextIdx = tabKeys.length - 1
  else return
  event.preventDefault()
  const nextKey = tabKeys[nextIdx]!
  const target = document.getElementById(`cs-tab-${nextKey}`)
  target?.focus()
}

// ---- Tenant Selector ----
async function initTenantOptions() {
  tenantsLoading.value = true
  try {
    const parents = await listHealthGuardTenants()
    if (disposed) return
    parentTenants.value = parents
    const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
    if (q) {
      selectedLocalTenantId.value = q
      const matched = parents.find(p => p.id === q)
      if (matched) {
        selectedParentId.value = matched.id
        await loadRegionOptions(matched.id, q)
      }
    } else if (parents.length > 0 && !isRedwoodSkin.value) {
      selectedParentId.value = parents[0]!.id
      selectedLocalTenantId.value = parents[0]!.id
      await loadRegionOptions(parents[0]!.id, parents[0]!.id)
    }
  } catch {
    // Fallback
  } finally {
    if (!disposed) tenantsLoading.value = false
  }
}

async function loadRegionOptions(parentId: string, preferredId?: string) {
  if (!parentId) {
    regionOptions.value = []
    return
  }
  try {
    const regions = await listTenantRegionOptions(parentId)
    if (disposed) return
    regionOptions.value = regions
    if (preferredId && regions.some(r => r.id === preferredId)) {
      selectedLocalTenantId.value = preferredId
    } else if (regions.length > 0) {
      const home = regions.find(r => r.isHomeRegion) || regions[0]!
      selectedLocalTenantId.value = home.id
    } else {
      selectedLocalTenantId.value = parentId
    }
  } catch {
    regionOptions.value = []
    selectedLocalTenantId.value = parentId
  }
}

function handleParentTenantChange(parentId: string) {
  selectedParentId.value = parentId
  selectedLocalTenantId.value = parentId
  void loadRegionOptions(parentId, parentId)
}

function handleRegionTenantChange(tenantId: string) {
  selectedLocalTenantId.value = tenantId
}

// ---- Loaders ----
async function loadLoadBalancers() {
  const tid = effectiveTenantId.value
  if (!tid) {
    lbOverview.value = null
    return
  }
  const current = ++lbSeq
  lbLoading.value = true
  lbError.value = ''
  try {
    const data = await getOciLoadBalancerOverview(tid)
    if (disposed || current !== lbSeq) return
    lbOverview.value = data
    if (activeLbForBackends.value) {
      const refreshed = data.loadBalancers.find(l => l.id === activeLbForBackends.value?.id)
      if (refreshed) activeLbForBackends.value = refreshed
    }
  } catch (err: unknown) {
    if (disposed || current !== lbSeq) return
    lbError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === lbSeq) lbLoading.value = false
  }
}

async function loadDnsZones() {
  const tid = effectiveTenantId.value
  if (!tid) {
    dnsOverview.value = null
    return
  }
  const current = ++dnsSeq
  dnsLoading.value = true
  dnsError.value = ''
  try {
    const data = await listOciDnsZones(tid)
    if (disposed || current !== dnsSeq) return
    dnsOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== dnsSeq) return
    dnsError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === dnsSeq) dnsLoading.value = false
  }
}

async function loadAdb() {
  const tid = effectiveTenantId.value
  if (!tid) {
    adbOverview.value = null
    return
  }
  const current = ++adbSeq
  adbLoading.value = true
  adbError.value = ''
  try {
    const data = await getOciAdbOverview(tid)
    if (disposed || current !== adbSeq) return
    adbOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== adbSeq) return
    adbError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === adbSeq) adbLoading.value = false
  }
}

async function loadTabData(tab: TabKey) {
  if (!effectiveTenantId.value) return
  if (tab === 'loadBalancer') await loadLoadBalancers()
  else if (tab === 'dns') await loadDnsZones()
  else if (tab === 'adb') await loadAdb()
}

function handleRefreshActive() {
  void loadTabData(activeTab.value)
}

// ---- 1. LB Actions ----
function lbHealthTone(status: string): string {
  const u = (status || '').toUpperCase()
  if (u === 'OK') return 'ok'
  if (u === 'WARNING') return 'warn'
  if (u === 'CRITICAL') return 'danger'
  return 'neutral'
}

function openCreateLbDialog() {
  const publicSubnet = lbOverview.value?.candidateSubnets.find(s => s.isPublic)
  lbForm.value = {
    displayName: '',
    selectedSubnets: publicSubnet ? [publicSubnet.id] : [],
    manualSubnets: '',
    isPrivate: false,
    minBandwidthMbps: 10,
    maxBandwidthMbps: 10,
    listenerPort: 80,
    listenerProtocol: 'HTTP',
    backendIp: '',
    backendPort: 80,
    healthCheckPath: '/',
  }
  createLbOpen.value = true
}

async function submitCreateLb() {
  const tid = effectiveTenantId.value
  if (!tid) return
  const manual = lbForm.value.manualSubnets
    .split(/[\n,\s]+/)
    .map(s => s.trim())
    .filter(Boolean)
  const subnets = Array.from(new Set([...lbForm.value.selectedSubnets, ...manual]))
  if (!lbForm.value.displayName.trim() || subnets.length === 0) {
    ElMessage.warning(t('cloudServices.lb.requiredField'))
    return
  }
  createLbSubmitting.value = true
  try {
    await createOciLoadBalancer({
      tenantId: tid,
      displayName: lbForm.value.displayName.trim(),
      subnetIds: subnets,
      isPrivate: lbForm.value.isPrivate,
      minBandwidthMbps: lbForm.value.minBandwidthMbps,
      maxBandwidthMbps: lbForm.value.maxBandwidthMbps,
      listenerPort: lbForm.value.listenerPort,
      listenerProtocol: lbForm.value.listenerProtocol,
      backendIp: lbForm.value.backendIp.trim() || undefined,
      backendPort: lbForm.value.backendPort,
      healthCheckPath: lbForm.value.healthCheckPath.trim() || '/',
    })
    ElMessage.success(t('cloudServices.lb.createSuccess'))
    createLbOpen.value = false
    void loadLoadBalancers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    createLbSubmitting.value = false
  }
}

function openBackendsDrawer(lb: OciLoadBalancerItem) {
  activeLbForBackends.value = lb
  newBackendForm.value = {
    backendSetName: lb.backendSets[0]?.name || '',
    ipAddress: '',
    port: 80,
    weight: 1,
  }
  backendsDrawerOpen.value = true
}

async function submitAddBackend() {
  const tid = effectiveTenantId.value
  const lb = activeLbForBackends.value
  if (!tid || !lb) return
  if (!newBackendForm.value.backendSetName || !newBackendForm.value.ipAddress.trim()) {
    ElMessage.warning(t('cloudServices.lb.requiredField'))
    return
  }
  backendSubmitting.value = true
  try {
    const res = await addOciLbBackend({
      tenantId: tid,
      loadBalancerId: lb.id,
      backendSetName: newBackendForm.value.backendSetName,
      ipAddress: newBackendForm.value.ipAddress.trim(),
      port: newBackendForm.value.port,
      weight: newBackendForm.value.weight,
    })
    ElMessage.success(t('cloudServices.lb.addBackendSuccess', { name: res.backendName }))
    newBackendForm.value.ipAddress = ''
    void loadLoadBalancers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    backendSubmitting.value = false
  }
}

async function handleRemoveBackend(backendSetName: string, backendName: string) {
  const tid = effectiveTenantId.value
  const lb = activeLbForBackends.value
  if (!tid || !lb) return
  try {
    await ElMessageBox.confirm(
      t('cloudServices.lb.removeBackendConfirm', { bs: backendSetName, name: backendName }),
      t('cloudServices.lb.deleteBtn'),
      { type: 'warning', confirmButtonText: t('cloudServices.lb.deleteBtn'), cancelButtonText: t('cloudServices.cancel') },
    )
  } catch {
    return
  }
  try {
    await removeOciLbBackend({
      tenantId: tid,
      loadBalancerId: lb.id,
      backendSetName,
      backendName,
    })
    ElMessage.success(t('cloudServices.lb.removeBackendSuccess'))
    void loadLoadBalancers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

async function handleDeleteLb(lb: OciLoadBalancerItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('cloudServices.lb.deleteConfirm', { name: lb.displayName }),
      t('cloudServices.lb.deleteBtn'),
      { type: 'warning', confirmButtonText: t('cloudServices.lb.deleteBtn'), cancelButtonText: t('cloudServices.cancel') },
    )
  } catch {
    return
  }
  lbMutatingId.value = lb.id
  try {
    await deleteOciLoadBalancer(tid, lb.id)
    ElMessage.success(t('cloudServices.lb.deleteSuccess'))
    void loadLoadBalancers()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    lbMutatingId.value = ''
  }
}

// ---- 2. DNS Actions ----
function openCreateZoneDialog() {
  newZoneName.value = ''
  createZoneOpen.value = true
}

async function submitCreateZone() {
  const tid = effectiveTenantId.value
  if (!tid || !newZoneName.value.trim()) {
    ElMessage.warning(t('cloudServices.lb.requiredField'))
    return
  }
  createZoneSubmitting.value = true
  try {
    const created = await createOciDnsZone(tid, newZoneName.value.trim())
    ElMessage.success(t('cloudServices.dns.zoneCreated', { name: created.name }))
    createZoneOpen.value = false
    void loadDnsZones()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    createZoneSubmitting.value = false
  }
}

async function handleDeleteZone(zone: OciDnsZoneItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('cloudServices.dns.deleteZoneConfirm', { name: zone.name }),
      t('cloudServices.dns.deleteZone'),
      { type: 'warning', confirmButtonText: t('cloudServices.dns.deleteZone'), cancelButtonText: t('cloudServices.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciDnsZone(tid, zone.id || zone.name)
    ElMessage.success(t('cloudServices.dns.deleteZoneSuccess'))
    void loadDnsZones()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

async function openZoneRecordsDrawer(zone: OciDnsZoneItem) {
  activeZone.value = zone
  recordRtypeFilter.value = 'ALL'
  recordKeyword.value = ''
  recordsDrawerOpen.value = true
  await loadZoneRecords()
}

async function loadZoneRecords() {
  const tid = effectiveTenantId.value
  const zone = activeZone.value
  if (!tid || !zone) return
  recordsLoading.value = true
  try {
    const data = await getOciDnsZoneRecords(
      tid,
      zone.id || zone.name,
      recordRtypeFilter.value,
      recordKeyword.value.trim(),
    )
    if (!disposed) zoneRecordsData.value = data
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    if (!disposed) recordsLoading.value = false
  }
}

function openAddRecordDialog() {
  recordForm.value = { domain: '@', rtype: 'A', ttl: 300, rdata: '' }
  addRecordOpen.value = true
}

async function submitAddRecord() {
  const tid = effectiveTenantId.value
  const zone = activeZone.value
  if (!tid || !zone) return
  if (!recordForm.value.rdata.trim()) {
    ElMessage.warning(t('cloudServices.lb.requiredField'))
    return
  }
  addRecordSubmitting.value = true
  try {
    await addOciDnsRecord({
      tenantId: tid,
      zoneNameOrId: zone.id || zone.name,
      zoneName: zone.name,
      domain: recordForm.value.domain.trim() || '@',
      rtype: recordForm.value.rtype,
      ttl: recordForm.value.ttl,
      rdata: recordForm.value.rdata.trim(),
    })
    ElMessage.success(t('cloudServices.dns.addRecordSuccess'))
    addRecordOpen.value = false
    void loadZoneRecords()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    addRecordSubmitting.value = false
  }
}

async function handleDeleteRecord(rec: OciDnsRecordItem) {
  const tid = effectiveTenantId.value
  const zone = activeZone.value
  if (!tid || !zone) return
  try {
    await ElMessageBox.confirm(
      t('cloudServices.dns.deleteRecordConfirm', { domain: rec.domain, rtype: rec.rtype, rdata: rec.rdata }),
      t('cloudServices.dns.deleteRecord'),
      { type: 'warning', confirmButtonText: t('cloudServices.dns.deleteRecord'), cancelButtonText: t('cloudServices.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciDnsRecord({
      tenantId: tid,
      zoneNameOrId: zone.id || zone.name,
      domain: rec.domain,
      rtype: rec.rtype,
      rdata: rec.rdata,
      recordHash: rec.recordHash,
    })
    ElMessage.success(t('cloudServices.dns.deleteRecordSuccess'))
    void loadZoneRecords()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

// ---- 3. ADB Actions ----
function adbStateTone(state: string): string {
  const u = (state || '').toUpperCase()
  if (u === 'AVAILABLE') return 'ok'
  if (u === 'STOPPED' || u === 'PROVISIONING' || u === 'STARTING' || u === 'STOPPING' || u === 'RESTARTING') return 'warn'
  if (u === 'UNAVAILABLE' || u === 'TERMINATING' || u === 'TERMINATED') return 'danger'
  return 'neutral'
}

function openCreateAdbDialog() {
  adbForm.value = {
    displayName: '',
    dbName: '',
    dbWorkload: 'OLTP',
    adminPassword: '',
    isFreeTier: true,
    isMtlsConnectionRequired: true,
  }
  createAdbOpen.value = true
}

async function submitCreateAdb() {
  const tid = effectiveTenantId.value
  if (!tid) return
  if (!adbForm.value.displayName.trim() || !adbForm.value.dbName.trim() || !adbForm.value.adminPassword) {
    ElMessage.warning(t('cloudServices.lb.requiredField'))
    return
  }
  createAdbSubmitting.value = true
  try {
    const created = await createOciAdb({
      tenantId: tid,
      displayName: adbForm.value.displayName.trim(),
      dbName: adbForm.value.dbName.trim(),
      dbWorkload: adbForm.value.dbWorkload,
      adminPassword: adbForm.value.adminPassword,
      isFreeTier: adbForm.value.isFreeTier,
      isMtlsConnectionRequired: adbForm.value.isMtlsConnectionRequired,
    })
    ElMessage.success(t('cloudServices.adb.createSuccess', { dbName: created.dbName }))
    createAdbOpen.value = false
    void loadAdb()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    createAdbSubmitting.value = false
  }
}

async function handleAdbAction(db: OciAutonomousDbItem, action: 'start' | 'stop' | 'restart') {
  const tid = effectiveTenantId.value
  if (!tid) return
  adbMutatingId.value = db.id
  try {
    if (action === 'start') {
      await startOciAdb(tid, db.id)
      ElMessage.success(t('cloudServices.adb.startSuccess'))
    } else if (action === 'stop') {
      await stopOciAdb(tid, db.id)
      ElMessage.success(t('cloudServices.adb.stopSuccess'))
    } else {
      await restartOciAdb(tid, db.id)
      ElMessage.success(t('cloudServices.adb.restartSuccess'))
    }
    void loadAdb()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    adbMutatingId.value = ''
  }
}

async function handleDeleteAdb(db: OciAutonomousDbItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('cloudServices.adb.deleteConfirm', { name: db.displayName || db.dbName }),
      t('cloudServices.adb.deleteBtn'),
      { type: 'warning', confirmButtonText: t('cloudServices.adb.deleteBtn'), cancelButtonText: t('cloudServices.cancel') },
    )
  } catch {
    return
  }
  adbMutatingId.value = db.id
  try {
    await deleteOciAdb(tid, db.id)
    ElMessage.success(t('cloudServices.adb.deleteSuccess'))
    void loadAdb()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    adbMutatingId.value = ''
  }
}

function openAdbConnDrawer(db: OciAutonomousDbItem) {
  activeAdbForConn.value = db
  connDrawerOpen.value = true
}

// ---- Lifecycle ----
watch(effectiveTenantId, () => {
  backendsDrawerOpen.value = false
  recordsDrawerOpen.value = false
  connDrawerOpen.value = false
  void loadTabData(activeTab.value)
})

onMounted(() => {
  void initTenantOptions().then(() => {
    if (effectiveTenantId.value) {
      void loadTabData(activeTab.value)
    }
  })
})

onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <div class="hg-page">
    <section class="hg-shell-card">
      <!-- Top Toolbar + Accessible Tablist -->
      <div class="hg-toolbar">
        <div
          role="tablist"
          :aria-label="t('cloudServices.tablistAria')"
          class="hg-tablist"
        >
          <button
            v-for="(item, idx) in tabList"
            :id="`cs-tab-${item.key}`"
            :key="item.key"
            type="button"
            role="tab"
            class="hg-tab"
            :aria-selected="activeTab === item.key"
            :tabindex="activeTab === item.key ? 0 : -1"
            @click="selectTab(item.key)"
            @keydown="handleTabKeydown($event, idx)"
          >
            <i :class="item.icon" aria-hidden="true" />
            <span>{{ item.label }}</span>
          </button>
        </div>

        <div class="hg-toolbar-right">
          <template v-if="!isRedwoodSkin">
            <el-select
              v-model="selectedParentId"
              class="hg-tenant-select"
              filterable
              :loading="tenantsLoading"
              :placeholder="t('cloudServices.selectTenant')"
              @change="handleParentTenantChange"
            >
              <el-option
                v-for="item in parentTenants"
                :key="item.id"
                :value="item.id"
                :label="`${item.label} (${item.region})`"
              />
            </el-select>

            <el-select
              v-if="regionOptions.length > 1"
              v-model="selectedLocalTenantId"
              class="hg-region-select"
              filterable
              :placeholder="t('cloudServices.selectRegion')"
              @change="handleRegionTenantChange"
            >
              <el-option
                v-for="reg in regionOptions"
                :key="reg.id"
                :value="reg.id"
                :label="reg.region"
              />
            </el-select>
          </template>
          <span v-else-if="redwoodAccountTag" class="hg-scope-chip">
            <i class="i-mdi-domain" aria-hidden="true" />
            <span>{{ redwoodAccountTag }}</span>
          </span>

          <button
            type="button"
            class="hg-btn"
            :disabled="!effectiveTenantId"
            @click="handleRefreshActive"
          >
            <i class="i-mdi-refresh" aria-hidden="true" />
            <span>{{ t('cloudServices.refresh') }}</span>
          </button>

          <template v-if="activeTab === 'loadBalancer'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateLbDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('cloudServices.lb.createBtn') }}</span>
            </button>
            <GovernanceHintButton :text="t('cloudServices.lb.hintBanner')" variant="info" />
          </template>

          <template v-else-if="activeTab === 'dns'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateZoneDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('cloudServices.dns.createZoneBtn') }}</span>
            </button>
            <GovernanceHintButton :text="t('cloudServices.dns.hintBanner')" variant="info" />
          </template>

          <template v-else-if="activeTab === 'adb'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateAdbDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('cloudServices.adb.createBtn') }}</span>
            </button>
            <GovernanceHintButton :text="t('cloudServices.adb.hintBanner')" variant="info" />
          </template>
        </div>
      </div>

      <!-- Empty tenant guard -->
      <div v-if="!effectiveTenantId" class="hg-empty-block">
        <i class="i-mdi-cloud-check-outline hg-empty-ic" aria-hidden="true" />
        <h3 class="hg-section-title">{{ t('cloudServices.noTenantTitle') }}</h3>
        <p class="hg-sub-line">{{ t('cloudServices.noTenantDesc') }}</p>
      </div>

      <template v-else>
        <!-- TAB 1: Flexible Load Balancer -->
        <div
          role="tabpanel"
          aria-labelledby="cs-tab-loadBalancer"
          :hidden="activeTab !== 'loadBalancer'"
        >
          <div class="hg-panel-inner">
            <div v-if="lbError" class="hg-alert danger" role="alert">{{ lbError }}</div>

            <div v-if="lbOverview" class="hg-kpi-grid">
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.lb.kpiTotal') }}</span>
                <span class="hg-kpi-value hg-mono">{{ lbOverview.totalCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.lb.kpiActive') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ lbOverview.activeCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.lb.kpiHealthy') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ lbOverview.healthyCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.lb.kpiFreeTier') }}</span>
                <span class="hg-kpi-value hg-mono">{{ lbOverview.freeTierCount }}</span>
              </div>
            </div>

            <div v-if="lbLoading" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div
              v-else-if="lbOverview && lbOverview.loadBalancers.length > 0"
              tabindex="0"
              role="region"
              aria-labelledby="cs-lb-caption"
              class="hg-table-wrap"
            >
              <table class="hg-table">
                <caption id="cs-lb-caption" class="cs-sr-only">
                  {{ t('cloudServices.lb.tableCaption') }}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">{{ t('cloudServices.lb.colName') }}</th>
                    <th scope="col">{{ t('cloudServices.lb.colIp') }}</th>
                    <th scope="col">{{ t('cloudServices.lb.colListeners') }}</th>
                    <th scope="col">{{ t('cloudServices.lb.colBackends') }}</th>
                    <th scope="col">{{ t('cloudServices.lb.colHealth') }}</th>
                    <th scope="col">{{ t('cloudServices.lb.colActions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="lb in lbOverview.loadBalancers" :key="lb.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ lb.displayName }}</div>
                      <div class="hg-row-actions cs-meta-row">
                        <span class="hg-sub-line hg-mono">
                          {{ lb.shapeName }}
                          <template v-if="lb.minBandwidthMbps != null">
                            ({{ lb.minBandwidthMbps }}-{{ lb.maxBandwidthMbps }} Mbps)
                          </template>
                        </span>
                        <span v-if="lb.isFreeTierEligible" class="hg-pill ok">
                          {{ t('cloudServices.lb.freeBadge') }}
                        </span>
                      </div>
                    </th>
                    <td :data-label="t('cloudServices.lb.colIp')">
                      <div v-for="ip in lb.ipAddresses" :key="ip.ipAddress" class="hg-ocid-line">
                        <span class="hg-pill" :class="ip.isPublic ? 'ok' : 'neutral'">
                          {{ ip.isPublic ? t('cloudServices.lb.publicTag') : t('cloudServices.lb.privateTag') }}
                        </span>
                        <span class="hg-mono">{{ ip.ipAddress }}</span>
                        <button
                          type="button"
                          class="hg-icon-btn"
                          :aria-label="t('cloudServices.copy')"
                          @click="copyText(ip.ipAddress)"
                        >
                          <i class="i-mdi-content-copy" aria-hidden="true" />
                        </button>
                      </div>
                    </td>
                    <td :data-label="t('cloudServices.lb.colListeners')">
                      <div class="hg-rules-list">
                        <span v-for="l in lb.listeners" :key="l.name" class="hg-rule-chip hg-mono">
                          {{ l.protocol }}:{{ l.port }} → {{ l.defaultBackendSetName }}
                        </span>
                        <span v-if="lb.listeners.length === 0" class="hg-sub-line">—</span>
                      </div>
                    </td>
                    <td :data-label="t('cloudServices.lb.colBackends')">
                      <div class="hg-rules-list">
                        <span v-for="bs in lb.backendSets" :key="bs.name" class="hg-rule-chip hg-mono">
                          {{ bs.name }} ({{ bs.backends.length }})
                        </span>
                        <span v-if="lb.backendSets.length === 0" class="hg-sub-line">—</span>
                      </div>
                    </td>
                    <td :data-label="t('cloudServices.lb.colHealth')">
                      <div class="hg-rules-list">
                        <span class="hg-pill" :class="lbHealthTone(lb.healthStatus)">{{ lb.healthStatus }}</span>
                        <span class="hg-sub-line">{{ lb.lifecycleState }}</span>
                      </div>
                    </td>
                    <td :data-label="t('cloudServices.lb.colActions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openBackendsDrawer(lb)">
                          {{ t('cloudServices.lb.manageBackends') }}
                        </button>
                        <button
                          type="button"
                          class="hg-link-btn danger"
                          :disabled="lbMutatingId === lb.id"
                          @click="handleDeleteLb(lb)"
                        >
                          {{ t('cloudServices.lb.deleteBtn') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-else-if="!lbError" class="hg-empty-block">
              <i class="i-mdi-scale-balance hg-empty-ic" aria-hidden="true" />
              <div class="hg-name-main">{{ t('cloudServices.lb.emptyTitle') }}</div>
              <div class="hg-sub-line">{{ t('cloudServices.lb.emptyDesc') }}</div>
            </div>
          </div>
        </div>

        <!-- TAB 2: OCI DNS -->
        <div
          role="tabpanel"
          aria-labelledby="cs-tab-dns"
          :hidden="activeTab !== 'dns'"
        >
          <div class="hg-panel-inner">
            <div v-if="dnsError" class="hg-alert danger" role="alert">{{ dnsError }}</div>

            <div v-if="dnsOverview" class="cs-two-kpi">
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.dns.kpiZones') }}</span>
                <span class="hg-kpi-value hg-mono">{{ dnsOverview.totalCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.dns.kpiActive') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ dnsOverview.activeCount }}</span>
              </div>
            </div>

            <div v-if="dnsLoading" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div
              v-else-if="dnsOverview && dnsOverview.zones.length > 0"
              tabindex="0"
              role="region"
              aria-labelledby="cs-dns-caption"
              class="hg-table-wrap"
            >
              <table class="hg-table">
                <caption id="cs-dns-caption" class="cs-sr-only">
                  {{ t('cloudServices.dns.zonesCaption') }}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">{{ t('cloudServices.dns.colZone') }}</th>
                    <th scope="col">{{ t('cloudServices.dns.colType') }}</th>
                    <th scope="col">{{ t('cloudServices.dns.colState') }}</th>
                    <th scope="col">{{ t('cloudServices.dns.colCreated') }}</th>
                    <th scope="col">{{ t('cloudServices.dns.colActions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="z in dnsOverview.zones" :key="z.id">
                    <th scope="row" class="hg-cell-primary hg-mono">{{ z.name }}</th>
                    <td :data-label="t('cloudServices.dns.colType')">
                      <span class="hg-pill neutral">{{ z.zoneType }} · {{ z.scope }}</span>
                    </td>
                    <td :data-label="t('cloudServices.dns.colState')">
                      <span class="hg-pill" :class="z.lifecycleState === 'ACTIVE' ? 'ok' : 'warn'">
                        {{ z.lifecycleState }}
                      </span>
                    </td>
                    <td :data-label="t('cloudServices.dns.colCreated')" class="hg-mono">
                      {{ formatDate(z.timeCreated) }}
                    </td>
                    <td :data-label="t('cloudServices.dns.colActions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openZoneRecordsDrawer(z)">
                          {{ t('cloudServices.dns.manageRecords') }}
                        </button>
                        <button
                          v-if="!z.isProtected"
                          type="button"
                          class="hg-link-btn danger"
                          @click="handleDeleteZone(z)"
                        >
                          {{ t('cloudServices.dns.deleteZone') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-else-if="!dnsError" class="hg-empty-block">
              <i class="i-mdi-dns-outline hg-empty-ic" aria-hidden="true" />
              <div class="hg-name-main">{{ t('cloudServices.dns.emptyZonesTitle') }}</div>
              <div class="hg-sub-line">{{ t('cloudServices.dns.emptyZonesDesc') }}</div>
            </div>
          </div>
        </div>

        <!-- TAB 3: Autonomous Database -->
        <div
          role="tabpanel"
          aria-labelledby="cs-tab-adb"
          :hidden="activeTab !== 'adb'"
        >
          <div class="hg-panel-inner">
            <div v-if="adbError" class="hg-alert danger" role="alert">{{ adbError }}</div>

            <div v-if="adbOverview" class="hg-kpi-grid">
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.adb.kpiTotal') }}</span>
                <span class="hg-kpi-value hg-mono">{{ adbOverview.totalCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.adb.kpiAvailable') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ adbOverview.availableCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.adb.kpiStopped') }}</span>
                <span class="hg-kpi-value hg-mono">{{ adbOverview.stoppedCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('cloudServices.adb.kpiFreeTier') }}</span>
                <span class="hg-kpi-value hg-mono">{{ adbOverview.freeTierCount }} / 2</span>
              </div>
            </div>

            <div v-if="adbLoading" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div
              v-else-if="adbOverview && adbOverview.databases.length > 0"
              tabindex="0"
              role="region"
              aria-labelledby="cs-adb-caption"
              class="hg-table-wrap"
            >
              <table class="hg-table">
                <caption id="cs-adb-caption" class="cs-sr-only">
                  {{ t('cloudServices.adb.tableCaption') }}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">{{ t('cloudServices.adb.colName') }}</th>
                    <th scope="col">{{ t('cloudServices.adb.colWorkload') }}</th>
                    <th scope="col">{{ t('cloudServices.adb.colSpec') }}</th>
                    <th scope="col">{{ t('cloudServices.adb.colState') }}</th>
                    <th scope="col">{{ t('cloudServices.adb.colActions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="db in adbOverview.databases" :key="db.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ db.displayName || db.dbName }}</div>
                      <div class="hg-row-actions cs-meta-row">
                        <span class="hg-sub-line hg-mono">{{ db.dbName }}</span>
                        <span class="hg-pill" :class="db.isFreeTier ? 'ok' : 'neutral'">
                          {{ db.isFreeTier ? t('cloudServices.adb.freeBadge') : t('cloudServices.adb.paidBadge') }}
                        </span>
                      </div>
                    </th>
                    <td :data-label="t('cloudServices.adb.colWorkload')">
                      <span class="hg-pill neutral">{{ db.dbWorkload }}</span>
                      <div v-if="db.dbVersion" class="hg-sub-line hg-mono">v{{ db.dbVersion }}</div>
                    </td>
                    <td :data-label="t('cloudServices.adb.colSpec')" class="hg-mono">
                      <div>{{ db.computeCount ?? '—' }} {{ db.computeModel }}</div>
                      <div class="hg-sub-line">{{ db.dataStorageSizeInGBs ?? '—' }} GB</div>
                    </td>
                    <td :data-label="t('cloudServices.adb.colState')">
                      <span class="hg-pill" :class="adbStateTone(db.lifecycleState)">
                        {{ db.lifecycleState }}
                      </span>
                      <div v-if="db.timeReclamationOfFreeAutonomousDatabase" class="hg-sub-line hg-text-danger">
                        {{ t('cloudServices.adb.reclaimWarn', { time: formatDate(db.timeReclamationOfFreeAutonomousDatabase) }) }}
                      </div>
                    </td>
                    <td :data-label="t('cloudServices.adb.colActions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openAdbConnDrawer(db)">
                          {{ t('cloudServices.adb.connBtn') }}
                        </button>
                        <button
                          v-if="db.lifecycleState === 'STOPPED'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="adbMutatingId === db.id"
                          @click="handleAdbAction(db, 'start')"
                        >
                          {{ t('cloudServices.adb.startBtn') }}
                        </button>
                        <button
                          v-if="db.lifecycleState === 'AVAILABLE'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="adbMutatingId === db.id"
                          @click="handleAdbAction(db, 'stop')"
                        >
                          {{ t('cloudServices.adb.stopBtn') }}
                        </button>
                        <button
                          v-if="db.lifecycleState === 'AVAILABLE'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="adbMutatingId === db.id"
                          @click="handleAdbAction(db, 'restart')"
                        >
                          {{ t('cloudServices.adb.restartBtn') }}
                        </button>
                        <button
                          type="button"
                          class="hg-link-btn danger"
                          :disabled="adbMutatingId === db.id"
                          @click="handleDeleteAdb(db)"
                        >
                          {{ t('cloudServices.adb.deleteBtn') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-else-if="!adbError" class="hg-empty-block">
              <i class="i-mdi-database-check-outline hg-empty-ic" aria-hidden="true" />
              <div class="hg-name-main">{{ t('cloudServices.adb.emptyTitle') }}</div>
              <div class="hg-sub-line">{{ t('cloudServices.adb.emptyDesc') }}</div>
            </div>
          </div>
        </div>
      </template>
    </section>

    <!-- Create Flexible LB Drawer -->
    <el-drawer
      v-model="createLbOpen"
      :title="t('cloudServices.lb.createDialogTitle')"
      direction="rtl"
      size="min(600px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('cloudServices.lb.nameLabel') }}</span>
          <el-input v-model="lbForm.displayName" :placeholder="t('cloudServices.lb.namePlaceholder')" />
        </label>

        <label class="hg-field">
          <span>{{ t('cloudServices.lb.subnetLabel') }}</span>
          <el-select
            v-model="lbForm.selectedSubnets"
            class="hg-full-w"
            multiple
            filterable
            :placeholder="t('cloudServices.lb.subnetPlaceholder')"
          >
            <el-option
              v-for="sub in lbOverview?.candidateSubnets || []"
              :key="sub.id"
              :value="sub.id"
              :label="`${sub.displayName} (${sub.cidrBlock} · ${sub.isPublic ? t('cloudServices.lb.publicTag') : t('cloudServices.lb.privateTag')})`"
            />
          </el-select>
        </label>

        <label class="hg-field">
          <span>{{ t('cloudServices.lb.manualSubnetLabel') }}</span>
          <el-input v-model="lbForm.manualSubnets" class="hg-mono" placeholder="ocid1.subnet.oc1..." />
        </label>

        <div class="hg-field">
          <span>{{ t('cloudServices.lb.visibilityLabel') }}</span>
          <el-radio-group v-model="lbForm.isPrivate">
            <el-radio-button :value="false">{{ t('cloudServices.lb.visPublic') }}</el-radio-button>
            <el-radio-button :value="true">{{ t('cloudServices.lb.visPrivate') }}</el-radio-button>
          </el-radio-group>
        </div>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.minBwLabel') }}</span>
            <el-input-number v-model="lbForm.minBandwidthMbps" :min="10" :max="8000" class="hg-full-w" />
          </label>
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.maxBwLabel') }}</span>
            <el-input-number v-model="lbForm.maxBandwidthMbps" :min="10" :max="8000" class="hg-full-w" />
          </label>
        </div>
        <div class="hg-sub-line">{{ t('cloudServices.lb.bwHint') }}</div>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.listenerProtoLabel') }}</span>
            <el-select v-model="lbForm.listenerProtocol" class="hg-full-w">
              <el-option value="HTTP" label="HTTP" />
              <el-option value="HTTP2" label="HTTP2" />
              <el-option value="TCP" label="TCP" />
            </el-select>
          </label>
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.listenerPortLabel') }}</span>
            <el-input-number v-model="lbForm.listenerPort" :min="1" :max="65535" class="hg-full-w" />
          </label>
        </div>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.backendIpLabel') }}</span>
            <el-input v-model="lbForm.backendIp" class="hg-mono" placeholder="10.0.0.10" />
          </label>
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.backendPortLabel') }}</span>
            <el-input-number v-model="lbForm.backendPort" :min="1" :max="65535" class="hg-full-w" />
          </label>
        </div>

        <label v-if="lbForm.listenerProtocol !== 'TCP'" class="hg-field">
          <span>{{ t('cloudServices.lb.healthPathLabel') }}</span>
          <el-input v-model="lbForm.healthCheckPath" class="hg-mono" placeholder="/" />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="createLbOpen = false">{{ t('cloudServices.cancel') }}</button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="createLbSubmitting"
            @click="submitCreateLb"
          >
            {{ t('cloudServices.lb.submitCreate') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- LB Backends Drawer -->
    <el-drawer
      v-model="backendsDrawerOpen"
      :title="activeLbForBackends ? `${t('cloudServices.lb.drawerTitle')} · ${activeLbForBackends.displayName}` : t('cloudServices.lb.drawerTitle')"
      direction="rtl"
      size="min(540px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div v-if="activeLbForBackends" class="hg-form">
        <div v-for="bs in activeLbForBackends.backendSets" :key="bs.name" class="hg-sub-form">
          <div class="hg-advisor-filters">
            <span class="hg-name-main hg-mono">{{ bs.name }}</span>
            <span class="hg-pill neutral">{{ bs.policy }}</span>
          </div>
          <div v-if="bs.backends.length === 0" class="hg-sub-line">
            {{ t('cloudServices.lb.noBackends') }}
          </div>
          <div v-for="b in bs.backends" :key="b.name" class="hg-advisor-filters">
            <span class="hg-mono">{{ b.ipAddress }}:{{ b.port }} (w={{ b.weight }})</span>
            <button
              type="button"
              class="hg-link-btn danger"
              @click="handleRemoveBackend(bs.name, b.name)"
            >
              {{ t('cloudServices.lb.deleteBtn') }}
            </button>
          </div>
        </div>

        <div class="hg-sub-form">
          <div class="hg-name-main">{{ t('cloudServices.lb.addBackendTitle') }}</div>
          <label class="hg-field">
            <span>{{ t('cloudServices.lb.backendSetLabel') }}</span>
            <el-select v-model="newBackendForm.backendSetName" class="hg-full-w">
              <el-option
                v-for="bs in activeLbForBackends.backendSets"
                :key="bs.name"
                :value="bs.name"
                :label="bs.name"
              />
            </el-select>
          </label>
          <div class="hg-field-row">
            <label class="hg-field">
              <span>{{ t('cloudServices.lb.ipLabel') }}</span>
              <el-input v-model="newBackendForm.ipAddress" class="hg-mono" placeholder="10.0.0.12" />
            </label>
            <label class="hg-field">
              <span>{{ t('cloudServices.lb.portLabel') }}</span>
              <el-input-number v-model="newBackendForm.port" :min="1" :max="65535" class="hg-full-w" />
            </label>
          </div>
          <div class="cs-actions-end">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="backendSubmitting"
              @click="submitAddBackend"
            >
              {{ t('cloudServices.lb.addBackendBtn') }}
            </button>
          </div>
        </div>
      </div>
    </el-drawer>

    <!-- Create DNS Zone Drawer -->
    <el-drawer
      v-model="createZoneOpen"
      :title="t('cloudServices.dns.createZoneTitle')"
      direction="rtl"
      size="min(460px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('cloudServices.dns.zoneNameLabel') }}</span>
          <el-input
            v-model="newZoneName"
            class="hg-mono"
            :placeholder="t('cloudServices.dns.zoneNamePlaceholder')"
          />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="createZoneOpen = false">{{ t('cloudServices.cancel') }}</button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="createZoneSubmitting"
            @click="submitCreateZone"
          >
            {{ t('cloudServices.dns.createZoneBtn') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- DNS Records Drawer -->
    <el-drawer
      v-model="recordsDrawerOpen"
      :title="activeZone ? `${t('cloudServices.dns.recordsDrawerTitle')} · ${activeZone.name}` : t('cloudServices.dns.recordsDrawerTitle')"
      direction="rtl"
      size="min(760px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div
        v-loading="recordsLoading"
        :element-loading-text="t('pageLoading.loading')"
        :aria-busy="recordsLoading"
        class="hg-form"
      >
        <div v-if="zoneRecordsData?.nameservers?.length" class="hg-sub-form">
          <div class="hg-name-main">{{ t('cloudServices.dns.nsTitle') }}</div>
          <div class="hg-chip-cloud">
            <button
              v-for="ns in zoneRecordsData.nameservers"
              :key="ns"
              type="button"
              class="hg-preset-btn"
              @click="copyText(ns)"
            >
              {{ ns }}
            </button>
          </div>
        </div>

        <div class="hg-advisor-filters">
          <div class="hg-search-bar">
            <el-select v-model="recordRtypeFilter" class="hg-mode-select" @change="loadZoneRecords">
              <el-option value="ALL" :label="t('cloudServices.dns.allTypes')" />
              <el-option v-for="rt in dnsRtypes" :key="rt" :value="rt" :label="rt" />
            </el-select>
            <el-input
              v-model="recordKeyword"
              class="hg-kw-input"
              clearable
              :placeholder="t('cloudServices.dns.keywordPlaceholder')"
              @keyup.enter="loadZoneRecords"
              @clear="loadZoneRecords"
            />
          </div>
          <button type="button" class="hg-btn hg-btn-primary" @click="openAddRecordDialog">
            <i class="i-mdi-plus" aria-hidden="true" />
            <span>{{ t('cloudServices.dns.addRecordBtn') }}</span>
          </button>
        </div>

        <div
          v-if="zoneRecordsData && zoneRecordsData.records.length > 0"
          tabindex="0"
          role="region"
          aria-labelledby="cs-records-caption"
          class="hg-table-wrap"
        >
          <table class="hg-table">
            <caption id="cs-records-caption" class="cs-sr-only">
              {{ t('cloudServices.dns.recordsCaption') }}
            </caption>
            <thead>
              <tr>
                <th scope="col">{{ t('cloudServices.dns.colDomain') }}</th>
                <th scope="col">{{ t('cloudServices.dns.colRtype') }}</th>
                <th scope="col">{{ t('cloudServices.dns.colTtl') }}</th>
                <th scope="col">{{ t('cloudServices.dns.colRdata') }}</th>
                <th scope="col">{{ t('cloudServices.dns.colRecordActions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="(rec, idx) in zoneRecordsData.records" :key="rec.recordHash || idx">
                <th scope="row" class="hg-mono">{{ rec.domain }}</th>
                <td :data-label="t('cloudServices.dns.colRtype')">
                  <span class="hg-pill neutral">{{ rec.rtype }}</span>
                </td>
                <td :data-label="t('cloudServices.dns.colTtl')" class="hg-mono">{{ rec.ttl }}s</td>
                <td :data-label="t('cloudServices.dns.colRdata')" class="hg-mono cs-break-all">
                  {{ rec.rdata }}
                </td>
                <td :data-label="t('cloudServices.dns.colRecordActions')">
                  <span v-if="rec.isProtected" class="hg-sub-line">{{ t('cloudServices.dns.protectedTag') }}</span>
                  <button
                    v-else
                    type="button"
                    class="hg-link-btn danger"
                    @click="handleDeleteRecord(rec)"
                  >
                    {{ t('cloudServices.dns.deleteRecord') }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else-if="!recordsLoading" class="hg-empty-inline">
          <span>{{ t('cloudServices.dns.noRecords') }}</span>
        </div>
      </div>
    </el-drawer>

    <!-- Add DNS Record Drawer -->
    <el-drawer
      v-model="addRecordOpen"
      :title="t('cloudServices.dns.addRecordTitle')"
      direction="rtl"
      size="min(500px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('cloudServices.dns.subDomainLabel') }}</span>
          <el-input v-model="recordForm.domain" class="hg-mono" :placeholder="t('cloudServices.dns.subDomainPlaceholder')" />
        </label>
        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('cloudServices.dns.colRtype') }}</span>
            <el-select v-model="recordForm.rtype" class="hg-full-w">
              <el-option v-for="rt in dnsRtypes" :key="rt" :value="rt" :label="rt" />
            </el-select>
          </label>
          <label class="hg-field">
            <span>{{ t('cloudServices.dns.ttlLabel') }}</span>
            <el-input-number v-model="recordForm.ttl" :min="30" :max="86400" class="hg-full-w" />
          </label>
        </div>
        <label class="hg-field">
          <span>{{ t('cloudServices.dns.rdataLabel') }}</span>
          <el-input v-model="recordForm.rdata" class="hg-mono" :placeholder="t('cloudServices.dns.rdataPlaceholder')" />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="addRecordOpen = false">{{ t('cloudServices.cancel') }}</button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="addRecordSubmitting"
            @click="submitAddRecord"
          >
            {{ t('cloudServices.dns.addRecordBtn') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Create Autonomous DB Drawer -->
    <el-drawer
      v-model="createAdbOpen"
      :title="t('cloudServices.adb.createDialogTitle')"
      direction="rtl"
      size="min(560px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('cloudServices.adb.displayNameLabel') }}</span>
            <el-input v-model="adbForm.displayName" :placeholder="t('cloudServices.adb.displayNamePlaceholder')" />
          </label>
          <label class="hg-field">
            <span>{{ t('cloudServices.adb.dbNameLabel') }}</span>
            <el-input v-model="adbForm.dbName" class="hg-mono" :placeholder="t('cloudServices.adb.dbNamePlaceholder')" />
          </label>
        </div>

        <label class="hg-field">
          <span>{{ t('cloudServices.adb.workloadLabel') }}</span>
          <el-select v-model="adbForm.dbWorkload" class="hg-full-w">
            <el-option value="OLTP" :label="t('cloudServices.adb.wlOltp')" />
            <el-option value="DW" :label="t('cloudServices.adb.wlDw')" />
            <el-option value="AJD" :label="t('cloudServices.adb.wlAjd')" />
            <el-option value="APEX" :label="t('cloudServices.adb.wlApex')" />
          </el-select>
        </label>

        <label class="hg-field">
          <span>{{ t('cloudServices.adb.passwordLabel') }}</span>
          <el-input
            v-model="adbForm.adminPassword"
            type="password"
            show-password
            :placeholder="t('cloudServices.adb.passwordPlaceholder')"
          />
        </label>

        <el-checkbox v-model="adbForm.isFreeTier">
          {{ t('cloudServices.adb.freeTierSwitch') }}
        </el-checkbox>
        <el-checkbox v-model="adbForm.isMtlsConnectionRequired">
          {{ t('cloudServices.adb.mtlsSwitch') }}
        </el-checkbox>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="createAdbOpen = false">{{ t('cloudServices.cancel') }}</button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="createAdbSubmitting"
            @click="submitCreateAdb"
          >
            {{ t('cloudServices.adb.submitCreate') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- ADB Connection Drawer -->
    <el-drawer
      v-model="connDrawerOpen"
      :title="activeAdbForConn ? `${t('cloudServices.adb.connDrawerTitle')} · ${activeAdbForConn.displayName || activeAdbForConn.dbName}` : t('cloudServices.adb.connDrawerTitle')"
      direction="rtl"
      size="min(540px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div v-if="activeAdbForConn" class="hg-form">
        <div class="hg-sub-form">
          <div class="hg-name-main">{{ t('cloudServices.adb.webToolsTitle') }}</div>
          <div class="hg-row-actions">
            <a
              v-if="activeAdbForConn.sqlDevWebUrl"
              :href="activeAdbForConn.sqlDevWebUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="hg-btn"
            >
              <i class="i-mdi-open-in-new" aria-hidden="true" />
              <span>{{ t('cloudServices.adb.openSqlDev') }}</span>
            </a>
            <a
              v-if="activeAdbForConn.apexUrl"
              :href="activeAdbForConn.apexUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="hg-btn"
            >
              <i class="i-mdi-open-in-new" aria-hidden="true" />
              <span>{{ t('cloudServices.adb.openApex') }}</span>
            </a>
            <a
              v-if="activeAdbForConn.serviceConsoleUrl"
              :href="activeAdbForConn.serviceConsoleUrl"
              target="_blank"
              rel="noopener noreferrer"
              class="hg-btn"
            >
              <i class="i-mdi-open-in-new" aria-hidden="true" />
              <span>{{ t('cloudServices.adb.openConsole') }}</span>
            </a>
          </div>
        </div>

        <div class="hg-sub-form">
          <div class="hg-name-main">{{ t('cloudServices.adb.connStringsTitle') }}</div>
          <template v-if="Object.keys(activeAdbForConn.connectionStrings || {}).length > 0">
            <div
              v-for="(val, key) in activeAdbForConn.connectionStrings"
              :key="key"
              class="cs-conn-item"
            >
              <div class="hg-advisor-filters">
                <span class="hg-pill neutral">{{ String(key).toUpperCase() }}</span>
                <button type="button" class="hg-link-btn" @click="copyText(val)">
                  {{ t('cloudServices.copy') }}
                </button>
              </div>
              <code class="hg-mono cs-break-all hg-sub-line">{{ val }}</code>
            </div>
          </template>
          <div v-else class="hg-sub-line">{{ t('cloudServices.adb.noConnStrings') }}</div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss" src="./health-guard.scss" />

<style scoped lang="scss">
.cs-sr-only {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}

.cs-info-bar {
  flex: 1 1 360px;
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
}

.cs-meta-row {
  margin-top: 4px;
}

.cs-two-kpi {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-m);
}

@media (max-width: 600px) {
  .cs-two-kpi {
    grid-template-columns: 1fr;
  }
}

.cs-break-all {
  word-break: break-all;
}

.cs-actions-end {
  display: flex;
  justify-content: flex-end;
}

.cs-conn-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px solid var(--border);
}
</style>
