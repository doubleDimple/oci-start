<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { isCancel } from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import {
  createOciReservedPublicIp,
  createOciSubnet,
  createOciVcn,
  deleteOciReservedPublicIp,
  deleteOciSubnet,
  deleteOciVcn,
  getOciNetworkOverview,
  getOciVcnDetail,
  mutateOciInternetGateway,
  mutateOciNatGateway,
  mutateOciRouteRule,
  mutateOciSecurityRule,
  updateOciReservedPublicIp,
  type OciNetworkOverview,
  type OciPublicIpItem,
  type OciVcnDetail,
} from '@/api/ociNetwork'
import { tenantError } from '@/api/tenant'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type TopTab = 'vcns' | 'publicIps'
type VcnDetailTab = 'info' | 'subnets' | 'gateways' | 'security' | 'routing' | 'dhcp'
type SecuritySubView = 'securityLists' | 'nsgs'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const compact = useCompactViewport()
const expandedRecords = reactive(new Set<string>())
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

// Navigation state: Top-level tabs (VCNs list / Reserved Public IPs) & VCN drill-down
const topTab = ref<TopTab>('vcns')
const activeVcnId = ref('')
const vcnTab = ref<VcnDetailTab>('subnets')
const securitySubView = ref<SecuritySubView>('securityLists')

const inVcnDetail = computed(() => topTab.value === 'vcns' && Boolean(activeVcnId.value))

// Data states
const overview = ref<OciNetworkOverview | null>(null)
const overviewLoading = ref(false)
const overviewError = ref('')

const detail = ref<OciVcnDetail | null>(null)
const detailLoading = ref(false)
const detailError = ref('')

// Filter states
const vcnSearch = ref('')
const subnetSearch = ref('')
const subnetAccessFilter = ref<'ALL' | 'PUBLIC' | 'PRIVATE'>('ALL')
const selectedRouteTableId = ref('')
const selectedSecurityListId = ref('')
const secRuleDirection = ref<'ingress' | 'egress'>('ingress')
const selectedNsgId = ref('')
const publicIpSearch = ref('')
const publicIpBindFilter = ref<'ALL' | 'ASSIGNED' | 'UNASSIGNED'>('ALL')

// Drawer form states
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
  portMin: '',
  portMax: '',
  isStateless: false,
  description: '',
})

const createGatewayOpen = ref(false)
const gatewayKind = ref<'igw' | 'nat'>('igw')
const gatewayForm = reactive({
  displayName: '',
  isEnabled: true,
})

const publicIpDrawerOpen = ref(false)
const publicIpDrawerMode = ref<'create' | 'edit'>('create')
const editingPublicIp = ref<OciPublicIpItem | null>(null)
const publicIpForm = reactive({
  displayName: '',
  privateIpId: '',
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
  (overview.value?.vcns || []).find(v => v.id === activeVcnId.value) || null,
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

const totalSecurityCount = computed(() => {
  const d = detail.value
  if (!d) return 0
  return d.securityLists.length + d.nsgs.length
})

const defaultRouteTableName = computed(() => {
  const d = detail.value
  if (!d) return ''
  return d.routeTables.find(rt => rt.id === d.vcn.defaultRouteTableId)?.displayName || d.vcn.defaultRouteTableId
})

const defaultSecurityListName = computed(() => {
  const d = detail.value
  if (!d) return ''
  return d.securityLists.find(sl => sl.id === d.vcn.defaultSecurityListId)?.displayName || d.vcn.defaultSecurityListId
})

const defaultDhcpName = computed(() => {
  const d = detail.value
  if (!d) return ''
  return d.dhcpOptions.find(opt => opt.id === d.vcn.defaultDhcpOptionsId)?.displayName || d.vcn.defaultDhcpOptionsId
})

const filteredPublicIps = computed(() => {
  const list = overview.value?.publicIps || []
  const q = publicIpSearch.value.trim().toLowerCase()
  return list.filter(ip => {
    const assigned = Boolean(ip.assignedEntityId)
    if (publicIpBindFilter.value === 'ASSIGNED' && !assigned) return false
    if (publicIpBindFilter.value === 'UNASSIGNED' && assigned) return false
    if (!q) return true
    return `${ip.ipAddress} ${ip.displayName} ${ip.assignedEntityType} ${ip.assignedEntityId} ${ip.lifecycleState} ${ip.id}`
      .toLowerCase()
      .includes(q)
  })
})

function stateTone(state: string): 'ok' | 'warn' | 'danger' | 'neutral' {
  const code = (state || '').toUpperCase()
  if (['AVAILABLE', 'ASSIGNED', 'RUNNING'].includes(code)) return 'ok'
  if (['PROVISIONING', 'ASSIGNING', 'UNASSIGNING', 'TERMINATING'].includes(code)) return 'warn'
  if (['TERMINATED', 'FAULTY'].includes(code)) return 'danger'
  return 'neutral'
}

function selectVcnTab(next: VcnDetailTab, ev?: Event) {
  vcnTab.value = next
  const target = ev?.currentTarget as HTMLElement | null
  target?.scrollIntoView?.({ block: 'nearest', inline: 'nearest' })
}

async function loadOverview(preserveDetail = true) {
  const tid = tenantId.value
  if (!tid) {
    overview.value = null
    detail.value = null
    activeVcnId.value = ''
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
    if (activeVcnId.value) {
      const stillExists = preserveDetail && vcns.some(v => v.id === activeVcnId.value)
      if (stillExists) {
        await loadVcnDetail(activeVcnId.value)
      } else {
        activeVcnId.value = ''
        detail.value = null
      }
    }
  } catch (err) {
    if (disposed || isCancel(err)) return
    overviewError.value = tenantError(err)
  } finally {
    if (!disposed && overviewCtrl === ctrl) overviewLoading.value = false
  }
}

async function loadVcnDetail(vcnId = activeVcnId.value) {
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

function toggleRecord(id: string) {
  if (expandedRecords.has(id)) expandedRecords.delete(id)
  else expandedRecords.add(id)
}

function openVcnDetail(vcnId: string, initialTab: VcnDetailTab = 'subnets') {
  topTab.value = 'vcns'
  vcnTab.value = initialTab
  if (activeVcnId.value === vcnId && detail.value?.vcn.id === vcnId) return
  activeVcnId.value = vcnId
  selectedRouteTableId.value = ''
  selectedSecurityListId.value = ''
  selectedNsgId.value = ''
  void loadVcnDetail(vcnId)
}

function exitVcnDetail() {
  activeVcnId.value = ''
  detail.value = null
  detailError.value = ''
}

function handleSwitchVcnSelect(ev: Event) {
  const nextId = (ev.target as HTMLSelectElement).value
  if (nextId) openVcnDetail(nextId, vcnTab.value)
}

function switchTopTab(next: TopTab) {
  topTab.value = next
  if (next === 'publicIps') {
    activeVcnId.value = ''
  }
}

function jumpToRouteTable(routeTableId: string) {
  if (!routeTableId) return
  selectedRouteTableId.value = routeTableId
  vcnTab.value = 'routing'
}

function jumpToSecurityList(securityListId: string) {
  if (!securityListId) return
  selectedSecurityListId.value = securityListId
  securitySubView.value = 'securityLists'
  vcnTab.value = 'security'
}

// ---------- VCN Actions ----------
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
    topTab.value = 'vcns'
    if (created?.id) {
      activeVcnId.value = created.id
      vcnTab.value = 'subnets'
    }
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteVcn(targetId?: string, targetName?: string) {
  const id = targetId || detail.value?.vcn.id
  const name = targetName || detail.value?.vcn.displayName || id
  if (!tenantId.value || !id) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Delete VCN "${name}"? All subnets and gateways must be removed first.`
        : `确认删除 VCN「${name}」？删除前需先清空关联的子网与网关。`,
      isEn.value ? 'Delete VCN' : '删除 VCN',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciVcn(tenantId.value, id)
    ElMessage.success(isEn.value ? 'VCN deleted' : 'VCN 已删除')
    if (activeVcnId.value === id) {
      activeVcnId.value = ''
      detail.value = null
    }
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

// ---------- Subnet Actions ----------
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

// ---------- Route Rules ----------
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

// ---------- Security List Rules ----------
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

// ---------- Gateways ----------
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
    ElMessage.success(
      isEn.value
        ? (nextEnabled ? 'Gateway enabled' : 'Gateway disabled')
        : (nextEnabled ? '已启用互联网网关' : '已停用互联网网关'),
    )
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

// ---------- Reserved Public IPs CRUD ----------
function openCreatePublicIp() {
  publicIpDrawerMode.value = 'create'
  editingPublicIp.value = null
  publicIpForm.displayName = ''
  publicIpForm.privateIpId = ''
  publicIpDrawerOpen.value = true
}

function openEditPublicIp(ip: OciPublicIpItem) {
  publicIpDrawerMode.value = 'edit'
  editingPublicIp.value = ip
  publicIpForm.displayName = ip.displayName || ''
  publicIpForm.privateIpId = ip.assignedEntityId || ''
  publicIpDrawerOpen.value = true
}

async function submitPublicIp() {
  if (!tenantId.value || submitting.value) return
  submitting.value = true
  try {
    if (publicIpDrawerMode.value === 'create') {
      const created = await createOciReservedPublicIp({
        tenantId: tenantId.value,
        compartmentId: overview.value?.rootCompartmentId || undefined,
        displayName: publicIpForm.displayName.trim() || undefined,
        privateIpId: publicIpForm.privateIpId.trim() || undefined,
      })
      publicIpDrawerOpen.value = false
      ElMessage.success(
        isEn.value
          ? `Reserved IP allocated: ${created.ipAddress || ''}`
          : `已成功申请保留公网 IP：${created.ipAddress || ''}`,
      )
    } else if (editingPublicIp.value) {
      const nextPrivateIp = publicIpForm.privateIpId.trim()
      const hadPrivateIp = Boolean(editingPublicIp.value.assignedEntityId)
      const unassign = hadPrivateIp && !nextPrivateIp
      await updateOciReservedPublicIp({
        tenantId: tenantId.value,
        publicIpId: editingPublicIp.value.id,
        displayName: publicIpForm.displayName.trim() || undefined,
        privateIpId: unassign ? undefined : (nextPrivateIp !== editingPublicIp.value.assignedEntityId ? nextPrivateIp : undefined),
        unassign,
      })
      publicIpDrawerOpen.value = false
      ElMessage.success(isEn.value ? 'Reserved IP updated' : '保留公网 IP 已更新')
    }
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleUnassignPublicIp(ip: OciPublicIpItem) {
  if (!tenantId.value || submitting.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Unassign reserved IP ${ip.ipAddress} from its current Private IP? The IP remains reserved in your tenancy.`
        : `确认解绑保留公网 IP「${ip.ipAddress}」？解绑后该 IP 仍保留在当前区域，可随时重新绑定到其他实例。`,
      isEn.value ? 'Unassign Public IP' : '解绑保留公网 IP',
      { type: 'warning', confirmButtonText: isEn.value ? 'Unassign' : '确认解绑', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await updateOciReservedPublicIp({
      tenantId: tenantId.value,
      publicIpId: ip.id,
      unassign: true,
    })
    ElMessage.success(isEn.value ? 'Public IP unassigned' : '已解绑保留公网 IP')
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

async function handleDeletePublicIp(ip: OciPublicIpItem) {
  if (!tenantId.value || submitting.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Release reserved public IP ${ip.ipAddress}? Once released, this IP address cannot be recovered.`
        : `确认永久释放保留公网 IP「${ip.ipAddress}」？释放后将无法找回原 IP 地址。`,
      isEn.value ? 'Release Reserved IP' : '释放保留公网 IP',
      { type: 'warning', confirmButtonText: isEn.value ? 'Release' : '确认释放', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciReservedPublicIp(tenantId.value, ip.id)
    ElMessage.success(isEn.value ? 'Reserved IP released' : '保留公网 IP 已释放')
    await loadOverview(true)
  } catch (err) {
    ElMessage.error(tenantError(err))
  } finally {
    submitting.value = false
  }
}

watch(tenantId, () => {
  expandedRecords.clear()
  activeVcnId.value = ''
  detail.value = null
  topTab.value = 'vcns'
  void loadOverview(false)
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  overviewCtrl?.abort()
  detailCtrl?.abort()
})
</script>

<template>
  <div class="rw-net-page">
    <PageErrorNotice v-if="overviewError">
      <span>{{ overviewError }}</span>
      <GhostBtn @click="loadOverview(true)">{{ t('tenant.common.retry') }}</GhostBtn>
    </PageErrorNotice>

    <div v-if="!tenantId" class="rw-surface-panel rw-empty-state">
      <i class="i-mdi-lan rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a cloud account and region in the top bar' : '请先在顶部导航栏选择目标账号与区域' }}</strong>
      <p>{{ isEn ? 'VCNs, subnets, route tables, gateways, and reserved public IPs are scoped to the active region.' : 'VCN、子网、路由表、网关与保留公网 IP 均为区域级资源，切换顶栏区域即可实时联动查看。' }}</p>
    </div>

    <template v-else>
      <!-- =================================================================== -->
      <!-- LEVEL 1: NETWORKING CONSOLE LISTS (VCNs | Reserved Public IPs)      -->
      <!-- =================================================================== -->
      <template v-if="!inVcnDetail">
        <header class="rw-page-header">
          <div class="rw-page-title-block">
            <div class="rw-eyebrow-row">
              <span class="rw-eyebrow">{{ isEn ? 'Networking' : '网络控制台' }}</span>
              <span v-if="activeTenantTitle" class="rw-region-pill rw-mono">
                <i class="i-mdi-earth" aria-hidden="true" />
                {{ activeTenantTitle }}<template v-if="activeRegionLabel"> · {{ activeRegionLabel }}</template>
              </span>
            </div>
            <h1>{{ topTab === 'vcns' ? (isEn ? 'Virtual cloud networks' : '虚拟云网络 (VCN)') : (isEn ? 'Reserved public IPs' : '区域保留公网 IP') }}</h1>
            <p class="rw-page-desc">
              <template v-if="overview">
                <span>{{ isEn ? `${overview.summary.vcnCount} VCNs` : `${overview.summary.vcnCount} 个 VCN` }}</span>
                <span class="rw-sep">·</span>
                <span>{{ isEn ? `${overview.summary.subnetCount} Subnets` : `${overview.summary.subnetCount} 个子网` }}</span>
                <span class="rw-sep">·</span>
                <span>{{ isEn ? `${overview.summary.gatewayCount} Gateways` : `${overview.summary.gatewayCount} 个网关` }}</span>
                <span class="rw-sep">·</span>
                <span>{{ isEn ? `${overview.summary.publicIpCount} Reserved IPs` : `${overview.summary.publicIpCount} 个保留公网 IP` }}</span>
              </template>
              <template v-else>
                {{ isEn ? 'Manage regional virtual cloud networks, subnets, routing, security, gateways, and reserved public IPs.' : '管理当前区域的虚拟云网络、子网、路由、安全规则、网关与保留公网 IP 池。' }}
              </template>
            </p>
          </div>

          <div class="rw-header-actions">
            <button
              v-if="canManage && topTab === 'vcns'"
              type="button"
              class="rw-btn rw-btn-sm rw-btn-primary"
              :disabled="overviewLoading || submitting"
              @click="openCreateVcn"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Create VCN' : '创建 VCN' }}</span>
            </button>
            <button
              v-if="canManage && topTab === 'publicIps'"
              type="button"
              class="rw-btn rw-btn-sm rw-btn-primary"
              :disabled="overviewLoading || submitting"
              @click="openCreatePublicIp"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Reserve Public IP' : '保留公网 IP' }}</span>
            </button>
            <button
              type="button"
              class="rw-btn rw-btn-sm"
              :disabled="overviewLoading"
              @click="loadOverview(true)"
            >
              <i class="i-mdi-refresh" :class="{ 'rw-spin': overviewLoading }" aria-hidden="true" />
              <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
            </button>
          </div>
        </header>

        <!-- Top-Level Redwood Underline Tabs -->
        <div class="rw-tabs-bar" role="tablist" :aria-label="isEn ? 'Networking sections' : '网络管理视图'">
          <button
            id="rw-net-top-vcns"
            type="button"
            role="tab"
            class="rw-tab-btn"
            :aria-selected="topTab === 'vcns'"
            @click="switchTopTab('vcns')"
          >
            <span>{{ isEn ? 'Virtual cloud networks' : '虚拟云网络 (VCN)' }}</span>
            <span class="rw-tab-badge rw-mono">{{ overview?.vcns.length ?? 0 }}</span>
          </button>
          <button
            id="rw-net-top-ips"
            type="button"
            role="tab"
            class="rw-tab-btn"
            :aria-selected="topTab === 'publicIps'"
            @click="switchTopTab('publicIps')"
          >
            <span>{{ isEn ? 'Reserved public IPs' : '保留公网 IP' }}</span>
            <span class="rw-tab-badge rw-mono">{{ overview?.publicIps.length ?? 0 }}</span>
          </button>
        </div>

        <!-- PANEL A: VCN List Table -->
        <section
          v-if="topTab === 'vcns'"
          v-loading="overviewLoading"
          :element-loading-text="isEn ? 'Loading virtual cloud networks…' : '正在加载虚拟云网络…'"
          role="tabpanel"
          aria-labelledby="rw-net-top-vcns"
          tabindex="0"
          class="rw-surface-panel"
        >
          <div class="rw-toolbar-row">
            <div class="rw-search-field">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input
                v-model="vcnSearch"
                type="search"
                :placeholder="isEn ? 'Search VCN name, CIDR, DNS, or OCID…' : '搜索 VCN 名称、CIDR 网段、DNS 域或 OCID…'"
              />
            </div>
            <span class="rw-toolbar-meta">
              {{ isEn ? `Showing ${filteredVcns.length} of ${overview?.vcns.length ?? 0}` : `共 ${filteredVcns.length} 个虚拟云网络` }}
            </span>
          </div>

          <div v-if="overviewLoading && !overview" class="rw-empty-state" />
          <div v-else-if="!filteredVcns.length" class="rw-empty-state">
            <i class="i-mdi-cloud-outline rw-empty-ic" aria-hidden="true" />
            <strong>{{ isEn ? 'No virtual cloud networks found' : '当前区域暂无虚拟云网络' }}</strong>
            <p>{{ isEn ? 'Create a VCN with quick setup to automatically provision an Internet Gateway, default route, and public subnet.' : '可使用一键初始化创建 VCN，自动配齐互联网网关、默认路由与公有子网。' }}</p>
            <button v-if="canManage" type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openCreateVcn">
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Create VCN' : '创建 VCN' }}</span>
            </button>
          </div>
          <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Virtual cloud networks table' : '虚拟云网络列表'">
            <table class="rw-table">
              <thead>
                <tr>
                  <th>{{ isEn ? 'Name' : '名称' }}</th>
                  <th>{{ isEn ? 'VCN OCID' : 'VCN ID' }}</th>
                  <th>{{ isEn ? 'State' : '状态' }}</th>
                  <th>{{ isEn ? 'CIDR Blocks' : 'CIDR 网段' }}</th>
                  <th>{{ isEn ? 'Subnets' : '子网' }}</th>
                  <th>{{ isEn ? 'Gateways' : '网关' }}</th>
                  <th>{{ isEn ? 'Routing & Security' : '路由与安全' }}</th>
                  <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                  <th class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="vcn in filteredVcns" :key="vcn.id" :class="{ 'is-expanded': expandedRecords.has(vcn.id) }">
                  <td class="rw-card-heading">
                    <button type="button" class="rw-entity-link" @click="openVcnDetail(vcn.id, 'subnets')">
                      {{ vcn.displayName || vcn.id }}
                    </button>
                    <div v-if="vcn.vcnDomainName" class="rw-cell-sub rw-mono">{{ vcn.vcnDomainName }}</div>
                  </td>
                  <td class="rw-card-extra rw-nowrap" :data-label="isEn ? 'VCN OCID' : 'VCN ID'">
                    <RedwoodCopyValue :value="vcn.id" compact />
                  </td>
                  <td class="rw-card-status rw-nowrap">
                    <span class="rw-status-tag" :class="stateTone(vcn.lifecycleState)">
                      <span class="rw-dot" aria-hidden="true" />
                      {{ vcn.lifecycleState }}
                    </span>
                  </td>
                  <td class="rw-mono rw-nowrap" :data-label="isEn ? 'CIDR Blocks' : 'CIDR 网段'">
                    <div class="rw-cidr-primary">{{ vcn.cidrBlocks?.join(', ') || vcn.cidrBlock || '—' }}</div>
                    <div v-if="vcn.ipv6CidrBlocks?.length" class="rw-cell-sub rw-nowrap">
                      <span class="rw-mini-tag">IPv6</span>
                      {{ vcn.ipv6CidrBlocks.join(', ') }}
                    </div>
                  </td>
                  <td class="rw-mono rw-nowrap" :data-label="isEn ? 'Subnets' : '子网'">
                    <button type="button" class="rw-count-link" @click="openVcnDetail(vcn.id, 'subnets')">
                      {{ vcn.subnetCount ?? 0 }}
                    </button>
                  </td>
                  <td class="rw-card-extra rw-mono rw-nowrap" :data-label="isEn ? 'Gateways' : '网关'">
                    <button type="button" class="rw-count-link" @click="openVcnDetail(vcn.id, 'gateways')">
                      {{ vcn.gatewayCount ?? 0 }}
                    </button>
                    <div class="rw-cell-sub rw-nowrap">
                      IGW {{ vcn.internetGatewayCount ?? 0 }} · NAT {{ vcn.natGatewayCount ?? 0 }} · SGW {{ vcn.serviceGatewayCount ?? 0 }}
                    </div>
                  </td>
                  <td class="rw-card-extra rw-muted-cell rw-nowrap" :data-label="isEn ? 'Routing & Security' : '路由与安全'">
                    <div class="rw-stack-links">
                      <button type="button" class="rw-inline-link rw-nowrap" @click="openVcnDetail(vcn.id, 'routing')">
                        {{ isEn ? `${vcn.routeTableCount ?? 0} Route Tables` : `${vcn.routeTableCount ?? 0} 路由表` }}
                      </button>
                      <button type="button" class="rw-inline-link rw-nowrap" @click="openVcnDetail(vcn.id, 'security')">
                        {{ isEn ? `${vcn.securityListCount ?? 0} SL · ${vcn.nsgCount ?? 0} NSG` : `${vcn.securityListCount ?? 0} 安全列表 · ${vcn.nsgCount ?? 0} NSG` }}
                      </button>
                    </div>
                  </td>
                  <td class="rw-card-extra rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ vcn.timeCreated || '—' }}</td>
                  <td class="rw-col-act">
                    <div class="rw-inline-acts">
                      <button
                        v-if="compact"
                        type="button"
                        class="rw-btn rw-btn-xs rw-card-disclosure"
                        :aria-expanded="expandedRecords.has(vcn.id)"
                        @click="toggleRecord(vcn.id)"
                      >
                        {{ isEn ? 'More fields' : '更多字段' }}
                        <i :class="expandedRecords.has(vcn.id) ? 'i-mdi-chevron-up' : 'i-mdi-chevron-down'" aria-hidden="true" />
                      </button>
                      <button type="button" class="rw-btn rw-btn-xs" @click="openVcnDetail(vcn.id, 'subnets')">
                        <span>{{ isEn ? 'Inspect' : '进入详情' }}</span>
                        <i class="i-mdi-chevron-right" aria-hidden="true" />
                      </button>
                      <button
                        v-if="canManage"
                        type="button"
                        class="rw-btn rw-btn-xs rw-btn-danger-outline"
                        :disabled="submitting"
                        :title="isEn ? 'Delete VCN' : '删除 VCN'"
                        @click="handleDeleteVcn(vcn.id, vcn.displayName)"
                      >
                        <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                      </button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <!-- PANEL B: Regional Reserved Public IPs (Full CRUD) -->
        <section
          v-else
          v-loading="overviewLoading"
          :element-loading-text="isEn ? 'Loading reserved public IPs…' : '正在加载保留公网 IP…'"
          role="tabpanel"
          aria-labelledby="rw-net-top-ips"
          tabindex="0"
          class="rw-surface-panel"
        >
          <div class="rw-toolbar-row">
            <div class="rw-toolbar-left">
              <div class="rw-chip-group">
                <button type="button" class="rw-chip" :class="{ active: publicIpBindFilter === 'ALL' }" @click="publicIpBindFilter = 'ALL'">
                  {{ isEn ? 'All' : '全部' }} ({{ overview?.publicIps.length ?? 0 }})
                </button>
                <button type="button" class="rw-chip" :class="{ active: publicIpBindFilter === 'ASSIGNED' }" @click="publicIpBindFilter = 'ASSIGNED'">
                  {{ isEn ? 'Assigned' : '已绑定' }}
                </button>
                <button type="button" class="rw-chip" :class="{ active: publicIpBindFilter === 'UNASSIGNED' }" @click="publicIpBindFilter = 'UNASSIGNED'">
                  {{ isEn ? 'Unassigned' : '未绑定' }}
                </button>
              </div>
            </div>
            <div class="rw-search-field">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input v-model="publicIpSearch" type="search" :placeholder="isEn ? 'Search IP, name, or entity…' : '搜索 IP 地址、名称或绑定目标…'" />
            </div>
          </div>

          <div v-if="!filteredPublicIps.length" class="rw-empty-state">
            <i class="i-mdi-ip-network-outline rw-empty-ic" aria-hidden="true" />
            <strong>{{ isEn ? 'No reserved public IPs in this region' : '当前区域暂无保留公网 IP' }}</strong>
            <p>{{ isEn ? 'Reserve a static public IPv4 address so it stays in your tenancy even when instances are terminated or recreated.' : '申请静态保留公网 IP 后，即使删除或重建实例也不会丢失 IP，可随时跨实例绑定复用。' }}</p>
            <button v-if="canManage" type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="openCreatePublicIp">
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Reserve Public IP' : '申请保留公网 IP' }}</span>
            </button>
          </div>
          <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Reserved public IPs table' : '保留公网 IP 列表'">
            <table class="rw-table">
              <thead>
                <tr>
                  <th>{{ isEn ? 'Public IP Address' : '公网 IP 地址' }}</th>
                  <th>{{ isEn ? 'Lifetime' : '类型' }}</th>
                  <th>{{ isEn ? 'Name' : '名称' }}</th>
                  <th>{{ isEn ? 'Public IP ID' : 'IP OCID' }}</th>
                  <th>{{ isEn ? 'State' : '状态' }}</th>
                  <th>{{ isEn ? 'Target Type' : '绑定类型' }}</th>
                  <th>{{ isEn ? 'Target OCID' : '绑定目标 ID' }}</th>
                  <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                  <th v-if="canManage || compact" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="ip in filteredPublicIps" :key="ip.id" :class="{ 'is-expanded': expandedRecords.has(ip.id) }">
                  <td class="rw-card-heading rw-nowrap">
                    <div class="rw-ip-primary"><RedwoodCopyValue :value="ip.ipAddress" compact :head-chars="20" :tail-chars="6" /></div>
                  </td>
                  <td class="rw-card-extra rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Lifetime' : '类型'">
                    {{ ip.lifetime || 'RESERVED' }}
                  </td>
                  <td class="rw-nowrap" :data-label="isEn ? 'Name' : '名称'">
                    <RedwoodCopyValue v-if="ip.displayName" :value="ip.displayName" compact plain :head-chars="14" :tail-chars="8" />
                    <span v-else>—</span>
                  </td>
                  <td class="rw-card-extra rw-nowrap" :data-label="isEn ? 'Public IP ID' : 'IP OCID'">
                    <RedwoodCopyValue :value="ip.id" compact :head-chars="10" :tail-chars="6" />
                  </td>
                  <td class="rw-card-status rw-nowrap">
                    <span class="rw-status-tag" :class="stateTone(ip.lifecycleState)">
                      <span class="rw-dot" aria-hidden="true" />
                      {{ ip.lifecycleState }}
                    </span>
                  </td>
                  <td class="rw-nowrap" :data-label="isEn ? 'Target Type' : '绑定类型'">
                    <span v-if="ip.assignedEntityId" class="rw-pill is-public">{{ ip.assignedEntityType || 'PRIVATE_IP' }}</span>
                    <span v-else class="rw-muted">{{ isEn ? 'Unassigned' : '未绑定' }}</span>
                  </td>
                  <td class="rw-card-extra rw-nowrap" :data-label="isEn ? 'Target OCID' : '绑定目标 ID'">
                    <RedwoodCopyValue v-if="ip.assignedEntityId" :value="ip.assignedEntityId" compact :head-chars="10" :tail-chars="6" />
                    <span v-else class="rw-muted">—</span>
                  </td>
                  <td class="rw-card-extra rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ ip.timeCreated || '—' }}</td>
                  <td v-if="canManage || compact" class="rw-col-act">
                    <div class="rw-inline-acts">
                      <button
                        v-if="compact"
                        type="button"
                        class="rw-btn rw-btn-xs rw-card-disclosure"
                        :aria-expanded="expandedRecords.has(ip.id)"
                        @click="toggleRecord(ip.id)"
                      >
                        {{ isEn ? 'More fields' : '更多字段' }}
                        <i :class="expandedRecords.has(ip.id) ? 'i-mdi-chevron-up' : 'i-mdi-chevron-down'" aria-hidden="true" />
                      </button>
                      <template v-if="canManage">
                        <button type="button" class="rw-btn rw-btn-xs" :disabled="submitting" @click="openEditPublicIp(ip)">
                          <i class="i-mdi-pencil-outline" aria-hidden="true" />
                          <span>{{ isEn ? 'Edit / Bind' : '编辑/绑定' }}</span>
                        </button>
                        <el-dropdown
                          trigger="click"
                          placement="bottom-end"
                          @command="cmd => cmd === 'unassign' ? handleUnassignPublicIp(ip) : handleDeletePublicIp(ip)"
                        >
                          <button type="button" class="rw-btn rw-btn-xs" :disabled="submitting">
                            <span>{{ isEn ? 'More' : '更多' }}</span>
                            <i class="i-mdi-chevron-down" aria-hidden="true" />
                          </button>
                          <template #dropdown>
                            <el-dropdown-menu>
                              <el-dropdown-item v-if="ip.assignedEntityId" command="unassign">
                                {{ isEn ? 'Unassign' : '解绑' }}
                              </el-dropdown-item>
                              <el-dropdown-item command="delete" :divided="Boolean(ip.assignedEntityId)">
                                <span style="color: #c43625;">{{ isEn ? 'Release IP' : '释放保留 IP' }}</span>
                              </el-dropdown-item>
                            </el-dropdown-menu>
                          </template>
                        </el-dropdown>
                      </template>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </template>

      <!-- =================================================================== -->
      <!-- LEVEL 2: VCN DETAILS PAGE (Full-Width Redwood Tabbed Architecture)  -->
      <!-- =================================================================== -->
      <template v-else>
        <!-- Breadcrumb & Quick VCN Switcher -->
        <nav class="rw-breadcrumb-bar" aria-label="Breadcrumb">
          <button type="button" class="rw-crumb-link" @click="exitVcnDetail">
            <i class="i-mdi-arrow-left" aria-hidden="true" />
            <span>{{ isEn ? 'Virtual cloud networks' : '虚拟云网络 (VCN)' }}</span>
          </button>
          <span class="rw-crumb-sep" aria-hidden="true">/</span>
          <span class="rw-crumb-current">{{ detail?.vcn.displayName || selectedVcnSummary?.displayName || activeVcnId }}</span>

          <div v-if="(overview?.vcns.length || 0) > 1" class="rw-vcn-switcher">
            <label for="rw-vcn-quick-select" class="rw-sr-only">{{ isEn ? 'Switch VCN' : '切换 VCN' }}</label>
            <select id="rw-vcn-quick-select" :value="activeVcnId" @change="handleSwitchVcnSelect">
              <option v-for="v in overview?.vcns || []" :key="v.id" :value="v.id">
                {{ v.displayName || v.id }} ({{ v.cidrBlock }})
              </option>
            </select>
          </div>
        </nav>

        <div
          v-if="detailLoading && !detail"
          v-loading="true"
          :element-loading-text="isEn ? 'Loading VCN details…' : '正在加载 VCN 详细配置…'"
          class="rw-surface-panel rw-empty-state"
        />
        <PageErrorNotice v-else-if="detailError">
          <span>{{ detailError }}</span>
          <GhostBtn @click="loadVcnDetail()">{{ t('tenant.common.retry') }}</GhostBtn>
        </PageErrorNotice>
        <template v-else-if="detail">
          <!-- Redwood Resource Detail Header -->
          <header class="rw-detail-header">
            <div class="rw-detail-title-col">
              <div class="rw-detail-title-row">
                <h1>{{ detail.vcn.displayName || detail.vcn.id }}</h1>
                <span class="rw-status-tag" :class="stateTone(detail.vcn.lifecycleState)">
                  <span class="rw-dot" aria-hidden="true" />
                  {{ detail.vcn.lifecycleState }}
                </span>
              </div>
              <div class="rw-detail-meta-strip rw-mono">
                <span class="rw-meta-item">
                  <span class="rw-meta-k">IPv4</span>
                  <strong>{{ detail.vcn.cidrBlocks.join(', ') || detail.vcn.cidrBlock }}</strong>
                </span>
                <span v-if="detail.vcn.ipv6CidrBlocks.length" class="rw-meta-item">
                  <span class="rw-meta-k">IPv6</span>
                  <strong>{{ detail.vcn.ipv6CidrBlocks.join(', ') }}</strong>
                </span>
                <span v-if="detail.vcn.vcnDomainName" class="rw-meta-item">
                  <span class="rw-meta-k">DNS</span>
                  <span>{{ detail.vcn.vcnDomainName }}</span>
                </span>
                <span class="rw-meta-item">
                  <span class="rw-meta-k">OCID</span>
                  <RedwoodCopyValue :value="detail.vcn.id" truncate show-copy-label />
                </span>
              </div>
            </div>

            <div class="rw-header-actions">
              <button
                v-if="canManage"
                type="button"
                class="rw-btn rw-btn-sm rw-btn-primary"
                :disabled="submitting"
                @click="openCreateSubnet"
              >
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ isEn ? 'Create Subnet' : '创建子网' }}</span>
              </button>
              <button
                type="button"
                class="rw-btn rw-btn-sm"
                :disabled="detailLoading"
                @click="loadVcnDetail()"
              >
                <i class="i-mdi-refresh" :class="{ 'rw-spin': detailLoading }" aria-hidden="true" />
                <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
              </button>
              <button
                v-if="canManage"
                type="button"
                class="rw-btn rw-btn-sm rw-btn-danger-outline"
                :disabled="submitting"
                @click="handleDeleteVcn()"
              >
                <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                <span>{{ isEn ? 'Delete VCN' : '删除 VCN' }}</span>
              </button>
            </div>
          </header>

          <!-- Official Redwood VCN Horizontal Tabs (Full-Width, Single Row) -->
          <div class="rw-tabs-bar" role="tablist" :aria-label="isEn ? 'VCN resource tabs' : 'VCN 资源分页'">
            <button
              id="rw-vcn-tab-info"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'info'"
              @click="selectVcnTab('info', $event)"
            >
              <span>{{ isEn ? 'VCN information' : 'VCN 信息' }}</span>
            </button>
            <button
              id="rw-vcn-tab-subnets"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'subnets'"
              @click="selectVcnTab('subnets', $event)"
            >
              <span>{{ isEn ? 'Subnets' : '子网' }}</span>
              <span class="rw-tab-badge rw-mono">{{ detail.subnets.length }}</span>
            </button>
            <button
              id="rw-vcn-tab-gateways"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'gateways'"
              @click="selectVcnTab('gateways', $event)"
            >
              <span>{{ isEn ? 'Gateways' : '网关' }}</span>
              <span class="rw-tab-badge rw-mono">{{ totalGatewaysCount }}</span>
            </button>
            <button
              id="rw-vcn-tab-security"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'security'"
              @click="selectVcnTab('security', $event)"
            >
              <span>{{ isEn ? 'Security' : '安全' }}</span>
              <span class="rw-tab-badge rw-mono">{{ totalSecurityCount }}</span>
            </button>
            <button
              id="rw-vcn-tab-routing"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'routing'"
              @click="selectVcnTab('routing', $event)"
            >
              <span>{{ isEn ? 'Routing' : '路由' }}</span>
              <span class="rw-tab-badge rw-mono">{{ detail.routeTables.length }}</span>
            </button>
            <button
              id="rw-vcn-tab-dhcp"
              type="button"
              role="tab"
              class="rw-tab-btn"
              :aria-selected="vcnTab === 'dhcp'"
              @click="selectVcnTab('dhcp', $event)"
            >
              <span>{{ isEn ? 'DHCP Options' : 'DHCP 选项' }}</span>
              <span class="rw-tab-badge rw-mono">{{ detail.dhcpOptions.length }}</span>
            </button>
          </div>

          <!-- TAB 1: VCN INFORMATION (Redwood 2-Column Metadata + Resource Summary Tiles) -->
          <section
            v-if="vcnTab === 'info'"
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-info"
            tabindex="0"
            class="rw-info-layout"
          >
            <div class="rw-surface-panel rw-info-card">
              <div class="rw-section-head">
                <h2>{{ isEn ? 'General information' : '基础配置信息' }}</h2>
              </div>
              <dl class="rw-kv-grid">
                <div class="rw-kv-item">
                  <dt>OCID</dt>
                  <dd><RedwoodCopyValue :value="detail.vcn.id" truncate show-copy-label /></dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'State' : '生命周期状态' }}</dt>
                  <dd>
                    <span class="rw-status-tag" :class="stateTone(detail.vcn.lifecycleState)">
                      <span class="rw-dot" aria-hidden="true" />
                      {{ detail.vcn.lifecycleState }}
                    </span>
                  </dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'IPv4 CIDR blocks' : 'IPv4 CIDR 网段' }}</dt>
                  <dd class="rw-mono">{{ detail.vcn.cidrBlocks.join(', ') || detail.vcn.cidrBlock || '—' }}</dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'IPv6 CIDR prefixes' : 'IPv6 前缀' }}</dt>
                  <dd class="rw-mono">{{ detail.vcn.ipv6CidrBlocks.length ? detail.vcn.ipv6CidrBlocks.join(', ') : (isEn ? 'Not enabled' : '未启用') }}</dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'DNS domain name' : 'DNS 域名' }}</dt>
                  <dd class="rw-mono">{{ detail.vcn.vcnDomainName || '—' }}</dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'Created' : '创建时间' }}</dt>
                  <dd class="rw-mono">{{ detail.vcn.timeCreated || '—' }}</dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'Default route table' : '默认路由表' }}</dt>
                  <dd>
                    <button v-if="detail.vcn.defaultRouteTableId" type="button" class="rw-inline-link" @click="jumpToRouteTable(detail.vcn.defaultRouteTableId)">
                      {{ defaultRouteTableName }}
                    </button>
                    <span v-else class="rw-muted">—</span>
                  </dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'Default security list' : '默认安全列表' }}</dt>
                  <dd>
                    <button v-if="detail.vcn.defaultSecurityListId" type="button" class="rw-inline-link" @click="jumpToSecurityList(detail.vcn.defaultSecurityListId)">
                      {{ defaultSecurityListName }}
                    </button>
                    <span v-else class="rw-muted">—</span>
                  </dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'Default DHCP options' : '默认 DHCP 选项' }}</dt>
                  <dd>
                    <button v-if="detail.vcn.defaultDhcpOptionsId" type="button" class="rw-inline-link" @click="vcnTab = 'dhcp'">
                      {{ defaultDhcpName }}
                    </button>
                    <span v-else class="rw-muted">—</span>
                  </dd>
                </div>
                <div class="rw-kv-item">
                  <dt>{{ isEn ? 'Compartment OCID' : '所属区间 OCID' }}</dt>
                  <dd><RedwoodCopyValue v-if="detail.vcn.compartmentId" :value="detail.vcn.compartmentId" truncate /><span v-else class="rw-muted">—</span></dd>
                </div>
              </dl>
            </div>

            <div class="rw-resource-tiles">
              <button type="button" class="rw-res-tile-card" @click="vcnTab = 'subnets'">
                <span class="rw-tile-label">{{ isEn ? 'Subnets' : '子网' }}</span>
                <strong class="rw-tile-num rw-mono">{{ detail.subnets.length }}</strong>
                <span class="rw-tile-hint">{{ isEn ? 'View & manage subnets →' : '查看与管理子网 →' }}</span>
              </button>
              <button type="button" class="rw-res-tile-card" @click="vcnTab = 'gateways'">
                <span class="rw-tile-label">{{ isEn ? 'Gateways' : '网关' }}</span>
                <strong class="rw-tile-num rw-mono">{{ totalGatewaysCount }}</strong>
                <span class="rw-tile-hint">IGW {{ detail.internetGateways.length }} · NAT {{ detail.natGateways.length }} · SGW {{ detail.serviceGateways.length }}</span>
              </button>
              <button type="button" class="rw-res-tile-card" @click="vcnTab = 'security'">
                <span class="rw-tile-label">{{ isEn ? 'Security' : '安全策略' }}</span>
                <strong class="rw-tile-num rw-mono">{{ totalSecurityCount }}</strong>
                <span class="rw-tile-hint">{{ isEn ? `${detail.securityLists.length} SL · ${detail.nsgs.length} NSG` : `${detail.securityLists.length} 安全列表 · ${detail.nsgs.length} NSG` }}</span>
              </button>
              <button type="button" class="rw-res-tile-card" @click="vcnTab = 'routing'">
                <span class="rw-tile-label">{{ isEn ? 'Route Tables' : '路由表' }}</span>
                <strong class="rw-tile-num rw-mono">{{ detail.routeTables.length }}</strong>
                <span class="rw-tile-hint">{{ isEn ? 'Manage route rules →' : '管理路由规则 →' }}</span>
              </button>
            </div>
          </section>

          <!-- TAB 2: SUBNETS -->
          <section
            v-else-if="vcnTab === 'subnets'"
            v-loading="detailLoading"
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-subnets"
            tabindex="0"
            class="rw-surface-panel"
          >
            <div class="rw-toolbar-row">
              <div class="rw-chip-group">
                <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'ALL' }" @click="subnetAccessFilter = 'ALL'">{{ isEn ? 'All' : '全部' }}</button>
                <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'PUBLIC' }" @click="subnetAccessFilter = 'PUBLIC'">{{ isEn ? 'Public' : '公有子网' }}</button>
                <button type="button" class="rw-chip" :class="{ active: subnetAccessFilter === 'PRIVATE' }" @click="subnetAccessFilter = 'PRIVATE'">{{ isEn ? 'Private' : '私有子网' }}</button>
              </div>
              <div class="rw-toolbar-right">
                <div class="rw-search-field">
                  <i class="i-mdi-magnify" aria-hidden="true" />
                  <input v-model="subnetSearch" type="search" :placeholder="isEn ? 'Filter subnets or CIDR…' : '搜索子网或 CIDR…'" />
                </div>
                <button v-if="canManage" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateSubnet">
                  <i class="i-mdi-plus" aria-hidden="true" />
                  <span>{{ isEn ? 'Create Subnet' : '创建子网' }}</span>
                </button>
              </div>
            </div>

            <div v-if="!filteredSubnets.length" class="rw-empty-state">
              <span>{{ isEn ? 'No subnets match the current filter.' : '暂无匹配的子网记录。' }}</span>
            </div>
            <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Subnets table' : '子网列表'">
              <table class="rw-table">
                <thead>
                  <tr>
                    <th>{{ isEn ? 'Name' : '子网名称' }}</th>
                    <th>{{ isEn ? 'Subnet ID' : '子网 ID' }}</th>
                    <th>{{ isEn ? 'State' : '状态' }}</th>
                    <th>{{ isEn ? 'IPv4 / IPv6 CIDR' : 'CIDR 网段' }}</th>
                    <th>{{ isEn ? 'Type' : '访问类型' }}</th>
                    <th>{{ isEn ? 'Route Table' : '关联路由表' }}</th>
                    <th>{{ isEn ? 'Security Lists' : '关联安全列表' }}</th>
                    <th v-if="canManage || compact" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="sub in filteredSubnets" :key="sub.id" :class="{ 'is-expanded': expandedRecords.has(sub.id) }">
                    <td class="rw-card-heading">
                      <div class="rw-cell-title">{{ sub.displayName || sub.id }}</div>
                      <div v-if="sub.subnetDomainName" class="rw-cell-sub rw-mono">{{ sub.subnetDomainName }}</div>
                    </td>
                    <td class="rw-card-extra rw-nowrap" :data-label="isEn ? 'Subnet ID' : '子网 ID'">
                      <RedwoodCopyValue :value="sub.id" compact />
                    </td>
                    <td class="rw-card-status">
                      <span class="rw-status-tag" :class="stateTone(sub.lifecycleState)">
                        <span class="rw-dot" aria-hidden="true" />
                        {{ sub.lifecycleState }}
                      </span>
                    </td>
                    <td class="rw-mono rw-nowrap" :data-label="isEn ? 'IPv4 / IPv6 CIDR' : 'CIDR 网段'">
                      <div class="rw-cidr-primary">{{ sub.cidrBlock }}</div>
                      <div v-if="sub.ipv6CidrBlock" class="rw-cell-sub">{{ sub.ipv6CidrBlock }}</div>
                      <div v-if="sub.virtualRouterIp" class="rw-cell-sub">GW: {{ sub.virtualRouterIp }}</div>
                    </td>
                    <td class="rw-nowrap" :data-label="isEn ? 'Type' : '访问类型'">
                      <span class="rw-pill" :class="sub.accessType === 'PUBLIC' ? 'is-public' : 'is-private'">
                        {{ sub.accessType === 'PUBLIC' ? (isEn ? 'Public' : '公有') : (isEn ? 'Private' : '私有') }}
                      </span>
                      <div class="rw-cell-sub">{{ sub.availabilityDomain || (isEn ? 'Regional' : '区域级') }}</div>
                    </td>
                    <td class="rw-card-extra" :data-label="isEn ? 'Route Table' : '关联路由表'">
                      <button v-if="sub.routeTableId" type="button" class="rw-inline-link" @click="jumpToRouteTable(sub.routeTableId)">
                        {{ sub.routeTableName || sub.routeTableId.slice(-10) }}
                      </button>
                      <span v-else class="rw-muted">—</span>
                    </td>
                    <td class="rw-card-extra" :data-label="isEn ? 'Security Lists' : '关联安全列表'">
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
                    <td v-if="canManage || compact" class="rw-col-act">
                      <div class="rw-inline-acts">
                        <button
                          v-if="compact"
                          type="button"
                          class="rw-btn rw-btn-xs rw-card-disclosure"
                          :aria-expanded="expandedRecords.has(sub.id)"
                          @click="toggleRecord(sub.id)"
                        >
                          {{ isEn ? 'More fields' : '更多字段' }}
                          <i :class="expandedRecords.has(sub.id) ? 'i-mdi-chevron-up' : 'i-mdi-chevron-down'" aria-hidden="true" />
                        </button>
                        <button
                          v-if="canManage"
                          type="button"
                          class="rw-btn rw-btn-xs rw-btn-danger-outline"
                          :disabled="submitting"
                          :title="isEn ? 'Delete Subnet' : '删除子网'"
                          @click="handleDeleteSubnet(sub.id, sub.displayName)"
                        >
                          <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <!-- TAB 3: GATEWAYS -->
          <section
            v-else-if="vcnTab === 'gateways'"
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-gateways"
            tabindex="0"
            class="rw-stack-panels"
          >
            <!-- Internet Gateways -->
            <div class="rw-surface-panel">
              <div class="rw-section-head">
                <div class="rw-section-title">
                  <h3>{{ isEn ? 'Internet Gateways (IGW)' : '互联网网关 (Internet Gateways)' }}</h3>
                  <span class="rw-tab-badge rw-mono">{{ detail.internetGateways.length }}</span>
                </div>
                <button v-if="canManage" type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateGateway('igw')">
                  <i class="i-mdi-plus" aria-hidden="true" />
                  <span>{{ isEn ? 'Create Internet Gateway' : '创建互联网网关' }}</span>
                </button>
              </div>
              <div v-if="!detail.internetGateways.length" class="rw-empty-inline">{{ isEn ? 'No Internet Gateways configured.' : '暂无互联网网关' }}</div>
              <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Internet gateways table' : '互联网网关列表'">
                <table class="rw-table">
                  <thead>
                    <tr>
                      <th>{{ isEn ? 'Name' : '名称' }}</th>
                      <th>{{ isEn ? 'Traffic Routing' : '路由状态' }}</th>
                      <th>{{ isEn ? 'State' : '生命周期' }}</th>
                      <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                      <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="igw in detail.internetGateways" :key="igw.id">
                      <td class="rw-card-wide" :data-label="isEn ? 'Name' : '名称'">
                        <div class="rw-cell-title">{{ igw.displayName || igw.id }}</div>
                        <div class="rw-cell-sub"><RedwoodCopyValue :value="igw.id" compact /></div>
                      </td>
                      <td :data-label="isEn ? 'Traffic Routing' : '路由状态'">
                        <span class="rw-status-tag" :class="igw.isEnabled ? 'ok' : 'warn'">
                          <span class="rw-dot" aria-hidden="true" />
                          {{ igw.isEnabled ? (isEn ? 'Enabled' : '已启用') : (isEn ? 'Disabled' : '已停用') }}
                        </span>
                      </td>
                      <td :data-label="isEn ? 'State' : '生命周期'"><span class="rw-pill">{{ igw.lifecycleState }}</span></td>
                      <td class="rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ igw.timeCreated || '—' }}</td>
                      <td v-if="canManage" class="rw-col-act">
                        <div class="rw-inline-acts">
                          <button type="button" class="rw-btn rw-btn-xs" :disabled="submitting" @click="handleToggleIgw(igw.id, !igw.isEnabled)">
                            <i :class="igw.isEnabled ? 'i-mdi-pause-circle-outline' : 'i-mdi-play-circle-outline'" aria-hidden="true" />
                            <span>{{ igw.isEnabled ? (isEn ? 'Disable' : '停用') : (isEn ? 'Enable' : '启用') }}</span>
                          </button>
                          <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" :aria-label="isEn ? 'Delete Internet gateway' : '删除互联网网关'" @click="handleDeleteGateway('igw', igw.id, igw.displayName)">
                            <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                          </button>
                        </div>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- NAT Gateways -->
            <div class="rw-surface-panel">
              <div class="rw-section-head">
                <div class="rw-section-title">
                  <h3>{{ isEn ? 'NAT Gateways' : 'NAT 网关 (NAT Gateways)' }}</h3>
                  <span class="rw-tab-badge rw-mono">{{ detail.natGateways.length }}</span>
                </div>
                <button v-if="canManage" type="button" class="rw-btn rw-btn-xs" @click="openCreateGateway('nat')">
                  <i class="i-mdi-plus" aria-hidden="true" />
                  <span>{{ isEn ? 'Create NAT Gateway' : '创建 NAT 网关' }}</span>
                </button>
              </div>
              <div v-if="!detail.natGateways.length" class="rw-empty-inline">{{ isEn ? 'No NAT Gateways configured.' : '暂无 NAT 网关' }}</div>
              <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'NAT gateways table' : 'NAT 网关列表'">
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
                      <td class="rw-card-wide" :data-label="isEn ? 'Name' : '名称'">
                        <div class="rw-cell-title">{{ nat.displayName || nat.id }}</div>
                        <div class="rw-cell-sub"><RedwoodCopyValue :value="nat.id" compact /></div>
                      </td>
                      <td :data-label="isEn ? 'Public IP' : '出口公网 IP'"><RedwoodCopyValue v-if="nat.natIp" :value="nat.natIp" /><span v-else class="rw-muted">—</span></td>
                      <td :data-label="isEn ? 'Traffic' : '流量状态'">
                        <span class="rw-status-tag" :class="nat.blockTraffic ? 'warn' : 'ok'">
                          <span class="rw-dot" aria-hidden="true" />
                          {{ nat.blockTraffic ? (isEn ? 'Blocked' : '已阻断') : (isEn ? 'Allowed' : '正常放行') }}
                        </span>
                      </td>
                      <td class="rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ nat.timeCreated || '—' }}</td>
                      <td v-if="canManage" class="rw-col-act">
                        <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" :aria-label="isEn ? 'Delete NAT gateway' : '删除 NAT 网关'" @click="handleDeleteGateway('nat', nat.id, nat.displayName)">
                          <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                        </button>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Service Gateways -->
            <div class="rw-surface-panel">
              <div class="rw-section-head">
                <div class="rw-section-title">
                  <h3>{{ isEn ? 'Service Gateways' : '服务网关 (Service Gateways)' }}</h3>
                  <span class="rw-tab-badge rw-mono">{{ detail.serviceGateways.length }}</span>
                </div>
              </div>
              <div v-if="!detail.serviceGateways.length" class="rw-empty-inline">{{ isEn ? 'No Service Gateways configured.' : '暂无服务网关' }}</div>
              <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Service gateways table' : '服务网关列表'">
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
                      <td class="rw-card-wide" :data-label="isEn ? 'Name' : '名称'">
                        <div class="rw-cell-title">{{ sgw.displayName || sgw.id }}</div>
                        <div class="rw-cell-sub"><RedwoodCopyValue :value="sgw.id" compact /></div>
                      </td>
                      <td :data-label="isEn ? 'Services' : '关联服务'">{{ sgw.services.join(', ') || '—' }}</td>
                      <td :data-label="isEn ? 'State' : '状态'"><span class="rw-status-tag" :class="stateTone(sgw.lifecycleState)">{{ sgw.lifecycleState }}</span></td>
                      <td class="rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ sgw.timeCreated || '—' }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </section>

          <!-- TAB 4: SECURITY (Unified Security Lists + NSGs like OCI Redwood) -->
          <section
            v-else-if="vcnTab === 'security'"
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-security"
            tabindex="0"
            class="rw-surface-panel"
          >
            <div class="rw-toolbar-row rw-sec-mode-bar">
              <div class="rw-segmented">
                <button
                  type="button"
                  class="rw-seg-btn"
                  :class="{ active: securitySubView === 'securityLists' }"
                  @click="securitySubView = 'securityLists'"
                >
                  <i class="i-mdi-shield-lock-outline" aria-hidden="true" />
                  <span>{{ isEn ? 'Security Lists' : '安全列表' }}</span>
                  <span class="rw-mono">({{ detail.securityLists.length }})</span>
                </button>
                <button
                  type="button"
                  class="rw-seg-btn"
                  :class="{ active: securitySubView === 'nsgs' }"
                  @click="securitySubView = 'nsgs'"
                >
                  <i class="i-mdi-security-network" aria-hidden="true" />
                  <span>{{ isEn ? 'Network Security Groups' : '网络安全组 (NSG)' }}</span>
                  <span class="rw-mono">({{ detail.nsgs.length }})</span>
                </button>
              </div>
              <button
                v-if="securitySubView === 'securityLists' && canManage && activeSecurityList"
                type="button"
                class="rw-btn rw-btn-xs rw-btn-primary"
                @click="openAddSecRule"
              >
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ isEn ? 'Add Security Rule' : '添加安全规则' }}</span>
              </button>
            </div>

            <!-- Sub-view 4A: Security Lists -->
            <template v-if="securitySubView === 'securityLists'">
              <div class="rw-toolbar-row">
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
                <div class="rw-chip-group">
                  <button type="button" class="rw-chip" :class="{ active: secRuleDirection === 'ingress' }" @click="secRuleDirection = 'ingress'">
                    {{ isEn ? 'Ingress Rules' : '入站规则' }} ({{ activeSecurityList?.ingressSecurityRules.length ?? 0 }})
                  </button>
                  <button type="button" class="rw-chip" :class="{ active: secRuleDirection === 'egress' }" @click="secRuleDirection = 'egress'">
                    {{ isEn ? 'Egress Rules' : '出站规则' }} ({{ activeSecurityList?.egressSecurityRules.length ?? 0 }})
                  </button>
                </div>
              </div>

              <template v-if="activeSecurityList">
                <div class="rw-submeta-bar">
                  <span class="rw-meta-k">OCID</span>
                  <RedwoodCopyValue :value="activeSecurityList.id" truncate show-copy-label />
                </div>
                <div v-if="!activeSecurityRules.length" class="rw-empty-state">
                  <span>{{ isEn ? 'No rules in this direction.' : '该方向暂无安全规则。' }}</span>
                </div>
                <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Security list rules table' : '安全列表规则'">
                  <table class="rw-table">
                    <thead>
                      <tr>
                        <th>{{ secRuleDirection === 'ingress' ? (isEn ? 'Source CIDR' : '源网段') : (isEn ? 'Destination CIDR' : '目标网段') }}</th>
                        <th>{{ isEn ? 'IP Protocol' : 'IP 协议' }}</th>
                        <th>{{ isEn ? 'Destination Ports / ICMP' : '目标端口 / ICMP' }}</th>
                        <th>{{ isEn ? 'Stateful / Stateless' : '状态模式' }}</th>
                        <th>{{ isEn ? 'Description' : '描述' }}</th>
                        <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                      </tr>
                    </thead>
                    <tbody>
                      <tr v-for="(rule, idx) in activeSecurityRules" :key="`${secRuleDirection}-${idx}`">
                        <td class="rw-mono" :data-label="secRuleDirection === 'ingress' ? (isEn ? 'Source CIDR' : '源网段') : (isEn ? 'Destination CIDR' : '目标网段')"><strong>{{ secRuleDirection === 'ingress' ? rule.source : rule.destination }}</strong></td>
                        <td :data-label="isEn ? 'IP Protocol' : 'IP 协议'"><span class="rw-pill">{{ rule.protocolLabel || rule.protocol }}</span></td>
                        <td class="rw-mono" :data-label="isEn ? 'Destination Ports / ICMP' : '目标端口 / ICMP'">{{ rule.icmpInfo || rule.portRange || 'All' }}</td>
                        <td :data-label="isEn ? 'Stateful / Stateless' : '状态模式'">{{ rule.isStateless ? (isEn ? 'Stateless' : '无状态') : (isEn ? 'Stateful' : '有状态') }}</td>
                        <td class="rw-card-wide rw-muted" :data-label="isEn ? 'Description' : '描述'">{{ rule.description || '—' }}</td>
                        <td v-if="canManage" class="rw-col-act">
                          <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" :aria-label="isEn ? 'Delete security rule' : '删除安全规则'" @click="handleDeleteSecRule(secRuleDirection, rule.index ?? idx)">
                            <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                          </button>
                        </td>
                      </tr>
                    </tbody>
                  </table>
                </div>
              </template>
            </template>

            <!-- Sub-view 4B: Network Security Groups -->
            <template v-else>
              <div v-if="!detail.nsgs.length" class="rw-empty-state">
                <span>{{ isEn ? 'No Network Security Groups in this VCN.' : '当前 VCN 暂无网络安全组 (NSG)。' }}</span>
              </div>
              <template v-else>
                <div class="rw-toolbar-row">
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
                    <span class="rw-meta-k">OCID</span>
                    <RedwoodCopyValue :value="activeNsg.id" truncate show-copy-label />
                  </div>
                  <div v-if="!activeNsg.rules.length" class="rw-empty-state">
                    <span>{{ isEn ? 'No security rules in this NSG.' : '该网络安全组暂无规则。' }}</span>
                  </div>
                  <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'NSG rules table' : '网络安全组规则'">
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
                          <td :data-label="isEn ? 'Direction' : '方向'"><span class="rw-pill">{{ r.direction }}</span></td>
                          <td class="rw-mono" :data-label="isEn ? 'Source / Destination' : '源 / 目标'">{{ r.direction === 'EGRESS' ? (r.destination || '—') : (r.source || '—') }}</td>
                          <td :data-label="isEn ? 'Protocol' : '协议'"><span class="rw-pill">{{ r.protocolLabel || r.protocol }}</span></td>
                          <td class="rw-mono" :data-label="isEn ? 'Ports' : '端口'">{{ r.icmpInfo || r.portRange || 'All' }}</td>
                          <td class="rw-card-wide rw-muted" :data-label="isEn ? 'Description' : '描述'">{{ r.description || '—' }}</td>
                        </tr>
                      </tbody>
                    </table>
                  </div>
                </template>
              </template>
            </template>
          </section>

          <!-- TAB 5: ROUTING (Route Tables) -->
          <section
            v-else-if="vcnTab === 'routing'"
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-routing"
            tabindex="0"
            class="rw-surface-panel"
          >
            <div class="rw-toolbar-row">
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
                <span class="rw-meta-k">OCID</span>
                <RedwoodCopyValue :value="activeRouteTable.id" truncate show-copy-label />
              </div>
              <div v-if="!activeRouteTable.routeRules.length" class="rw-empty-state">
                <span>{{ isEn ? 'No route rules configured in this route table.' : '当前路由表暂无路由规则。' }}</span>
              </div>
              <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'Route rules table' : '路由规则列表'">
                <table class="rw-table">
                  <thead>
                    <tr>
                      <th>{{ isEn ? 'Target Type' : '目标类型' }}</th>
                      <th>{{ isEn ? 'Destination CIDR' : '目标网段 (CIDR)' }}</th>
                      <th>{{ isEn ? 'Target Network Entity' : '目标网络实体' }}</th>
                      <th>{{ isEn ? 'Description' : '描述' }}</th>
                      <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="rule in activeRouteTable.routeRules" :key="`${rule.index}-${rule.destination}-${rule.networkEntityId}`">
                      <td :data-label="isEn ? 'Target Type' : '目标类型'"><span class="rw-pill">{{ rule.networkEntityType }}</span></td>
                      <td class="rw-mono" :data-label="isEn ? 'Destination CIDR' : '目标网段 (CIDR)'">
                        <div><strong>{{ rule.destination }}</strong></div>
                        <div class="rw-cell-sub">{{ rule.destinationType }}</div>
                      </td>
                      <td class="rw-card-wide" :data-label="isEn ? 'Target Network Entity' : '目标网络实体'">
                        <div v-if="rule.networkEntityName" class="rw-cell-title">{{ rule.networkEntityName }}</div>
                        <div class="rw-cell-sub"><RedwoodCopyValue :value="rule.networkEntityId" compact /></div>
                      </td>
                      <td class="rw-card-wide rw-muted" :data-label="isEn ? 'Description' : '描述'">{{ rule.description || '—' }}</td>
                      <td v-if="canManage" class="rw-col-act">
                        <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="submitting" :aria-label="isEn ? 'Delete route rule' : '删除路由规则'" @click="handleDeleteRouteRule(rule.index, rule.destination)">
                          <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                        </button>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </template>
          </section>

          <!-- TAB 6: DHCP OPTIONS -->
          <section
            v-else
            role="tabpanel"
            aria-labelledby="rw-vcn-tab-dhcp"
            tabindex="0"
            class="rw-surface-panel"
          >
            <div v-if="!detail.dhcpOptions.length" class="rw-empty-state">
              <span>{{ isEn ? 'No DHCP option sets found.' : '暂无 DHCP 选项配置。' }}</span>
            </div>
            <div v-else class="rw-table-wrap" :tabindex="compact ? undefined : 0" role="region" :aria-label="isEn ? 'DHCP options table' : 'DHCP 选项列表'">
              <table class="rw-table">
                <thead>
                  <tr>
                    <th>{{ isEn ? 'Name' : '名称' }}</th>
                    <th>{{ isEn ? 'DNS & Search Domain Options' : 'DNS 与搜索域配置' }}</th>
                    <th>{{ isEn ? 'State' : '状态' }}</th>
                    <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="opt in detail.dhcpOptions" :key="opt.id">
                    <td class="rw-card-wide" :data-label="isEn ? 'Name' : '名称'">
                      <div class="rw-cell-title">
                        {{ opt.displayName || opt.id }}
                        <span v-if="opt.isDefault" class="rw-def-tag">{{ isEn ? 'Default' : '默认' }}</span>
                      </div>
                      <div class="rw-cell-sub"><RedwoodCopyValue :value="opt.id" compact /></div>
                    </td>
                    <td class="rw-card-wide rw-mono" :data-label="isEn ? 'DNS & Search Domain Options' : 'DNS 与搜索域配置'">
                      <div v-for="line in opt.options" :key="line">{{ line }}</div>
                      <span v-if="!opt.options.length" class="rw-muted">—</span>
                    </td>
                    <td :data-label="isEn ? 'State' : '状态'"><span class="rw-status-tag" :class="stateTone(opt.lifecycleState)">{{ opt.lifecycleState }}</span></td>
                    <td class="rw-mono rw-muted rw-nowrap" :data-label="isEn ? 'Created' : '创建时间'">{{ opt.timeCreated || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>
        </template>
      </template>
    </template>

    <!-- =================================================================== -->
    <!-- RIGHT-SIDE REDWOOD SLIDE-OVER DRAWERS (Create / Edit Forms)         -->
    <!-- =================================================================== -->
    <el-drawer
      v-model="createVcnOpen"
      direction="rtl"
      size="min(460px, 92vw)"
      :title="isEn ? 'Create Virtual Cloud Network' : '创建虚拟云网络 (VCN)'"
      append-to-body
    >
      <form id="rw-create-vcn-form" class="rw-drawer-form" @submit.prevent="submitCreateVcn">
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
          <span>{{ isEn ? 'Quick setup: create Internet Gateway, default 0.0.0.0/0 route, and public subnet' : '一键初始化：自动创建互联网网关、默认 0.0.0.0/0 路由与公有子网' }}</span>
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
    </el-drawer>

    <el-drawer
      v-model="createSubnetOpen"
      direction="rtl"
      size="min(480px, 92vw)"
      :title="isEn ? 'Create Subnet' : '创建子网 (Subnet)'"
      append-to-body
    >
      <form id="rw-create-subnet-form" class="rw-drawer-form" @submit.prevent="submitCreateSubnet">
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
    </el-drawer>

    <el-drawer
      v-model="addRouteOpen"
      direction="rtl"
      size="min(460px, 92vw)"
      :title="isEn ? 'Add Route Rule' : '添加路由规则'"
      append-to-body
    >
      <form id="rw-add-route-form" class="rw-drawer-form" @submit.prevent="submitAddRouteRule">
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
    </el-drawer>

    <el-drawer
      v-model="addSecRuleOpen"
      direction="rtl"
      size="min(480px, 92vw)"
      :title="isEn ? 'Add Security List Rule' : '添加安全列表规则'"
      append-to-body
    >
      <form id="rw-add-sec-form" class="rw-drawer-form" @submit.prevent="submitAddSecRule">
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
    </el-drawer>

    <el-drawer
      v-model="createGatewayOpen"
      direction="rtl"
      size="min(420px, 92vw)"
      :title="gatewayKind === 'igw' ? (isEn ? 'Create Internet Gateway' : '创建互联网网关') : (isEn ? 'Create NAT Gateway' : '创建 NAT 网关')"
      append-to-body
    >
      <form id="rw-create-gw-form" class="rw-drawer-form" @submit.prevent="submitCreateGateway">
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
    </el-drawer>

    <el-drawer
      v-model="publicIpDrawerOpen"
      direction="rtl"
      size="min(460px, 92vw)"
      :title="publicIpDrawerMode === 'create' ? (isEn ? 'Reserve Public IP Address' : '申请保留公网 IP') : (isEn ? 'Edit Reserved Public IP' : '编辑保留公网 IP')"
      append-to-body
    >
      <form id="rw-public-ip-form" class="rw-drawer-form" @submit.prevent="submitPublicIp">
        <div v-if="editingPublicIp" class="rw-drawer-meta-box rw-mono">
          <div class="rw-meta-k">{{ isEn ? 'IP Address' : '公网 IP 地址' }}</div>
          <strong>{{ editingPublicIp.ipAddress }}</strong>
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Display Name' : '自定义名称' }}</label>
          <el-input v-model="publicIpForm.displayName" :placeholder="isEn ? 'e.g. clean-edge-ip' : '例如：主力干净原生 IP'" />
        </div>
        <div class="rw-field">
          <label>{{ isEn ? 'Private IP OCID (Optional — leave blank to keep unassigned)' : '绑定 Private IP OCID（可选，清空将解绑当前目标）' }}</label>
          <el-input v-model="publicIpForm.privateIpId" placeholder="ocid1.privateip.oc1..." clearable />
          <p class="rw-field-hint">
            {{ isEn ? 'You can leave this empty to hold the IP in your regional pool, or paste a VNIC Private IP OCID to bind immediately.' : '留空将作为空闲保留 IP 存放在当前区域；粘贴实例 VNIC 的 Private IP OCID 即可直接绑定。' }}
          </p>
        </div>
      </form>
      <template #footer>
        <GhostBtn :disabled="submitting" @click="publicIpDrawerOpen = false">{{ t('tenant.common.cancel') }}</GhostBtn>
        <PrimaryBtn type="submit" form="rw-public-ip-form" :loading="submitting">
          {{ publicIpDrawerMode === 'create' ? (isEn ? 'Reserve IP' : '确认申请') : (isEn ? 'Save Changes' : '保存更改') }}
        </PrimaryBtn>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.rw-net-page { display: flex; flex-direction: column; gap: 14px; min-width: 0; }

/* Page Header (Clean Redwood Typography, No Heavy Card Box) */
.rw-page-header,
.rw-detail-header {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 4px 2px 6px;
}
.rw-page-title-block,
.rw-detail-title-col { display: flex; flex-direction: column; gap: 6px; min-width: 0; flex: 1; }
.rw-eyebrow-row { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-eyebrow { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); text-transform: uppercase; letter-spacing: 0.4px; }
.rw-region-pill {
  display: inline-flex; align-items: center; gap: 4px; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine);
  font-size: 11.5px; font-weight: 600;
}
.rw-page-header h1,
.rw-detail-header h1 { margin: 0; font-size: 22px; font-weight: 600; color: var(--rw-text); line-height: 1.25; }
.rw-page-desc { margin: 0; font-size: 13px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-sep { opacity: 0.55; }
.rw-header-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; flex: none; }

/* Breadcrumb & Quick VCN Switcher */
.rw-breadcrumb-bar {
  display: flex; align-items: center; gap: 8px; flex-wrap: wrap;
  font-size: 13px; color: var(--rw-text-muted); padding: 2px 2px 0;
}
.rw-crumb-link {
  display: inline-flex; align-items: center; gap: 5px; border: 0; background: transparent; padding: 0;
  color: var(--rw-pine); font: inherit; font-weight: 600; cursor: pointer;
}
.rw-crumb-link:hover { text-decoration: underline; }
.rw-crumb-sep { color: var(--rw-text-muted); opacity: 0.6; }
.rw-crumb-current { color: var(--rw-text); font-weight: 600; }
.rw-vcn-switcher { margin-left: auto; }
.rw-vcn-switcher select {
  height: 28px; padding: 0 8px; border: 1px solid var(--rw-border); border-radius: 4px;
  background: var(--rw-surface); color: var(--rw-text); font: inherit; font-size: 12.5px; cursor: pointer;
}
.rw-sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0, 0, 0, 0); white-space: nowrap; }

/* Detail Header Meta Strip */
.rw-detail-title-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.rw-detail-meta-strip {
  display: flex; align-items: center; gap: 14px; flex-wrap: wrap; font-size: 12.5px; color: var(--rw-text-2);
}
.rw-meta-item { display: inline-flex; align-items: center; gap: 6px; }
.rw-meta-k {
  font-size: 11px; font-weight: 700; text-transform: uppercase; letter-spacing: 0.35px; color: var(--rw-text-muted);
}

/* Official Redwood Single-Row Horizontal Tabs */
.rw-tabs-bar {
  display: flex; align-items: stretch; gap: 4px; overflow-x: auto; flex-wrap: nowrap;
  border-bottom: 1px solid var(--rw-border); scroll-snap-type: inline proximity;
}
.rw-tab-btn {
  position: relative; flex: none; display: inline-flex; align-items: center; gap: 7px;
  padding: 10px 14px; border: 0; background: transparent; color: var(--rw-text-2);
  font: inherit; font-size: 13.5px; font-weight: 600; white-space: nowrap; cursor: pointer;
  scroll-snap-align: start;
}
.rw-tab-btn:hover { color: var(--rw-text); background: var(--rw-hover); }
.rw-tab-btn[aria-selected='true'] { color: var(--rw-pine); }
.rw-tab-btn[aria-selected='true']::after {
  content: ''; position: absolute; inset: auto 0 0 0; border-block-end: 3px solid var(--rw-pine);
}
.rw-tab-badge {
  padding: 1px 7px; border-radius: 999px; background: var(--rw-banner); border: 1px solid var(--rw-border);
  color: var(--rw-text-2); font-size: 11px; font-weight: 600;
}
.rw-tab-btn[aria-selected='true'] .rw-tab-badge {
  background: var(--rw-pine-bg); border-color: var(--rw-pine-border); color: var(--rw-pine);
}

/* Panels & Toolbars */
.rw-surface-panel {
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
  display: flex; flex-direction: column; min-width: 0; overflow: hidden;
}
.rw-stack-panels { display: flex; flex-direction: column; gap: 14px; min-width: 0; }
.rw-section-head {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-section-head h2,
.rw-section-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-section-title { display: inline-flex; align-items: center; gap: 8px; }

.rw-toolbar-row {
  display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap;
  padding: 11px 16px; border-bottom: 1px solid var(--rw-divider);
}
.rw-toolbar-left,
.rw-toolbar-right { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-toolbar-meta { font-size: 12px; color: var(--rw-text-muted); }

.rw-search-field {
  display: inline-flex; align-items: center; gap: 7px; height: 30px; padding: 0 10px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
  min-width: min(280px, 100%);
}
.rw-search-field i { color: var(--rw-text-muted); font-size: 15px; flex: none; }
.rw-search-field input { flex: 1; min-width: 0; border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; outline: none; }

.rw-submeta-bar {
  display: flex; align-items: center; gap: 8px; padding: 8px 16px; font-size: 12px; color: var(--rw-text-muted);
  border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}

/* Segmented Security Sub-switch */
.rw-sec-mode-bar { background: var(--rw-banner); }
.rw-segmented {
  display: inline-flex; border: 1px solid var(--rw-border); border-radius: 4px; overflow: hidden; background: var(--rw-surface);
}
.rw-seg-btn {
  display: inline-flex; align-items: center; gap: 6px; padding: 6px 12px; border: 0; background: transparent;
  color: var(--rw-text-2); font: inherit; font-size: 12.5px; font-weight: 600; cursor: pointer;
}
.rw-seg-btn + .rw-seg-btn { border-left: 1px solid var(--rw-border); }
.rw-seg-btn.active { background: var(--rw-pine-bg); color: var(--rw-pine); }

/* VCN Information Tab (2-Col KV Grid + Resource Tiles) */
.rw-info-layout { display: flex; flex-direction: column; gap: 14px; }
.rw-kv-grid {
  margin: 0; padding: 16px; display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px 28px;
}
.rw-kv-item { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.rw-kv-item dt { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kv-item dd { margin: 0; font-size: 13px; color: var(--rw-text); word-break: break-word; }

.rw-resource-tiles { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-res-tile-card {
  text-align: left; padding: 14px 16px; border: 1px solid var(--rw-border); border-radius: 4px;
  background: var(--rw-surface); cursor: pointer; display: flex; flex-direction: column; gap: 4px;
  transition: border-color 140ms ease, background-color 140ms ease;
}
.rw-res-tile-card:hover { border-color: var(--rw-pine); background: var(--rw-hover); }
.rw-tile-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-tile-num { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.25; }
.rw-tile-hint { font-size: 12px; color: var(--rw-pine); font-weight: 600; margin-top: 2px; }

/* Responsive Data Table (Modern Web Guidance Compliant) */
.rw-table-wrap {
  overflow: auto; max-inline-size: 100%; container-type: inline-size;
}
.rw-table { width: 100%; border-collapse: separate; border-spacing: 0; font-size: 13px; }
.rw-table thead { position: sticky; inset-block-start: 0; z-index: 1; }
.rw-table th {
  text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-muted);
  border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap;
}
.rw-table td {
  padding: 12px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: top;
}
.rw-table tbody tr:last-child td { border-bottom: 0; }
.rw-table tbody tr:hover { background: var(--rw-hover); }

.rw-entity-link {
  border: 0; background: transparent; padding: 0; color: var(--rw-pine); font: inherit; font-size: 13.5px;
  font-weight: 600; cursor: pointer; text-align: left;
}
.rw-entity-link:hover { text-decoration: underline; }
.rw-count-link {
  border: 0; background: transparent; padding: 0; color: var(--rw-pine); font: inherit; font-size: 14px;
  font-weight: 700; cursor: pointer;
}
.rw-count-link:hover { text-decoration: underline; }
.rw-cidr-primary { font-weight: 600; color: var(--rw-text); }
.rw-ip-primary { font-weight: 600; }
.rw-cell-title { font-weight: 600; color: var(--rw-text); display: inline-flex; align-items: center; gap: 6px; }
.rw-cell-sub { font-size: 11.5px; color: var(--rw-text-muted); margin-top: 3px; }
.rw-col-act { text-align: right; white-space: nowrap; width: 1%; }
.rw-nowrap { white-space: nowrap; }
.rw-inline-acts { display: inline-flex; align-items: center; gap: 6px; }
.rw-inline-links { display: inline-flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-stack-links { display: flex; flex-direction: column; align-items: flex-start; gap: 3px; }
.rw-sl-links { display: flex; flex-direction: column; align-items: flex-start; gap: 3px; }
.rw-inline-link {
  border: 0; background: transparent; padding: 0; color: var(--rw-pine); font: inherit; font-size: 12.5px; font-weight: 600;
  cursor: pointer; text-align: left;
}
.rw-inline-link:hover { text-decoration: underline; }

/* Chips, Pills & Status Tags */
.rw-selector-pills, .rw-chip-group, .rw-preset-row { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-chip {
  display: inline-flex; align-items: center; gap: 5px; height: 27px; padding: 0 11px;
  border: 1px solid var(--rw-border); border-radius: 999px; background: var(--rw-surface); color: var(--rw-text-2);
  font-size: 12px; font-weight: 600; cursor: pointer;
}
.rw-chip:hover { border-color: var(--rw-text-2); }
.rw-chip.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }
.rw-def-tag,
.rw-mini-tag {
  padding: 0 5px; border-radius: 3px; font-size: 10.5px; font-weight: 600;
  background: var(--rw-banner); border: 1px solid var(--rw-border); color: var(--rw-text-2);
}
.rw-pill {
  display: inline-flex; align-items: center; padding: 2px 7px; border-radius: 3px; font-size: 11px; font-weight: 600;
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

/* Buttons */
.rw-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text);
  font: inherit; font-weight: 600; cursor: pointer; white-space: nowrap;
}
.rw-btn:hover:not(:disabled) { border-color: var(--rw-text-2); background: var(--rw-hover); }
.rw-btn:disabled { opacity: 0.5; cursor: not-allowed; }
.rw-btn-sm { height: 32px; padding: 0 12px; font-size: 13px; }
.rw-btn-xs { height: 27px; padding: 0 9px; font-size: 12px; }
.rw-btn-primary { background: var(--rw-pine); border-color: var(--rw-pine); color: #fff; }
.rw-btn-primary:hover:not(:disabled) { background: var(--rw-pine-hover, #005471); border-color: var(--rw-pine-hover, #005471); color: #fff; }
.rw-btn-danger-outline { border-color: rgba(196, 54, 37, 0.35); color: #c43625; }
.rw-btn-danger-outline:hover:not(:disabled) { background: rgba(196, 54, 37, 0.08); border-color: #c43625; }

/* Empty states & Utilities */
.rw-empty-state {
  display: flex; flex-direction: column; align-items: center; justify-content: center; text-align: center;
  min-height: 260px; padding: 48px 24px; gap: 8px; color: var(--rw-text-muted); font-size: 13px;
}
.rw-empty-state strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-state p { margin: 0; max-width: 520px; }
.rw-empty-inline { padding: 24px 16px; text-align: center; font-size: 12.5px; color: var(--rw-text-muted); }
.rw-empty-ic { font-size: 32px; color: var(--rw-text-muted); opacity: 0.65; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

/* Drawer Forms */
.rw-drawer-form { display: flex; flex-direction: column; gap: 16px; }
.rw-drawer-meta-box {
  padding: 10px 12px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-banner);
  display: flex; flex-direction: column; gap: 4px;
}
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field > label { font-size: 12.5px; font-weight: 600; color: var(--rw-text); }
.rw-field-hint { margin: 0; font-size: 12px; color: var(--rw-text-muted); line-height: 1.5; }
.rw-field-2col { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.rw-radio-pair { display: flex; flex-direction: column; gap: 8px; }
.rw-check-row { display: inline-flex; align-items: flex-start; gap: 8px; font-size: 13px; color: var(--rw-text-2); cursor: pointer; line-height: 1.45; }
.rw-check-row input { margin-top: 3px; accent-color: var(--rw-pine); cursor: pointer; }

@media (max-width: 960px) {
  .rw-kv-grid { grid-template-columns: 1fr; }
  .rw-resource-tiles { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 760px) {
  .rw-page-title-block, .rw-detail-title-col { flex-basis: 100%; overflow-wrap: anywhere; }
  .rw-vcn-switcher, .rw-vcn-switcher select, .rw-meta-item { min-width: 0; max-width: 100%; }
  .rw-meta-k { flex: none; white-space: nowrap; }
  .rw-submeta-bar, .rw-inline-acts { flex-wrap: wrap; }
  .rw-table-wrap { container-type: normal; overflow: visible; }
  .rw-table, .rw-table tbody { display: block; }
  .rw-table thead {
    position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap;
  }
  .rw-table tbody tr {
    display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px;
    padding: 14px; border-bottom: 1px solid var(--rw-divider); align-items: start;
  }
  .rw-table tbody tr:last-child { border-bottom: 0; }
  .rw-table tbody tr:hover { background: var(--rw-surface); }
  .rw-table td {
    display: block; min-width: 0; padding: 0; border: 0; text-align: start;
    white-space: normal; overflow-wrap: anywhere;
  }
  .rw-table td[data-label]::before {
    display: block; margin-bottom: 4px; content: attr(data-label); color: var(--rw-text-muted);
    font: 600 12px/1.35 var(--sans, sans-serif);
  }
  .rw-table td.rw-card-heading { grid-area: 1 / 1; }
  .rw-table td.rw-card-status { grid-area: 1 / 2; justify-self: end; }
  .rw-table td.rw-card-wide, .rw-table td.rw-col-act { grid-column: 1 / -1; width: auto; }
  .rw-table tr:not(.is-expanded) > .rw-card-extra { display: none; }
  .rw-table .rw-nowrap, .rw-table .rw-pill, .rw-table .rw-status-tag { white-space: normal; }
  .rw-table .rw-entity-link, .rw-table .rw-inline-link { max-width: 100%; overflow-wrap: anywhere; }
  .rw-table .rw-count-link, .rw-table .rw-inline-link { min-height: 32px; min-width: 32px; text-align: start; }
  .rw-table td.rw-col-act {
    margin-top: 2px; padding-top: 10px; border-top: 1px solid var(--rw-divider);
  }
  .rw-col-act .rw-inline-acts { display: flex; gap: 8px; }
  .rw-table .rw-btn-xs { min-height: 36px; min-width: 36px; height: auto; }
  .rw-table .rw-card-disclosure { margin-inline-end: auto; }
}
@media (max-width: 640px) {
  .rw-resource-tiles { grid-template-columns: 1fr; }
  .rw-field-2col { grid-template-columns: 1fr; }
}
</style>
