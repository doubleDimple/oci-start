<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { isCancel } from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import {
  createOciSubnet,
  createOciVcn,
  deleteOciSubnet,
  deleteOciVcn,
  getOciNetworkOverview,
  getOciVcnDetail,
  mutateOciInternetGateway,
  mutateOciNatGateway,
  mutateOciRouteRule,
  mutateOciSecurityRule,
  type OciNetworkOverview,
  type OciVcnDetail,
} from '@/api/ociNetwork'
import { tenantError } from '@/api/tenant'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type ResourceTab = 'subnets' | 'routeTables' | 'securityLists' | 'gateways' | 'nsgs' | 'dhcp'
type ViewMode = 'vcn' | 'publicIps'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const tenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  return typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
})

const activeTenantTitle = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return overview.value?.tenancyName || (tenantId.value ? `#${tenantId.value}` : '')
})

const activeRegionLabel = computed(
  () => scope.activeRegion?.region || overview.value?.region || scope.activeAccount?.region || '',
)

// Data states
const overview = ref<OciNetworkOverview | null>(null)
const overviewLoading = ref(false)
const overviewError = ref('')

const viewMode = ref<ViewMode>('vcn')
const selectedVcnId = ref('')
const vcnSearch = ref('')

const detail = ref<OciVcnDetail | null>(null)
const detailLoading = ref(false)
const detailError = ref('')
const activeTab = ref<ResourceTab>('subnets')

const subnetSearch = ref('')
const subnetAccessFilter = ref<'ALL' | 'PUBLIC' | 'PRIVATE'>('ALL')
const selectedRouteTableId = ref('')
const selectedSecurityListId = ref('')
const secRuleDirection = ref<'ingress' | 'egress'>('ingress')
const selectedNsgId = ref('')
const publicIpSearch = ref('')

// Dialog states
const submitting = ref(false)
const createVcnOpen = ref(false)
const vcnForm = reactive({
  displayName: '',
  cidrBlock: '10.0.0.0/16',
  dnsLabel: '',
  isIpv6Enabled: false,
  quickSetup: true,
})

const createSubnetOpen = ref(false)
const subnetForm = reactive({
  displayName: '',
  cidrBlock: '10.0.1.0/24',
  accessType: 'PUBLIC' as 'PUBLIC' | 'PRIVATE',
  routeTableId: '',
  securityListId: '',
  dnsLabel: '',
})

const addRouteOpen = ref(false)
const routeForm = reactive({
  destination: '0.0.0.0/0',
  destinationType: 'CIDR_BLOCK',
  networkEntityId: '',
  description: '',
})

const addSecRuleOpen = ref(false)
const secRuleForm = reactive({
  direction: 'ingress' as 'ingress' | 'egress',
  cidr: '0.0.0.0/0',
  protocol: '6',
  portMin: '' as string,
  portMax: '' as string,
  isStateless: false,
  description: '',
})

const createGatewayOpen = ref(false)
const gatewayKind = ref<'igw' | 'nat'>('igw')
const gatewayForm = reactive({
  displayName: '',
  isEnabled: true,
})

let overviewCtrl: AbortController | undefined
let detailCtrl: AbortController | undefined
let disposed = false

const canManage = computed(() => Boolean(detail.value?.canManage ?? overview.value?.canManage))

const filteredVcns = computed(() => {
  const list = overview.value?.vcns || []
  const q = vcnSearch.value.trim().toLowerCase()
  if (!q) return list
  return list.filter(v => `${v.displayName} ${v.cidrBlock} ${v.vcnDomainName} ${v.id}`.toLowerCase().includes(q))
})

const selectedVcnSummary = computed(() =>
  (overview.value?.vcns || []).find(v => v.id === selectedVcnId.value) || null,
)

const filteredSubnets = computed(() => {
  const list = detail.value?.subnets || []
  const q = subnetSearch.value.trim().toLowerCase()
  return list.filter(s => {
    if (subnetAccessFilter.value !== 'ALL' && s.accessType !== subnetAccessFilter.value) return false
    if (!q) return true
    return `${s.displayName} ${s.cidrBlock} ${s.routeTableName} ${s.id}`.toLowerCase().includes(q)
  })
})

const activeRouteTable = computed(() => {
  const list = detail.value?.routeTables || []
  return list.find(rt => rt.id === selectedRouteTableId.value) || list[0] || null
})

const activeSecurityList = computed(() => {
  const list = detail.value?.securityLists || []
  return list.find(sl => sl.id === selectedSecurityListId.value) || list[0] || null
})

const activeSecurityRules = computed(() => {
  const sl = activeSecurityList.value
  if (!sl) return []
  return secRuleDirection.value === 'ingress' ? sl.ingressSecurityRules : sl.egressSecurityRules
})

const activeNsg = computed(() => {
  const list = detail.value?.nsgs || []
  return list.find(n => n.id === selectedNsgId.value) || list[0] || null
})

const gatewayChoices = computed(() => {
  const d = detail.value
  if (!d) return []
  const opts: Array<{ id: string; label: string; kind: string }> = []
  for (const igw of d.internetGateways) {
    opts.push({ id: igw.id, label: `[IGW] ${igw.displayName || igw.id}`, kind: 'IGW' })
  }
  for (const nat of d.natGateways) {
    opts.push({ id: nat.id, label: `[NAT] ${nat.displayName || nat.id}`, kind: 'NAT' })
  }
  for (const sgw of d.serviceGateways) {
    opts.push({ id: sgw.id, label: `[SGW] ${sgw.displayName || sgw.id}`, kind: 'SGW' })
  }
  return opts
})

const totalGatewaysCount = computed(() => {
  const d = detail.value
  if (!d) return 0
  return d.internetGateways.length + d.natGateways.length + d.serviceGateways.length
})

const filteredPublicIps = computed(() => {
  const list = overview.value?.publicIps || []
  const q = publicIpSearch.value.trim().toLowerCase()
  if (!q) return list
  return list.filter(ip =>
    `${ip.ipAddress} ${ip.displayName} ${ip.assignedEntityType} ${ip.lifecycleState} ${ip.id}`.toLowerCase().includes(q),
  )
})

function stateTone(state: string): 'ok' | 'warn' | 'danger' | 'neutral' {
  const code = (state || '').toUpperCase()
  if (['AVAILABLE', 'ASSIGNED', 'RUNNING'].includes(code)) return 'ok'
  if (['PROVISIONING', 'ASSIGNING', 'UNASSIGNING', 'TERMINATING'].includes(code)) return 'warn'
  if (['TERMINATED', 'FAULTY'].includes(code)) return 'danger'
  return 'neutral'
}

async function loadOverview(preserveSelection = true) {
  const tid = tenantId.value
  if (!tid) {
    overview.value = null
    detail.value = null
    selectedVcnId.value = ''
    return
  }
  overviewCtrl?.abort()
  const ctrl = new AbortController()
  overviewCtrl = ctrl
  overviewLoading.value = true
  overviewError.value = ''
  try {
    const res = await getOciNetworkOverview(tid, ctrl.signal)
    if (disposed || ctrl.signal.aborted) return
    overview.value = res
    const vcns = res.vcns || []
    if (!vcns.length) {
      selectedVcnId.value = ''
      detail.value = null
      return
    }
    const stillExists = preserveSelection && selectedVcnId.value && vcns.some(v => v.id === selectedVcnId.value)
    const nextVcnId = stillExists ? selectedVcnId.value : vcns[0]!.id
    selectedVcnId.value = nextVcnId
    if (viewMode.value === 'vcn') {
      await loadVcnDetail(nextVcnId)
    }
  } catch (err) {
    if (disposed || isCancel(err)) return
    overviewError.value = tenantError(err)
  } finally {
    if (!disposed && overviewCtrl === ctrl) overviewLoading.value = false
  }
}

async function loadVcnDetail(vcnId = selectedVcnId.value) {
  const tid = tenantId.value
  if (!tid || !vcnId) {
    detail.value = null
    return
  }
  detailCtrl?.abort()
  const ctrl = new AbortController()
  detailCtrl = ctrl
  detailLoading.value = true
  detailError.value = ''
  try {
    const compId = selectedVcnSummary.value?.compartmentId || overview.value?.rootCompartmentId
    const res = await getOciVcnDetail(tid, vcnId, compId, ctrl.signal)
    if (disposed || ctrl.signal.aborted) return
    detail.value = res
    if (!res.routeTables.some(rt => rt.id === selectedRouteTableId.value)) {
      selectedRouteTableId.value = res.vcn.defaultRouteTableId || res.routeTables[0]?.id || ''
    }
    if (!res.securityLists.some(sl => sl.id === selectedSecurityListId.value)) {
      selectedSecurityListId.value = res.vcn.defaultSecurityListId || res.securityLists[0]?.id || ''
    }
    if (!res.nsgs.some(n => n.id === selectedNsgId.value)) {
      selectedNsgId.value = res.nsgs[0]?.id || ''
    }
  } catch (err) {
    if (disposed || isCancel(err)) return
    detailError.value = tenantError(err)
  } finally {
    if (!disposed && detailCtrl === ctrl) detailLoading.value = false
  }
}

function selectVcn(vcnId: string) {
  viewMode.value = 'vcn'
  if (selectedVcnId.value === vcnId && detail.value?.vcn.id === vcnId) return
  selectedVcnId.value = vcnId
  selectedRouteTableId.value = ''
  selectedSecurityListId.value = ''
  selectedNsgId.value = ''
  void loadVcnDetail(vcnId)
}

function jumpToRouteTable(routeTableId: string) {
  if (!routeTableId) return
  selectedRouteTableId.value = routeTableId
  activeTab.value = 'routeTables'
}

function jumpToSecurityList(securityListId: string) {
  if (!securityListId) return
  selectedSecurityListId.value = securityListId
  activeTab.value = 'securityLists'
}

// ---------- Interactive Actions ----------
function openCreateVcn() {
  vcnForm.displayName = ''
  vcnForm.cidrBlock = '10.0.0.0/16'
  vcnForm.dnsLabel = ''
  vcnForm.isIpv6Enabled = false
  vcnForm.quickSetup = true
  createVcnOpen.value = true
}

async function submitCreateVcn() {
  if (!tenantId.value || submitting.value) return
  if (!vcnForm.displayName.trim()) {
    ElMessage.warning(isEn.value ? 'Enter a VCN display name' : '请输入 VCN 名称')
    return
  }
  submitting.value = true
  try {
    const created = await createOciVcn({
      tenantId: tenantId.value,
      displayName: vcnForm.displayName.trim(),
      cidrBlock: vcnForm.cidrBlock.trim() || '10.0.0.0/16',
      dnsLabel: vcnForm.dnsLabel.trim() || undefined,
      isIpv6Enabled: vcnForm.isIpv6Enabled,
      quickSetup: vcnForm.quickSetup,
    })
    createVcnOpen.value = false
    ElMessage.success(isEn.value ? 'VCN created' : 'VCN 创建成功')
    if (created?.id) selectedVcnId.value = created.id
    viewMode.value = 'vcn'
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteVcn() {
  if (!tenantId.value || !detail.value?.vcn.id) return
  const target = detail.value.vcn
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Delete VCN "${target.displayName || target.id}"? All subnets and gateways must be removed first.`
        : `确认删除 VCN「${target.displayName || target.id}」？删除前需先清空关联的子网与网关。`,
      isEn.value ? 'Delete VCN' : '删除 VCN',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciVcn(tenantId.value, target.id)
    ElMessage.success(isEn.value ? 'VCN deleted' : 'VCN 已删除')
    selectedVcnId.value = ''
    await loadOverview(false)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

function openCreateSubnet() {
  if (!detail.value) return
  subnetForm.displayName = ''
  subnetForm.cidrBlock = ''
  subnetForm.accessType = 'PUBLIC'
  subnetForm.routeTableId = detail.value.vcn.defaultRouteTableId || detail.value.routeTables[0]?.id || ''
  subnetForm.securityListId = detail.value.vcn.defaultSecurityListId || detail.value.securityLists[0]?.id || ''
  subnetForm.dnsLabel = ''
  createSubnetOpen.value = true
}

async function submitCreateSubnet() {
  if (!tenantId.value || !detail.value || submitting.value) return
  if (!subnetForm.displayName.trim() || !subnetForm.cidrBlock.trim()) {
    ElMessage.warning(isEn.value ? 'Enter subnet name and CIDR block' : '请输入子网名称与 CIDR 网段')
    return
  }
  submitting.value = true
  try {
    await createOciSubnet({
      tenantId: tenantId.value,
      vcnId: detail.value.vcn.id,
      compartmentId: detail.value.vcn.compartmentId,
      displayName: subnetForm.displayName.trim(),
      cidrBlock: subnetForm.cidrBlock.trim(),
      prohibitPublicIpOnVnic: subnetForm.accessType === 'PRIVATE',
      routeTableId: subnetForm.routeTableId || undefined,
      securityListId: subnetForm.securityListId || undefined,
      dnsLabel: subnetForm.dnsLabel.trim() || undefined,
    })
    createSubnetOpen.value = false
    ElMessage.success(isEn.value ? 'Subnet created' : '子网创建成功')
    await Promise.all([loadVcnDetail(), loadOverview(true)])
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteSubnet(subnetId: string, name: string) {
  if (!tenantId.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete subnet "${name || subnetId}"?` : `确认删除子网「${name || subnetId}」？`,
      isEn.value ? 'Delete Subnet' : '删除子网',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciSubnet(tenantId.value, subnetId)
    ElMessage.success(isEn.value ? 'Subnet deleted' : '子网已删除')
    await Promise.all([loadVcnDetail(), loadOverview(true)])
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

function openAddRouteRule() {
  routeForm.destination = '0.0.0.0/0'
  routeForm.destinationType = 'CIDR_BLOCK'
  routeForm.networkEntityId = gatewayChoices.value[0]?.id || ''
  routeForm.description = ''
  addRouteOpen.value = true
}

async function submitAddRouteRule() {
  if (!tenantId.value || !activeRouteTable.value || submitting.value) return
  if (!routeForm.destination.trim() || !routeForm.networkEntityId.trim()) {
    ElMessage.warning(isEn.value ? 'Destination CIDR and Target Entity are required' : '请填写目标网段并选择目标网关')
    return
  }
  submitting.value = true
  try {
    await mutateOciRouteRule({
      tenantId: tenantId.value,
      routeTableId: activeRouteTable.value.id,
      action: 'add',
      destination: routeForm.destination.trim(),
      destinationType: routeForm.destinationType,
      networkEntityId: routeForm.networkEntityId.trim(),
      description: routeForm.description.trim() || undefined,
    })
    addRouteOpen.value = false
    ElMessage.success(isEn.value ? 'Route rule added' : '路由规则已添加')
    await loadVcnDetail()
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteRouteRule(index: number, dest: string) {
  if (!tenantId.value || !activeRouteTable.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Remove route rule for ${dest}?` : `确认删除目标为 ${dest} 的路由规则？`,
      isEn.value ? 'Remove Route Rule' : '删除路由规则',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await mutateOciRouteRule({
      tenantId: tenantId.value,
      routeTableId: activeRouteTable.value.id,
      action: 'delete',
      ruleIndex: index,
    })
    ElMessage.success(isEn.value ? 'Route rule removed' : '路由规则已删除')
    await loadVcnDetail()
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

function openAddSecRule() {
  secRuleForm.direction = secRuleDirection.value
  secRuleForm.cidr = '0.0.0.0/0'
  secRuleForm.protocol = '6'
  secRuleForm.portMin = ''
  secRuleForm.portMax = ''
  secRuleForm.isStateless = false
  secRuleForm.description = ''
  addSecRuleOpen.value = true
}

function applyPortPreset(proto: string, min: string, max: string, desc: string) {
  secRuleForm.protocol = proto
  secRuleForm.portMin = min
  secRuleForm.portMax = max
  if (!secRuleForm.description) secRuleForm.description = desc
}

async function submitAddSecRule() {
  if (!tenantId.value || !activeSecurityList.value || submitting.value) return
  submitting.value = true
  try {
    const pMin = secRuleForm.portMin.trim() ? Number(secRuleForm.portMin.trim()) : null
    const pMax = secRuleForm.portMax.trim() ? Number(secRuleForm.portMax.trim()) : pMin
    await mutateOciSecurityRule({
      tenantId: tenantId.value,
      securityListId: activeSecurityList.value.id,
      direction: secRuleForm.direction,
      action: 'add',
      cidr: secRuleForm.cidr.trim() || '0.0.0.0/0',
      protocol: secRuleForm.protocol,
      portMin: Number.isInteger(pMin) ? pMin : null,
      portMax: Number.isInteger(pMax) ? pMax : null,
      isStateless: secRuleForm.isStateless,
      description: secRuleForm.description.trim() || undefined,
    })
    addSecRuleOpen.value = false
    ElMessage.success(isEn.value ? 'Security rule added' : '安全规则已添加')
    await loadVcnDetail()
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteSecRule(direction: 'ingress' | 'egress', index: number) {
  if (!tenantId.value || !activeSecurityList.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? 'Remove this security list rule?' : '确认删除此条安全列表规则？',
      isEn.value ? 'Remove Rule' : '删除安全规则',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await mutateOciSecurityRule({
      tenantId: tenantId.value,
      securityListId: activeSecurityList.value.id,
      direction,
      action: 'delete',
      ruleIndex: index,
    })
    ElMessage.success(isEn.value ? 'Rule removed' : '规则已删除')
    await loadVcnDetail()
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

function openCreateGateway(kind: 'igw' | 'nat') {
  gatewayKind.value = kind
  gatewayForm.displayName = ''
  gatewayForm.isEnabled = true
  createGatewayOpen.value = true
}

async function submitCreateGateway() {
  if (!tenantId.value || !detail.value || submitting.value) return
  submitting.value = true
  try {
    if (gatewayKind.value === 'igw') {
      await mutateOciInternetGateway({
        tenantId: tenantId.value,
        vcnId: detail.value.vcn.id,
        compartmentId: detail.value.vcn.compartmentId,
        action: 'create',
        displayName: gatewayForm.displayName.trim() || undefined,
        isEnabled: gatewayForm.isEnabled,
      })
    } else {
      await mutateOciNatGateway({
        tenantId: tenantId.value,
        vcnId: detail.value.vcn.id,
        compartmentId: detail.value.vcn.compartmentId,
        action: 'create',
        displayName: gatewayForm.displayName.trim() || undefined,
      })
    }
    createGatewayOpen.value = false
    ElMessage.success(isEn.value ? 'Gateway created' : '网关创建成功')
    await Promise.all([loadVcnDetail(), loadOverview(true)])
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleToggleIgw(gatewayId: string, nextEnabled: boolean) {
  if (!tenantId.value || submitting.value) return
  submitting.value = true
  try {
    await mutateOciInternetGateway({
      tenantId: tenantId.value,
      gatewayId,
      action: 'toggle',
      isEnabled: nextEnabled,
    })
    ElMessage.success(isEn.value ? (nextEnabled ? 'Gateway enabled' : 'Gateway disabled') : (nextEnabled ? '已启用互联网网关' : '已停用互联网网关'))
    await loadVcnDetail()
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteGateway(kind: 'igw' | 'nat', gatewayId: string, name: string) {
  if (!tenantId.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete gateway "${name || gatewayId}"?` : `确认删除网关「${name || gatewayId}」？请先移除引用它的路由规则。`,
      isEn.value ? 'Delete Gateway' : '删除网关',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    if (kind === 'igw') {
      await mutateOciInternetGateway({ tenantId: tenantId.value, gatewayId, action: 'delete' })
    } else {
      await mutateOciNatGateway({ tenantId: tenantId.value, gatewayId, action: 'delete' })
    }
    ElMessage.success(isEn.value ? 'Gateway deleted' : '网关已删除')
    await Promise.all([loadVcnDetail(), loadOverview(true)])
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

watch(tenantId, () => {
  selectedVcnId.value = ''
  detail.value = null
  viewMode.value = 'vcn'
  void loadOverview(false)
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  overviewCtrl?.abort()
  detailCtrl?.abort()
})
</script>

<template>
  <div class="rw-net-wrap">
    <!-- Top Resource Banner -->
    <header class="rw-net-banner">
      <div class="rw-net-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-lan" />
        </div>
        <div>
          <h1>{{ isEn ? 'Virtual Cloud Networks & Networking' : '网络管理 · 虚拟云网络 (VCN)' }}</h1>
          <p class="rw-net-sub">
            <span>{{ isEn ? 'Manage VCNs, subnets, route tables, security lists, gateways, NSGs, and regional reserved IPs.' : '集中管理当前区域的 VCN、公/私有子网、路由表、安全列表、互联网/NAT/服务网关与保留公网 IP。' }}</span>
            <span v-if="activeTenantTitle" class="rw-meta-chip rw-mono">
              <i class="i-mdi-earth" aria-hidden="true" />
              {{ activeTenantTitle }}<template v-if="activeRegionLabel"> · {{ activeRegionLabel }}</template>
            </span>
          </p>
        </div>
      </div>

      <div class="rw-net-actions">
        <button
          v-if="canManage && tenantId"
          type="button"
          class="rw-btn rw-btn-sm rw-btn-primary"
          :disabled="overviewLoading || submitting"
          @click="openCreateVcn"
        >
          <i class="i-mdi-plus" aria-hidden="true" />
          <span>{{ isEn ? 'Create VCN' : '创建 VCN' }}</span>
        </button>
        <button
          type="button"
          class="rw-btn rw-btn-sm"
          :disabled="!tenantId || overviewLoading || detailLoading"
          @click="loadOverview(true)"
        >
          <i class="i-mdi-refresh" :class="{ 'rw-spin': overviewLoading || detailLoading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
        </button>
      </div>
    </header>

    <PageErrorNotice v-if="overviewError">
      <span>{{ overviewError }}</span>
      <GhostBtn @click="loadOverview(true)">{{ t('tenant.common.retry') }}</GhostBtn>
    </PageErrorNotice>

    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-lan rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a cloud account and region in the top bar' : '请先在顶部导航栏选择目标账号与区域' }}</strong>
      <p>{{ isEn ? 'VCNs, subnets, route tables, and gateways are scoped to the active region.' : 'VCN、子网、路由表与网关均为区域级资源，切换顶栏区域即可实时联动查看。' }}</p>
    </div>

    <template v-else>
      <!-- 4-Column Neutral KPI Strip -->
      <section class="rw-kpi-grid" aria-label="Networking summary">
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Virtual Cloud Networks' : '虚拟云网络 (VCN)' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.vcnCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? (isEn ? `${overview.summary.subnetCount} subnets total` : `共 ${overview.summary.subnetCount} 个子网`) : '—' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Route Tables & Security' : '路由表与安全策略' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.routeTableCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? (isEn ? `${overview.summary.securityListCount} security lists · ${overview.summary.nsgCount} NSGs` : `${overview.summary.securityListCount} 个安全列表 · ${overview.summary.nsgCount} 个 NSG`) : '—' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Gateways' : '网络网关' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.gatewayCount : '—' }}</div>
          <div class="rw-kpi-sub">{{ overview ? `IGW ${overview.summary.internetGatewayCount} · NAT ${overview.summary.natGatewayCount} · SGW ${overview.summary.serviceGatewayCount}` : '—' }}</div>
        </article>
        <article class="rw-kpi-card">
          <div class="rw-kpi-label">{{ isEn ? 'Reserved Public IPs' : '区域保留公网 IP' }}</div>
          <div class="rw-kpi-value rw-mono">{{ overview ? overview.summary.publicIpCount : '—' }}</div>
          <div class="rw-kpi-sub rw-mono">{{ overview?.region || activeRegionLabel || '—' }}</div>
        </article>
      </section>

      <!-- Master-Detail Split Console -->
      <div class="rw-net-split">
        <!-- Left Rail: VCN Inventory & Reserved Public IPs -->
        <aside class="rw-card rw-vcn-rail">
          <div class="rw-card-head">
            <div class="rw-head-title-wrap">
              <h3>{{ isEn ? 'VCNs' : 'VCN 列表' }}</h3>
              <span class="rw-count-badge rw-mono">{{ overview?.vcns.length ?? 0 }}</span>
            </div>
          </div>

          <div class="rw-rail-search">
            <i class="i-mdi-magnify" aria-hidden="true" />
            <input v-model="vcnSearch" type="search" :placeholder="isEn ? 'Filter VCN or CIDR…' : '筛选 VCN 名称 / CIDR…'" />
          </div>

          <div v-if="overviewLoading && !overview" class="rw-sub-empty">
            {{ isEn ? 'Loading VCNs…' : '正在加载云端网络拓扑…' }}
          </div>
          <div v-else-if="!filteredVcns.length" class="rw-sub-empty rw-sub-empty-col">
            <i class="i-mdi-cloud-outline rw-empty-ic" aria-hidden="true" />
            <span>{{ isEn ? 'No VCNs in this region' : '当前区域暂无 VCN' }}</span>
            <button v-if="canManage" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateVcn">
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Create VCN' : '创建 VCN' }}</span>
            </button>
          </div>
          <div v-else class="rw-vcn-list">
            <button
              v-for="vcn in filteredVcns"
              :key="vcn.id"
              type="button"
              class="rw-vcn-item"
              :class="{ active: viewMode === 'vcn' && selectedVcnId === vcn.id }"
              @click="selectVcn(vcn.id)"
            >
              <div class="rw-vcn-item-top">
                <strong class="rw-vcn-name">{{ vcn.displayName || vcn.id }}</strong>
                <span class="rw-status-dot" :class="stateTone(vcn.lifecycleState)" :title="vcn.lifecycleState" />
              </div>
              <div class="rw-vcn-cidr rw-mono">
                <span>{{ vcn.cidrBlock || vcn.cidrBlocks?.[0] || '—' }}</span>
                <span v-if="vcn.ipv6CidrBlocks?.length" class="rw-mini-tag">IPv6</span>
              </div>
              <div class="rw-vcn-counts">
                <span>{{ isEn ? `${vcn.subnetCount ?? 0} Subnets` : `${vcn.subnetCount ?? 0} 子网` }}</span>
                <span>·</span>
                <span>{{ isEn ? `${vcn.routeTableCount ?? 0} Routes` : `${vcn.routeTableCount ?? 0} 路由` }}</span>
                <span>·</span>
                <span>{{ isEn ? `${vcn.gatewayCount ?? 0} GW` : `${vcn.gatewayCount ?? 0} 网关` }}</span>
              </div>
            </button>
          </div>

          <div class="rw-rail-foot">
            <button
              type="button"
              class="rw-rail-ip-btn"
              :class="{ active: viewMode === 'publicIps' }"
              @click="viewMode = 'publicIps'"
            >
              <span class="rw-rail-ip-left">
                <i class="i-mdi-ip-network-outline" aria-hidden="true" />
                <span>{{ isEn ? 'Reserved Public IPs' : '区域保留公网 IP' }}</span>
              </span>
              <span class="rw-count-badge rw-mono">{{ overview?.publicIps.length ?? 0 }}</span>
            </button>
          </div>
        </aside>

        <!-- Right Main Workspace -->
        <section class="rw-card rw-net-main">
          <!-- Mode A: Reserved Public IPs View -->
          <template v-if="viewMode === 'publicIps'">
            <div class="rw-card-head">
              <div class="rw-head-title-wrap">
                <h3>{{ isEn ? 'Regional Reserved Public IPs' : '区域保留公网 IP 列表' }}</h3>
                <span class="rw-count-badge rw-mono">{{ filteredPublicIps.length }}</span>
              </div>
              <div class="rw-head-tools">
                <div class="rw-search-box">
                  <i class="i-mdi-magnify" aria-hidden="true" />
                  <input v-model="publicIpSearch" type="search" :placeholder="isEn ? 'Search IP or name…' : '搜索 IP 或名称…'" />
                </div>
              </div>
            </div>

            <div v-if="!filteredPublicIps.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
              <i class="i-mdi-ip-network-outline rw-empty-ic" aria-hidden="true" />
              <span>{{ isEn ? 'No reserved public IPs in this region.' : '当前区域暂无保留公网 IP。' }}</span>
            </div>
            <div v-else class="rw-table-wrap">
              <table class="rw-table">
                <thead>
                  <tr>
                    <th>{{ isEn ? 'IP Address' : 'IP 地址' }}</th>
                    <th>{{ isEn ? 'Name' : '名称' }}</th>
                    <th>{{ isEn ? 'State' : '状态' }}</th>
                    <th>{{ isEn ? 'Assignment' : '绑定目标' }}</th>
                    <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="ip in filteredPublicIps" :key="ip.id">
                    <td><RedwoodCopyValue :value="ip.ipAddress" /></td>
                    <td>
                      <div class="rw-cell-title">{{ ip.displayName || '—' }}</div>
                      <div class="rw-cell-sub"><RedwoodCopyValue :value="ip.id" truncate /></div>
                    </td>
                    <td>
                      <span class="rw-status-tag" :class="stateTone(ip.lifecycleState)">
                        <span class="rw-dot" aria-hidden="true" />
                        {{ ip.lifecycleState }}
                      </span>
                    </td>
                    <td class="rw-mono">
                      <template v-if="ip.assignedEntityId">
                        <span class="rw-pill">{{ ip.assignedEntityType || 'ENTITY' }}</span>
                        <div class="rw-cell-sub"><RedwoodCopyValue :value="ip.assignedEntityId" truncate /></div>
                      </template>
                      <span v-else class="rw-muted">{{ isEn ? 'Unassigned' : '未绑定' }}</span>
                    </td>
                    <td class="rw-mono rw-muted">{{ ip.timeCreated || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </template>

          <!-- Mode B: Selected VCN Detail Console -->
          <template v-else>
            <div v-if="detailLoading && !detail" class="rw-sub-empty rw-empty-lg">
              {{ isEn ? 'Loading VCN resources…' : '正在加载 VCN 详细配置（子网 / 路由表 / 安全列表 / 网关）…' }}
            </div>
            <PageErrorNotice v-else-if="detailError" class="rw-pane-err">
              <span>{{ detailError }}</span>
              <GhostBtn @click="loadVcnDetail()">{{ t('tenant.common.retry') }}</GhostBtn>
            </PageErrorNotice>
            <div v-else-if="!detail" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
              <i class="i-mdi-lan rw-empty-ic" aria-hidden="true" />
              <span>{{ isEn ? 'Select a VCN on the left to inspect its subnets, route tables, security lists, and gateways.' : '请在左侧选择一个 VCN，查看并管理其子网、路由表、安全列表与网关。' }}</span>
            </div>
            <template v-else>
              <!-- VCN Metadata Strip -->
              <div class="rw-vcn-head">
                <div class="rw-vcn-head-info">
                  <div class="rw-vcn-head-title">
                    <h2>{{ detail.vcn.displayName || detail.vcn.id }}</h2>
                    <span class="rw-status-tag" :class="stateTone(detail.vcn.lifecycleState)">
                      <span class="rw-dot" aria-hidden="true" />
                      {{ detail.vcn.lifecycleState }}
                    </span>
                  </div>
                  <div class="rw-vcn-meta-row rw-mono">
                    <span>CIDR: <strong>{{ detail.vcn.cidrBlocks.join(', ') || detail.vcn.cidrBlock }}</strong></span>
                    <span v-if="detail.vcn.ipv6CidrBlocks.length">IPv6: <strong>{{ detail.vcn.ipv6CidrBlocks.join(', ') }}</strong></span>
                    <span v-if="detail.vcn.vcnDomainName">DNS: {{ detail.vcn.vcnDomainName }}</span>
                    <span v-if="detail.vcn.timeCreated">{{ detail.vcn.timeCreated }}</span>
                  </div>
                  <div class="rw-vcn-ocid-row">
                    <span class="rw-ocid-label">OCID</span>
                    <RedwoodCopyValue :value="detail.vcn.id" truncate show-copy-label />
                  </div>
                </div>
                <div class="rw-vcn-head-actions">
                  <button
                    type="button"
                    class="rw-btn rw-btn-xs"
                    :disabled="detailLoading"
                    @click="loadVcnDetail()"
                  >
                    <i class="i-mdi-refresh" :class="{ 'rw-spin': detailLoading }" aria-hidden="true" />
                    <span>{{ isEn ? 'Reload VCN' : '刷新当前 VCN' }}</span>
                  </button>
                  <button
                    v-if="canManage"
                    type="button"
                    class="rw-btn rw-btn-xs rw-btn-danger-outline"
                    :disabled="submitting"
                    @click="handleDeleteVcn"
                  >
                    <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                    <span>{{ isEn ? 'Delete VCN' : '删除 VCN' }}</span>
                  </button>
                </div>
              </div>

              <!-- OCI VCN Resource Sub-Tabs -->
              <div class="rw-subtab-strip" role="tablist">
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'subnets'" @click="activeTab = 'subnets'">
                  <i class="i-mdi-server-network" aria-hidden="true" />
                  <span>{{ isEn ? 'Subnets' : '子网' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ detail.subnets.length }}</span>
                </button>
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'routeTables'" @click="activeTab = 'routeTables'">
                  <i class="i-mdi-routes" aria-hidden="true" />
                  <span>{{ isEn ? 'Route Tables' : '路由表' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ detail.routeTables.length }}</span>
                </button>
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'securityLists'" @click="activeTab = 'securityLists'">
                  <i class="i-mdi-shield-lock-outline" aria-hidden="true" />
                  <span>{{ isEn ? 'Security Lists' : '安全列表' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ detail.securityLists.length }}</span>
                </button>
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'gateways'" @click="activeTab = 'gateways'">
                  <i class="i-mdi-router-network" aria-hidden="true" />
                  <span>{{ isEn ? 'Gateways' : '网关' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ totalGatewaysCount }}</span>
                </button>
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'nsgs'" @click="activeTab = 'nsgs'">
                  <i class="i-mdi-security-network" aria-hidden="true" />
                  <span>{{ isEn ? 'NSGs' : '网络安全组' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ detail.nsgs.length }}</span>
                </button>
                <button type="button" role="tab" class="rw-subtab" :aria-selected="activeTab === 'dhcp'" @click="activeTab = 'dhcp'">
                  <i class="i-mdi-dns-outline" aria-hidden="true" />
                  <span>{{ isEn ? 'DHCP Options' : 'DHCP 选项' }}</span>
                  <span class="rw-tab-cnt rw-mono">{{ detail.dhcpOptions.length }}</span>
                </button>
              </div>

              <!-- TAB 1: SUBNETS -->
              <div v-if="activeTab === 'subnets'" class="rw-tab-panel">
                <div class="rw-panel-toolbar">
                  <div class="rw-chip-group">
                    <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'ALL' }" @click="subnetAccessFilter = 'ALL'">{{ isEn ? 'All' : '全部' }}</button>
                    <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'PUBLIC' }" @click="subnetAccessFilter = 'PUBLIC'">{{ isEn ? 'Public' : '公有子网' }}</button>
                    <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'PRIVATE' }" @click="subnetAccessFilter = 'PRIVATE'">{{ isEn ? 'Private' : '私有子网' }}</button>
                  </div>
                  <div class="rw-head-tools">
                    <div class="rw-search-box">
                      <i class="i-mdi-magnify" aria-hidden="true" />
                      <input v-model="subnetSearch" type="search" :placeholder="isEn ? 'Filter subnets…' : '搜索子网或 CIDR…'" />
                    </div>
                    <button v-if="canManage" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateSubnet">
                      <i class="i-mdi-plus" aria-hidden="true" />
                      <span>{{ isEn ? 'Create Subnet' : '创建子网' }}</span>
                    </button>
                  </div>
                </div>

                <div v-if="!filteredSubnets.length" class="rw-sub-empty rw-empty-lg">
                  {{ isEn ? 'No subnets match the current filter.' : '暂无匹配的子网记录。' }}
                </div>
                <div v-else class="rw-table-wrap">
                  <table class="rw-table">
                    <thead>
                      <tr>
                        <th>{{ isEn ? 'Subnet' : '子网名称' }}</th>
                        <th>{{ isEn ? 'CIDR Block' : 'CIDR 网段' }}</th>
                        <th>{{ isEn ? 'Access' : '访问类型' }}</th>
                        <th>{{ isEn ? 'Route Table' : '关联路由表' }}</th>
                        <th>{{ isEn ? 'Security Lists' : '安全列表' }}</th>
                        <th>{{ isEn ? 'State' : '状态' }}</th>
                        <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="sub in filteredSubnets" :key="sub.id">
                        <td>
                          <div class="rw-cell-title">{{ sub.displayName || sub.id }}</div>
                          <div class="rw-cell-sub"><RedwoodCopyValue :value="sub.id" truncate /></div>
                          <div v-if="sub.subnetDomainName" class="rw-cell-sub rw-mono">{{ sub.subnetDomainName }}</div>
                        </td>
                        <td class="rw-mono">
                          <div>{{ sub.cidrBlock }}</div>
                          <div v-if="sub.ipv6CidrBlock" class="rw-cell-sub">{{ sub.ipv6CidrBlock }}</div>
                          <div v-if="sub.virtualRouterIp" class="rw-cell-sub">GW: {{ sub.virtualRouterIp }}</div>
                        </td>
                        <td>
                          <span class="rw-pill" :class="sub.accessType === 'PUBLIC' ? 'is-public' : 'is-private'">
                            {{ sub.accessType === 'PUBLIC' ? (isEn ? 'Public' : '公有') : (isEn ? 'Private' : '私有') }}
                          </span>
                          <div class="rw-cell-sub">{{ sub.availabilityDomain ? sub.availabilityDomain : (isEn ? 'Regional' : '区域级') }}</div>
                        </td>
                        <td>
                          <button
                            v-if="sub.routeTableId"
                            type="button"
                            class="rw-inline-link"
                            @click="jumpToRouteTable(sub.routeTableId)"
                          >
                            {{ sub.routeTableName || sub.routeTableId.slice(-10) }}
                          </button>
                          <span v-else class="rw-muted">—</span>
                        </td>
                        <td>
                          <div class="rw-sl-links">
                            <button
                              v-for="(slId, idx) in sub.securityListIds"
                              :key="slId"
                              type="button"
                              class="rw-inline-link"
                              @click="jumpToSecurityList(slId)"
                            >
                              {{ sub.securityListNames[idx] || slId.slice(-10) }}
                            </button>
                          </div>
                        </td>
                        <td>
                          <span class="rw-status-tag" :class="stateTone(sub.lifecycleState)">
                            <span class="rw-dot" aria-hidden="true" />
                            {{ sub.lifecycleState }}
                          </span>
                        </td>
                        <td v-if="canManage" class="rw-col-act">
                          <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" @click="handleDeleteSubnet(sub.id, sub.displayName)">
                            <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                          </button>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </div>

              <!-- TAB 2: ROUTE TABLES -->
              <div v-else-if="activeTab === 'routeTables'" class="rw-tab-panel">
                <div class="rw-panel-toolbar">
                  <div class="rw-selector-pills">
                    <button
                      v-for="rt in detail.routeTables"
                      :key="rt.id"
                      type="button"
                      class="rw-chip"
                      :class="{ active: activeRouteTable?.id === rt.id }"
                      @click="selectedRouteTableId = rt.id"
                    >
                      <span>{{ rt.displayName || rt.id.slice(-10) }}</span>
                      <span v-if="rt.isDefault" class="rw-def-tag">{{ isEn ? 'Default' : '默认' }}</span>
                      <span class="rw-mono">({{ rt.routeRules.length }})</span>
                    </button>
                  </div>
                  <button v-if="canManage && activeRouteTable" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openAddRouteRule">
                    <i class="i-mdi-plus" aria-hidden="true" />
                    <span>{{ isEn ? 'Add Route Rule' : '添加路由规则' }}</span>
                  </button>
                </div>

                <template v-if="activeRouteTable">
                  <div class="rw-submeta-bar">
                    <span>OCID:</span>
                    <RedwoodCopyValue :value="activeRouteTable.id" truncate show-copy-label />
                  </div>
                  <div v-if="!activeRouteTable.routeRules.length" class="rw-sub-empty rw-empty-lg">
                    {{ isEn ? 'No route rules configured in this route table.' : '当前路由表暂无路由规则。' }}
                  </div>
                  <div v-else class="rw-table-wrap">
                    <table class="rw-table">
                      <thead>
                        <tr>
                          <th>{{ isEn ? 'Target Type' : '目标类型' }}</th>
                          <th>{{ isEn ? 'Destination' : '目标网段 (CIDR)' }}</th>
                          <th>{{ isEn ? 'Target Gateway' : '目标网络实体' }}</th>
                          <th>{{ isEn ? 'Description' : '描述' }}</th>
                          <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="rule in activeRouteTable.routeRules" :key="`${rule.index}-${rule.destination}-${rule.networkEntityId}`">
                          <td><span class="rw-pill">{{ rule.networkEntityType }}</span></td>
                          <td class="rw-mono">
                            <div><strong>{{ rule.destination }}</strong></div>
                            <div class="rw-cell-sub">{{ rule.destinationType }}</div>
                          </td>
                          <td>
                            <div v-if="rule.networkEntityName" class="rw-cell-title">{{ rule.networkEntityName }}</div>
                            <div class="rw-cell-sub"><RedwoodCopyValue :value="rule.networkEntityId" truncate /></div>
                          </td>
                          <td class="rw-muted">{{ rule.description || '—' }}</td>
                          <td v-if="canManage" class="rw-col-act">
                            <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" @click="handleDeleteRouteRule(rule.index, rule.destination)">
                              <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                            </button>
                          </td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </template>
              </div>

              <!-- TAB 3: SECURITY LISTS -->
              <div v-else-if="activeTab === 'securityLists'" class="rw-tab-panel">
                <div class="rw-panel-toolbar">
                  <div class="rw-selector-pills">
                    <button
                      v-for="sl in detail.securityLists"
                      :key="sl.id"
                      type="button"
                      class="rw-chip"
                      :class="{ active: activeSecurityList?.id === sl.id }"
                      @click="selectedSecurityListId = sl.id"
                    >
                      <span>{{ sl.displayName || sl.id.slice(-10) }}</span>
                      <span v-if="sl.isDefault" class="rw-def-tag">{{ isEn ? 'Default' : '默认' }}</span>
                    </button>
                  </div>
                  <div class="rw-head-tools">
                    <div class="rw-chip-group">
                      <button type="button" class="rw-chip" :class="{ active: secRuleDirection === 'ingress' }" @click="secRuleDirection = 'ingress'">
                        {{ isEn ? 'Ingress' : '入站规则' }} ({{ activeSecurityList?.ingressSecurityRules.length ?? 0 }})
                      </button>
                      <button type="button" class="rw-chip" :class="{ active: secRuleDirection === 'egress' }" @click="secRuleDirection = 'egress'">
                        {{ isEn ? 'Egress' : '出站规则' }} ({{ activeSecurityList?.egressSecurityRules.length ?? 0 }})
                      </button>
                    </div>
                    <button v-if="canManage && activeSecurityList" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openAddSecRule">
                      <i class="i-mdi-plus" aria-hidden="true" />
                      <span>{{ isEn ? 'Add Rule' : '添加规则' }}</span>
                    </button>
                  </div>
                </div>

                <template v-if="activeSecurityList">
                  <div class="rw-submeta-bar">
                    <span>OCID:</span>
                    <RedwoodCopyValue :value="activeSecurityList.id" truncate show-copy-label />
                  </div>
                  <div v-if="!activeSecurityRules.length" class="rw-sub-empty rw-empty-lg">
                    {{ isEn ? 'No rules in this direction.' : '该方向暂无安全规则。' }}
                  </div>
                  <div v-else class="rw-table-wrap">
                    <table class="rw-table">
                      <thead>
                        <tr>
                          <th>{{ secRuleDirection === 'ingress' ? (isEn ? 'Source CIDR' : '源网段') : (isEn ? 'Destination CIDR' : '目标网段') }}</th>
                          <th>{{ isEn ? 'Protocol' : 'IP 协议' }}</th>
                          <th>{{ isEn ? 'Destination Ports' : '目标端口 / ICMP' }}</th>
                          <th>{{ isEn ? 'Mode' : '状态模式' }}</th>
                          <th>{{ isEn ? 'Description' : '描述' }}</th>
                          <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="(rule, idx) in activeSecurityRules" :key="`${secRuleDirection}-${idx}`">
                          <td class="rw-mono"><strong>{{ secRuleDirection === 'ingress' ? rule.source : rule.destination }}</strong></td>
                          <td><span class="rw-pill">{{ rule.protocolLabel || rule.protocol }}</span></td>
                          <td class="rw-mono">{{ rule.icmpInfo || rule.portRange || 'All' }}</td>
                          <td>{{ rule.isStateless ? (isEn ? 'Stateless' : '无状态') : (isEn ? 'Stateful' : '有状态') }}</td>
                          <td class="rw-muted">{{ rule.description || '—' }}</td>
                          <td v-if="canManage" class="rw-col-act">
                            <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" @click="handleDeleteSecRule(secRuleDirection, rule.index ?? idx)">
                              <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                            </button>
                          </td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </template>
              </div>

              <!-- TAB 4: GATEWAYS (IGW / NAT / SGW) -->
              <div v-else-if="activeTab === 'gateways'" class="rw-tab-panel rw-gw-sections">
                <!-- Internet Gateways -->
                <section class="rw-gw-block">
                  <div class="rw-gw-head">
                    <div class="rw-head-title-wrap">
                      <h4>{{ isEn ? 'Internet Gateways (IGW)' : '互联网网关 (Internet Gateways)' }}</h4>
                      <span class="rw-count-badge rw-mono">{{ detail.internetGateways.length }}</span>
                    </div>
                    <button v-if="canManage" type="button" class="rw-btn rw-btn-xs" @click="openCreateGateway('igw')">
                      <i class="i-mdi-plus" aria-hidden="true" />
                      <span>{{ isEn ? 'Create IGW' : '创建互联网网关' }}</span>
                    </button>
                  </div>
                  <div v-if="!detail.internetGateways.length" class="rw-gw-empty">{{ isEn ? 'No Internet Gateways.' : '暂无互联网网关' }}</div>
                  <div v-else class="rw-table-wrap">
                    <table class="rw-table">
                      <thead>
                        <tr>
                          <th>{{ isEn ? 'Name' : '名称' }}</th>
                          <th>{{ isEn ? 'Traffic' : '路由状态' }}</th>
                          <th>{{ isEn ? 'State' : '生命周期' }}</th>
                          <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                          <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="igw in detail.internetGateways" :key="igw.id">
                          <td>
                            <div class="rw-cell-title">{{ igw.displayName || igw.id }}</div>
                            <div class="rw-cell-sub"><RedwoodCopyValue :value="igw.id" truncate /></div>
                          </td>
                          <td>
                            <span class="rw-status-tag" :class="igw.isEnabled ? 'ok' : 'warn'">
                              <span class="rw-dot" aria-hidden="true" />
                              {{ igw.isEnabled ? (isEn ? 'Enabled' : '已启用') : (isEn ? 'Disabled' : '已停用') }}
                            </span>
                          </td>
                          <td><span class="rw-pill">{{ igw.lifecycleState }}</span></td>
                          <td class="rw-mono rw-muted">{{ igw.timeCreated || '—' }}</td>
                          <td v-if="canManage" class="rw-col-act">
                            <div class="rw-inline-acts">
                              <button type="button" class="rw-btn rw-btn-xs" :disabled="submitting" @click="handleToggleIgw(igw.id, !igw.isEnabled)">
                                <i :class="igw.isEnabled ? 'i-mdi-pause-circle-outline' : 'i-mdi-play-circle-outline'" aria-hidden="true" />
                                <span>{{ igw.isEnabled ? (isEn ? 'Disable' : '停用') : (isEn ? 'Enable' : '启用') }}</span>
                              </button>
                              <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" @click="handleDeleteGateway('igw', igw.id, igw.displayName)">
                                <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                              </button>
                            </div>
                          </td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </section>

                <!-- NAT Gateways -->
                <section class="rw-gw-block">
                  <div class="rw-gw-head">
                    <div class="rw-head-title-wrap">
                      <h4>{{ isEn ? 'NAT Gateways' : 'NAT 网关 (NAT Gateways)' }}</h4>
                      <span class="rw-count-badge rw-mono">{{ detail.natGateways.length }}</span>
                    </div>
                    <button v-if="canManage" type="button" class="rw-btn rw-btn-xs" @click="openCreateGateway('nat')">
                      <i class="i-mdi-plus" aria-hidden="true" />
                      <span>{{ isEn ? 'Create NAT' : '创建 NAT 网关' }}</span>
                    </button>
                  </div>
                  <div v-if="!detail.natGateways.length" class="rw-gw-empty">{{ isEn ? 'No NAT Gateways.' : '暂无 NAT 网关' }}</div>
                  <div v-else class="rw-table-wrap">
                    <table class="rw-table">
                      <thead>
                        <tr>
                          <th>{{ isEn ? 'Name' : '名称' }}</th>
                          <th>{{ isEn ? 'Public IP' : '出口公网 IP' }}</th>
                          <th>{{ isEn ? 'Traffic' : '流量状态' }}</th>
                          <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                          <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="nat in detail.natGateways" :key="nat.id">
                          <td>
                            <div class="rw-cell-title">{{ nat.displayName || nat.id }}</div>
                            <div class="rw-cell-sub"><RedwoodCopyValue :value="nat.id" truncate /></div>
                          </td>
                          <td><RedwoodCopyValue v-if="nat.natIp" :value="nat.natIp" /><span v-else class="rw-muted">—</span></td>
                          <td>
                            <span class="rw-status-tag" :class="nat.blockTraffic ? 'warn' : 'ok'">
                              <span class="rw-dot" aria-hidden="true" />
                              {{ nat.blockTraffic ? (isEn ? 'Blocked' : '已阻断') : (isEn ? 'Allowed' : '正常放行') }}
                            </span>
                          </td>
                          <td class="rw-mono rw-muted">{{ nat.timeCreated || '—' }}</td>
                          <td v-if="canManage" class="rw-col-act">
                            <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" @click="handleDeleteGateway('nat', nat.id, nat.displayName)">
                              <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                            </button>
                          </td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </section>

                <!-- Service Gateways -->
                <section class="rw-gw-block">
                  <div class="rw-gw-head">
                    <div class="rw-head-title-wrap">
                      <h4>{{ isEn ? 'Service Gateways' : '服务网关 (Service Gateways)' }}</h4>
                      <span class="rw-count-badge rw-mono">{{ detail.serviceGateways.length }}</span>
                    </div>
                  </div>
                  <div v-if="!detail.serviceGateways.length" class="rw-gw-empty">{{ isEn ? 'No Service Gateways.' : '暂无服务网关' }}</div>
                  <div v-else class="rw-table-wrap">
                    <table class="rw-table">
                      <thead>
                        <tr>
                          <th>{{ isEn ? 'Name' : '名称' }}</th>
                          <th>{{ isEn ? 'Services' : '关联服务' }}</th>
                          <th>{{ isEn ? 'State' : '状态' }}</th>
                          <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                        </tr>
                      </thead>
                      <tbody>
                        <tr v-for="sgw in detail.serviceGateways" :key="sgw.id">
                          <td>
                            <div class="rw-cell-title">{{ sgw.displayName || sgw.id }}</div>
                            <div class="rw-cell-sub"><RedwoodCopyValue :value="sgw.id" truncate /></div>
                          </td>
                          <td>{{ sgw.services.join(', ') || '—' }}</td>
                          <td><span class="rw-status-tag" :class="stateTone(sgw.lifecycleState)">{{ sgw.lifecycleState }}</span></td>
                          <td class="rw-mono rw-muted">{{ sgw.timeCreated || '—' }}</td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </section>
              </div>

              <!-- TAB 5: NETWORK SECURITY GROUPS (NSGs) -->
              <div v-else-if="activeTab === 'nsgs'" class="rw-tab-panel">
                <div v-if="!detail.nsgs.length" class="rw-sub-empty rw-empty-lg">
                  {{ isEn ? 'No Network Security Groups in this VCN.' : '当前 VCN 暂无网络安全组 (NSG)。' }}
                </div>
                <template v-else>
                  <div class="rw-panel-toolbar">
                    <div class="rw-selector-pills">
                      <button
                        v-for="nsg in detail.nsgs"
                        :key="nsg.id"
                        type="button"
                        class="rw-chip"
                        :class="{ active: activeNsg?.id === nsg.id }"
                        @click="selectedNsgId = nsg.id"
                      >
                        <span>{{ nsg.displayName || nsg.id.slice(-10) }}</span>
                        <span class="rw-mono">({{ nsg.ruleCount }})</span>
                      </button>
                    </div>
                  </div>
                  <template v-if="activeNsg">
                    <div class="rw-submeta-bar">
                      <span>OCID:</span>
                      <RedwoodCopyValue :value="activeNsg.id" truncate show-copy-label />
                    </div>
                    <div v-if="!activeNsg.rules.length" class="rw-sub-empty rw-empty-lg">
                      {{ isEn ? 'No security rules in this NSG.' : '该网络安全组暂无规则。' }}
                    </div>
                    <div v-else class="rw-table-wrap">
                      <table class="rw-table">
                        <thead>
                          <tr>
                            <th>{{ isEn ? 'Direction' : '方向' }}</th>
                            <th>{{ isEn ? 'Source / Destination' : '源 / 目标' }}</th>
                            <th>{{ isEn ? 'Protocol' : '协议' }}</th>
                            <th>{{ isEn ? 'Ports' : '端口' }}</th>
                            <th>{{ isEn ? 'Description' : '描述' }}</th>
                          </tr>
                        </thead>
                        <tbody>
                          <tr v-for="r in activeNsg.rules" :key="r.id || `${r.direction}-${r.source}-${r.destination}`">
                            <td><span class="rw-pill">{{ r.direction }}</span></td>
                            <td class="rw-mono">{{ r.direction === 'EGRESS' ? (r.destination || '—') : (r.source || '—') }}</td>
                            <td><span class="rw-pill">{{ r.protocolLabel || r.protocol }}</span></td>
                            <td class="rw-mono">{{ r.icmpInfo || r.portRange || 'All' }}</td>
                            <td class="rw-muted">{{ r.description || '—' }}</td>
                          </tr>
                        </tbody>
                      </table>
                    </div>
                  </template>
                </template>
              </div>

              <!-- TAB 6: DHCP OPTIONS -->
              <div v-else class="rw-tab-panel">
                <div v-if="!detail.dhcpOptions.length" class="rw-sub-empty rw-empty-lg">
                  {{ isEn ? 'No DHCP option sets found.' : '暂无 DHCP 选项配置。' }}
                </div>
                <div v-else class="rw-table-wrap">
                  <table class="rw-table">
                    <thead>
                      <tr>
                        <th>{{ isEn ? 'Name' : '名称' }}</th>
                        <th>{{ isEn ? 'DHCP Rules' : 'DNS 与搜索域配置' }}</th>
                        <th>{{ isEn ? 'State' : '状态' }}</th>
                        <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="opt in detail.dhcpOptions" :key="opt.id">
                        <td>
                          <div class="rw-cell-title">
                            {{ opt.displayName || opt.id }}
                            <span v-if="opt.isDefault" class="rw-def-tag">{{ isEn ? 'Default' : '默认' }}</span>
                          </div>
                          <div class="rw-cell-sub"><RedwoodCopyValue :value="opt.id" truncate /></div>
                        </td>
                        <td class="rw-mono">
                          <div v-for="line in opt.options" :key="line">{{ line }}</div>
                          <span v-if="!opt.options.length" class="rw-muted">—</span>
                        </td>
                        <td><span class="rw-status-tag" :class="stateTone(opt.lifecycleState)">{{ opt.lifecycleState }}</span></td>
                        <td class="rw-mono rw-muted">{{ opt.timeCreated || '—' }}</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </div>
            </template>
          </template>
        </section>
      </div>
    </template>

    <!-- Dialog 1: Create VCN -->
    <el-dialog v-model="createVcnOpen" :title="isEn ? 'Create Virtual Cloud Network' : '创建虚拟云网络 (VCN)'" width="480px" align-center append-to-body>
      <form id="rw-create-vcn-form" class="rw-dialog-form" @submit.prevent="submitCreateVcn">
        <div class="rw-field">
          <label>{{ isEn ? 'VCN Name' : 'VCN 名称' }}</label>
          <el-input v-model="vcnForm.displayName" :placeholder="isEn ? 'e.g. prod-vcn' : '例如：prod-vcn'" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'IPv4 CIDR Block' : 'IPv4 CIDR 网段' }}</label>
          <el-input v-model="vcnForm.cidrBlock" placeholder="10.0.0.0/16" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'DNS Label (Optional)' : 'DNS 标签（可选）' }}</label>
          <el-input v-model="vcnForm.dnsLabel" :placeholder="isEn ? 'Alphanumeric, max 15 chars' : '仅限字母数字，最多 15 字符'" maxlength="15" />
        </div>
        <label class="rw-check-row">
          <input v-model="vcnForm.quickSetup" type="checkbox" />
          <span>{{ isEn ? 'Auto-create Internet Gateway, 0.0.0.0/0 default route, and public subnet' : '一键初始化：自动创建互联网网关、默认 0.0.0.0/0 路由与公有子网' }}</span>
        </label>
        <label class="rw-check-row">
          <input v-model="vcnForm.isIpv6Enabled" type="checkbox" />
          <span>{{ isEn ? 'Assign an IPv6 /56 prefix automatically' : '自动分配 IPv6 /56 前缀' }}</span>
        </label>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="createVcnOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-create-vcn-form" :loading="submitting">{{ isEn ? 'Create VCN' : '确认创建' }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 2: Create Subnet -->
    <el-dialog v-model="createSubnetOpen" :title="isEn ? 'Create Subnet' : '创建子网 (Subnet)'" width="500px" align-center append-to-body>
      <form id="rw-create-subnet-form" class="rw-dialog-form" @submit.prevent="submitCreateSubnet">
        <div class="rw-field">
          <label>{{ isEn ? 'Subnet Name' : '子网名称' }}</label>
          <el-input v-model="subnetForm.displayName" :placeholder="isEn ? 'e.g. public-subnet-a' : '例如：public-subnet-a'" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'CIDR Block (within VCN CIDR)' : '子网 CIDR（需位于 VCN 网段内）' }}</label>
          <el-input v-model="subnetForm.cidrBlock" placeholder="10.0.1.0/24" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Subnet Access' : '访问类型' }}</label>
          <div class="rw-radio-pair">
            <label class="rw-check-row"><input v-model="subnetForm.accessType" type="radio" value="PUBLIC" /><span>{{ isEn ? 'Public Subnet (allows public IP)' : '公有子网（允许分配公网 IP）' }}</span></label>
            <label class="rw-check-row"><input v-model="subnetForm.accessType" type="radio" value="PRIVATE" /><span>{{ isEn ? 'Private Subnet (no public IP)' : '私有子网（禁止公网 IP）' }}</span></label>
          </div>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Route Table' : '关联路由表' }}</label>
          <el-select v-model="subnetForm.routeTableId" style="width:100%">
            <el-option v-for="rt in detail?.routeTables || []" :key="rt.id" :value="rt.id" :label="rt.displayName || rt.id" />
          </el-select>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Security List' : '关联安全列表' }}</label>
          <el-select v-model="subnetForm.securityListId" style="width:100%">
            <el-option v-for="sl in detail?.securityLists || []" :key="sl.id" :value="sl.id" :label="sl.displayName || sl.id" />
          </el-select>
        </div>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="createSubnetOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-create-subnet-form" :loading="submitting">{{ isEn ? 'Create Subnet' : '确认创建' }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 3: Add Route Rule -->
    <el-dialog v-model="addRouteOpen" :title="isEn ? 'Add Route Rule' : '添加路由规则'" width="500px" align-center append-to-body>
      <form id="rw-add-route-form" class="rw-dialog-form" @submit.prevent="submitAddRouteRule">
        <div class="rw-field">
          <label>{{ isEn ? 'Destination CIDR Block' : '目标网段 (CIDR)' }}</label>
          <el-input v-model="routeForm.destination" placeholder="0.0.0.0/0" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Target Gateway / Network Entity' : '目标网关（支持下拉选择或直接粘贴 OCID）' }}</label>
          <el-select v-model="routeForm.networkEntityId" filterable allow-create default-first-option style="width:100%" :placeholder="isEn ? 'Select gateway or enter OCID' : '选择已有网关或输入实体 OCID'">
            <el-option v-for="gw in gatewayChoices" :key="gw.id" :value="gw.id" :label="gw.label" />
          </el-select>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Description (Optional)' : '规则描述（可选）' }}</label>
          <el-input v-model="routeForm.description" :placeholder="isEn ? 'e.g. Default route to Internet' : '例如：默认出网路由'" />
        </div>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="addRouteOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-add-route-form" :loading="submitting">{{ isEn ? 'Add Rule' : '添加规则' }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 4: Add Security List Rule -->
    <el-dialog v-model="addSecRuleOpen" :title="isEn ? 'Add Security List Rule' : '添加安全列表规则'" width="520px" align-center append-to-body>
      <form id="rw-add-sec-form" class="rw-dialog-form" @submit.prevent="submitAddSecRule">
        <div class="rw-field">
          <label>{{ isEn ? 'Direction' : '流量方向' }}</label>
          <div class="rw-radio-pair">
            <label class="rw-check-row"><input v-model="secRuleForm.direction" type="radio" value="ingress" /><span>{{ isEn ? 'Ingress (Inbound)' : '入站 (Ingress)' }}</span></label>
            <label class="rw-check-row"><input v-model="secRuleForm.direction" type="radio" value="egress" /><span>{{ isEn ? 'Egress (Outbound)' : '出站 (Egress)' }}</span></label>
          </div>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Quick Presets' : '常用端口模板' }}</label>
          <div class="rw-preset-row">
            <button type="button" class="rw-chip" @click="applyPortPreset('6', '22', '22', 'SSH')">SSH (22)</button>
            <button type="button" class="rw-chip" @click="applyPortPreset('6', '80', '80', 'HTTP')">HTTP (80)</button>
            <button type="button" class="rw-chip" @click="applyPortPreset('6', '443', '443', 'HTTPS')">HTTPS (443)</button>
            <button type="button" class="rw-chip" @click="applyPortPreset('all', '', '', 'All Traffic')">{{ isEn ? 'All Traffic' : '放行全部' }}</button>
          </div>
        </div>
        <div class="rw-field-2col">
          <div class="rw-field">
            <label>{{ secRuleForm.direction === 'ingress' ? (isEn ? 'Source CIDR' : '源 CIDR') : (isEn ? 'Destination CIDR' : '目标 CIDR') }}</label>
            <el-input v-model="secRuleForm.cidr" placeholder="0.0.0.0/0" />
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'IP Protocol' : 'IP 协议' }}</label>
            <el-select v-model="secRuleForm.protocol" style="width:100%">
              <el-option value="6" label="TCP (6)" />
              <el-option value="17" label="UDP (17)" />
              <el-option value="1" label="ICMP (1)" />
              <el-option value="all" :label="isEn ? 'All Protocols' : '全部协议 (All)'" />
            </el-select>
          </div>
        </div>
        <div v-if="secRuleForm.protocol === '6' || secRuleForm.protocol === '17'" class="rw-field-2col">
          <div class="rw-field">
            <label>{{ isEn ? 'Port Min (Blank = All)' : '起始端口（留空为全部）' }}</label>
            <el-input v-model="secRuleForm.portMin" placeholder="e.g. 443" />
          </div>
          <div class="rw-field">
            <label>{{ isEn ? 'Port Max' : '结束端口（留空同起始）' }}</label>
            <el-input v-model="secRuleForm.portMax" placeholder="e.g. 443" />
          </div>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Description (Optional)' : '规则描述（可选）' }}</label>
          <el-input v-model="secRuleForm.description" />
        </div>
        <label class="rw-check-row">
          <input v-model="secRuleForm.isStateless" type="checkbox" />
          <span>{{ isEn ? 'Stateless rule' : '无状态规则 (Stateless)' }}</span>
        </label>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="addSecRuleOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-add-sec-form" :loading="submitting">{{ isEn ? 'Add Rule' : '添加规则' }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 5: Create Gateway -->
    <el-dialog v-model="createGatewayOpen" :title="gatewayKind === 'igw' ? (isEn ? 'Create Internet Gateway' : '创建互联网网关') : (isEn ? 'Create NAT Gateway' : '创建 NAT 网关')" width="440px" align-center append-to-body>
      <form id="rw-create-gw-form" class="rw-dialog-form" @submit.prevent="submitCreateGateway">
        <div class="rw-field">
          <label>{{ isEn ? 'Display Name' : '网关名称' }}</label>
          <el-input v-model="gatewayForm.displayName" :placeholder="gatewayKind === 'igw' ? 'igw-main' : 'nat-main'" />
        </div>
        <label v-if="gatewayKind === 'igw'" class="rw-check-row">
          <input v-model="gatewayForm.isEnabled" type="checkbox" />
          <span>{{ isEn ? 'Enable routing immediately' : '创建后立即启用路由' }}</span>
        </label>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="createGatewayOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-create-gw-form" :loading="submitting">{{ isEn ? 'Create' : '确认创建' }}</PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.rw-net-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-net-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-net-title-group { display: flex; align-items: center; gap: 14px; min-width: 0; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-net-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-net-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-meta-chip {
  display: inline-flex; align-items: center; gap: 4px; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-net-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card {
  padding: 14px 16px; border: 1px solid var(--rw-border);
  border-radius: 4px; background: var(--rw-surface); display: flex; flex-direction: column; gap: 6px;
}
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.rw-card {
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
  display: flex; flex-direction: column; min-width: 0; overflow: hidden;
}
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 52px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); max-width: 520px; }

.rw-net-split { display: grid; grid-template-columns: 290px minmax(0, 1fr); gap: 16px; align-items: stretch; min-height: 540px; }
.rw-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; min-width: 0; }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-count-badge {
  padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}

.rw-rail-search {
  display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-bottom: 1px solid var(--rw-divider);
}
.rw-rail-search i { color: var(--rw-text-muted); font-size: 16px; flex: none; }
.rw-rail-search input { flex: 1; min-width: 0; border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 13px; outline: none; }

.rw-vcn-list { flex: 1; overflow-y: auto; max-height: 540px; display: flex; flex-direction: column; }
.rw-vcn-item {
  width: 100%; text-align: left; border: 0; border-bottom: 1px solid var(--rw-divider);
  background: transparent; padding: 12px 14px; cursor: pointer; display: flex; flex-direction: column; gap: 5px;
  transition: background-color 140ms ease;
}
.rw-vcn-item:hover { background: var(--rw-hover); }
.rw-vcn-item.active { background: var(--rw-pine-bg); }
.rw-vcn-item-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-vcn-name { font-size: 13.5px; font-weight: 600; color: var(--rw-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-vcn-item.active .rw-vcn-name { color: var(--rw-pine); }
.rw-status-dot { width: 8px; height: 8px; border-radius: 50%; flex: none; background: var(--rw-text-muted); }
.rw-status-dot.ok { background: #1a7f37; }
.rw-status-dot.warn { background: #b45309; }
.rw-status-dot.danger { background: #c43625; }
.rw-vcn-cidr { display: flex; align-items: center; gap: 6px; font-size: 12px; color: var(--rw-text-2); }
.rw-mini-tag { padding: 0 5px; border-radius: 3px; font-size: 10.5px; font-weight: 600; background: var(--rw-surface); border: 1px solid var(--rw-border); color: var(--rw-pine); }
.rw-vcn-counts { display: flex; align-items: center; gap: 5px; font-size: 11.5px; color: var(--rw-text-muted); }

.rw-rail-foot { padding: 10px 12px; border-top: 1px solid var(--rw-divider); margin-top: auto; }
.rw-rail-ip-btn {
  width: 100%; display: flex; align-items: center; justify-content: space-between; gap: 8px;
  padding: 9px 10px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
  color: var(--rw-text); font: inherit; font-size: 12.5px; font-weight: 600; cursor: pointer;
}
.rw-rail-ip-btn:hover { background: var(--rw-hover); }
.rw-rail-ip-btn.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-rail-ip-left { display: inline-flex; align-items: center; gap: 7px; }

.rw-vcn-head {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 14px; flex-wrap: wrap;
  padding: 16px 18px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-vcn-head-info { display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.rw-vcn-head-title { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.rw-vcn-head-title h2 { margin: 0; font-size: 16px; font-weight: 600; color: var(--rw-text); }
.rw-vcn-meta-row { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; font-size: 12px; color: var(--rw-text-2); }
.rw-vcn-ocid-row { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--rw-text-muted); }
.rw-ocid-label { font-size: 11px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.4px; color: var(--rw-text-muted); }
.rw-vcn-head-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }

.rw-subtab-strip {
  display: flex; align-items: stretch; gap: 2px; padding: 0 16px; overflow-x: auto;
  border-bottom: 1px solid var(--rw-border); background: var(--rw-surface);
}
.rw-subtab {
  position: relative; display: inline-flex; align-items: center; gap: 6px; padding: 11px 12px;
  border: 0; background: transparent; color: var(--rw-text-2); font: inherit; font-size: 13px; font-weight: 600;
  white-space: nowrap; cursor: pointer;
}
.rw-subtab:hover { color: var(--rw-text); background: var(--rw-hover); }
.rw-subtab[aria-selected='true'] { color: var(--rw-pine); }
.rw-subtab[aria-selected='true']::after {
  content: ''; position: absolute; inset: auto 8px 0 8px; border-bottom: 3px solid var(--rw-pine);
}
.rw-tab-cnt { padding: 0 6px; border-radius: 999px; background: var(--rw-banner); border: 1px solid var(--rw-border); font-size: 11px; }

.rw-tab-panel { display: flex; flex-direction: column; flex: 1; min-width: 0; }
.rw-panel-toolbar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 11px 16px; border-bottom: 1px solid var(--rw-divider);
}
.rw-selector-pills, .rw-chip-group, .rw-preset-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-chip {
  display: inline-flex; align-items: center; gap: 5px; height: 26px; padding: 0 10px;
  border: 1px solid var(--rw-border); border-radius: 999px; background: var(--rw-surface); color: var(--rw-text-2);
  font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-chip.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-def-tag {
  padding: 0 5px; border-radius: 3px; font-size: 10.5px; font-weight: 600;
  background: var(--rw-banner); border: 1px solid var(--rw-border); color: var(--rw-text-2);
}

.rw-head-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-search-box {
  display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 150px; outline: none; }

.rw-submeta-bar {
  display: flex; align-items: center; gap: 8px; padding: 8px 16px; font-size: 12px; color: var(--rw-text-muted);
  border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}

.rw-table-wrap { width: 100%; overflow-x: auto; }
.rw-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-table th {
  text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-muted);
  border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap;
}
.rw-table td {
  padding: 11px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: top;
}
.rw-table tbody tr:hover { background: var(--rw-hover); }
.rw-cell-title { font-weight: 600; color: var(--rw-text); display: inline-flex; align-items: center; gap: 6px; }
.rw-cell-sub { font-size: 11.5px; color: var(--rw-text-muted); margin-top: 2px; }
.rw-col-act { text-align: right; white-space: nowrap; width: 1%; }
.rw-inline-acts { display: inline-flex; align-items: center; gap: 6px; }
.rw-sl-links { display: flex; flex-direction: column; align-items: flex-start; gap: 3px; }
.rw-inline-link {
  border: 0; background: transparent; padding: 0; color: var(--rw-pine); font: inherit; font-size: 12.5px; font-weight: 600;
  cursor: pointer; text-align: left;
}
.rw-inline-link:hover { text-decoration: underline; }

.rw-gw-sections { padding: 14px 16px; gap: 16px; }
.rw-gw-block { border: 1px solid var(--rw-border); border-radius: 4px; overflow: hidden; }
.rw-gw-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-gw-head h4 { margin: 0; font-size: 13.5px; font-weight: 600; color: var(--rw-text); }
.rw-gw-empty { padding: 20px 16px; text-align: center; font-size: 12.5px; color: var(--rw-text-muted); }

.rw-pill {
  display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600;
  border: 1px solid var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2); white-space: nowrap;
}
.rw-pill.is-public { border-color: var(--rw-pine-border); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-pill.is-private { border-color: var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2); }

.rw-status-tag {
  display: inline-flex; align-items: center; gap: 5px; padding: 2px 8px; border-radius: 999px; font-size: 11.5px; font-weight: 600;
  border: 1px solid var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2); white-space: nowrap;
}
.rw-status-tag.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-status-tag.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-status-tag.danger { border-color: rgba(196, 54, 37, 0.35); background: rgba(196, 54, 37, 0.1); color: #c43625; }
.rw-dot { width: 6px; height: 6px; border-radius: 50%; background: currentColor; }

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
.rw-btn-danger-outline { border-color: rgba(196, 54, 37, 0.35); color: #c43625; }
.rw-btn-danger-outline:hover:not(:disabled) { background: rgba(196, 54, 37, 0.08); border-color: #c43625; }

.rw-pane-err { margin: 12px 16px; }
.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; flex: 1; }
.rw-sub-empty-col { flex-direction: column; gap: 8px; text-align: center; }
.rw-empty-lg { padding: 48px 18px; }
.rw-empty-ic { font-size: 30px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-dialog-form { display: flex; flex-direction: column; gap: 14px; }
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field > label { font-size: 12.5px; font-weight: 600; color: var(--rw-text); }
.rw-field-2col { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.rw-radio-pair { display: flex; flex-direction: column; gap: 8px; }
.rw-check-row { display: inline-flex; align-items: center; gap: 8px; font-size: 13px; color: var(--rw-text-2); cursor: pointer; }
.rw-check-row input { accent-color: var(--rw-pine); cursor: pointer; }

@media (max-width: 1120px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-net-split { grid-template-columns: 1fr; }
  .rw-vcn-list { max-height: 280px; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
  .rw-field-2col { grid-template-columns: 1fr; }
}
</style>
