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
  activateOciSchedule,
  createOciSchedule,
  createOciSupportIncident,
  deactivateOciSchedule,
  deleteOciPathTest,
  deleteOciSchedule,
  getOciSchedulerOverview,
  getOciSupportDetail,
  getOciSupportOverview,
  listOciEmailHttpSenders,
  listOciSavedPathTests,
  listOciSupportCategories,
  runOciNetworkPathAnalysis,
  saveOciPathTest,
  submitOciEmailHttp,
  updateOciSupportIncident,
  type OciEmailHttpReceipt,
  type OciEmailHttpSendersOverview,
  type OciPathAnalysisResult,
  type OciPathSecurityAction,
  type OciPathTrafficNode,
  type OciSavedPathTest,
  type OciSavedPathTestsOverview,
  type OciScheduleItem,
  type OciSchedulerOverview,
  type OciSupportCategory,
  type OciSupportIncidentDetail,
  type OciSupportIncidentItem,
  type OciSupportOverview,
} from '@/api/ociOpsTools'
import { isRedwoodSkin } from '@/composables/useUiSkin'
import { accountDisplayName, useRedwoodScopeStore } from '@/skins/oci-redwood/stores/useRedwoodScope'
import GovernanceHintButton from './components/GovernanceHintButton.vue'
import SupportRichText from './components/SupportRichText.vue'

type TabKey = 'support' | 'networkPath' | 'scheduler' | 'emailHttp'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()

const activeTab = ref<TabKey>('support')
const tabKeys: TabKey[] = ['support', 'networkPath', 'scheduler', 'emailHttp']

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
  { key: 'support' as TabKey, label: t('opsTools.tabs.support'), icon: 'i-mdi-lifebuoy' },
  { key: 'networkPath' as TabKey, label: t('opsTools.tabs.networkPath'), icon: 'i-mdi-transit-connection-variant' },
  { key: 'scheduler' as TabKey, label: t('opsTools.tabs.scheduler'), icon: 'i-mdi-calendar-clock-outline' },
  { key: 'emailHttp' as TabKey, label: t('opsTools.tabs.emailHttp'), icon: 'i-mdi-email-fast-outline' },
])

let disposed = false
let supportSeq = 0
let testsSeq = 0
let schedulerSeq = 0
let emailSeq = 0

// ---- 1. Support (CIMS) State ----
const supportLoading = ref(false)
const supportError = ref('')
const supportOverview = ref<OciSupportOverview | null>(null)
const supportProblemType = ref('TECH')
const supportStateFilter = ref('ALL')

const detailDrawerOpen = ref(false)
const detailLoading = ref(false)
const ticketDetail = ref<OciSupportIncidentDetail | null>(null)
const replyComments = ref('')
const replySubmitting = ref(false)

const createTicketOpen = ref(false)
const createTicketSubmitting = ref(false)
const createTicketTouched = ref(false)
const categoriesLoading = ref(false)
const supportCategories = ref<OciSupportCategory[]>([])
const ticketForm = ref({
  problemType: 'TECH',
  severity: 'MEDIUM',
  categoryKey: '',
  subCategoryKey: '',
  issueTypeKey: '',
  title: '',
  description: '',
})

const activeSubCategories = computed(() => {
  const cat = supportCategories.value.find(c => c.key === ticketForm.value.categoryKey)
  return cat?.subCategories || []
})

const activeIssueTypes = computed(() => {
  const sub = activeSubCategories.value.find(s => s.key === ticketForm.value.subCategoryKey)
  return sub?.issueTypes || []
})

// ---- 2. Network Path Analyzer State ----
const pathAnalyzing = ref(false)
const pathError = ref('')
const pathResult = ref<OciPathAnalysisResult | null>(null)
const savedTestsLoading = ref(false)
const savedTestsOverview = ref<OciSavedPathTestsOverview | null>(null)
const saveTestOpen = ref(false)
const saveTestSubmitting = ref(false)
const saveTestName = ref('')

const pathForm = ref({
  sourceType: 'IP' as 'IP' | 'VNIC',
  sourceAddress: '1.1.1.1',
  sourceVnicId: '',
  destType: 'IP' as 'IP' | 'VNIC',
  destAddress: '',
  destVnicId: '',
  protocol: 'TCP' as 'TCP' | 'UDP' | 'ICMP',
  sourcePort: null as number | null,
  destPort: 22 as number | null,
  icmpType: 8 as number | null,
  icmpCode: 0 as number | null,
  biDirectional: true,
})

const portPresets = [
  { label: 'SSH 22', port: 22 },
  { label: 'HTTP 80', port: 80 },
  { label: 'HTTPS 443', port: 443 },
  { label: 'MySQL 3306', port: 3306 },
  { label: 'RDP 3389', port: 3389 },
]

// ---- 3. Resource Scheduler State ----
const schedulerLoading = ref(false)
const schedulerError = ref('')
const schedulerOverview = ref<OciSchedulerOverview | null>(null)
const schedulerMutatingId = ref('')
const createScheduleOpen = ref(false)
const createScheduleSubmitting = ref(false)
const createScheduleTouched = ref(false)
const scheduleForm = ref({
  displayName: '',
  description: '',
  action: 'STOP_RESOURCE' as 'START_RESOURCE' | 'STOP_RESOURCE' | 'BACKUP_RESOURCE',
  recurrenceType: 'CRON' as 'CRON' | 'ICAL',
  recurrenceDetails: '0 0 * * *',
  localTimeZone: 'Asia/Shanghai',
  selectedInstanceIds: [] as string[],
  manualOcids: '',
})

const timeZoneOptions = [
  'Asia/Shanghai',
  'UTC',
  'Asia/Tokyo',
  'Asia/Singapore',
  'Asia/Seoul',
  'America/Los_Angeles',
  'America/New_York',
  'Europe/London',
  'Europe/Frankfurt',
]

// ---- 4. Email HTTPS State ----
const emailSendersLoading = ref(false)
const emailSendersError = ref('')
const emailSendersOverview = ref<OciEmailHttpSendersOverview | null>(null)
const emailSubmitting = ref(false)
const emailReceipt = ref<OciEmailHttpReceipt | null>(null)
const emailBodyMode = ref<'text' | 'html' | 'both'>('text')
const emailForm = ref({
  fromEmail: '',
  fromName: '',
  toRaw: '',
  ccRaw: '',
  bccRaw: '',
  replyTo: '',
  subject: '',
  bodyText: '',
  bodyHtml: '',
})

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

function shortenOcid(ocid: string | null | undefined): string {
  if (!ocid) return '—'
  if (ocid.length <= 28) return ocid
  return `${ocid.slice(0, 16)}…${ocid.slice(-10)}`
}

function selectTab(key: TabKey) {
  activeTab.value = key
  const tabEl = document.getElementById(`ops-tab-${key}`)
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
  const target = document.getElementById(`ops-tab-${nextKey}`)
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
    // Fallback to Redwood topbar scope or query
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

// ---- Tab Loaders ----
async function loadSupport() {
  const tid = effectiveTenantId.value
  if (!tid) {
    supportOverview.value = null
    return
  }
  const current = ++supportSeq
  supportLoading.value = true
  supportError.value = ''
  try {
    const data = await getOciSupportOverview(tid, supportProblemType.value, supportStateFilter.value)
    if (disposed || current !== supportSeq) return
    supportOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== supportSeq) return
    supportError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === supportSeq) supportLoading.value = false
  }
}

async function loadSavedPathTests() {
  const tid = effectiveTenantId.value
  if (!tid) {
    savedTestsOverview.value = null
    return
  }
  const current = ++testsSeq
  savedTestsLoading.value = true
  try {
    const data = await listOciSavedPathTests(tid)
    if (disposed || current !== testsSeq) return
    savedTestsOverview.value = data
  } catch {
    if (!disposed && current === testsSeq) savedTestsOverview.value = null
  } finally {
    if (!disposed && current === testsSeq) savedTestsLoading.value = false
  }
}

async function loadScheduler() {
  const tid = effectiveTenantId.value
  if (!tid) {
    schedulerOverview.value = null
    return
  }
  const current = ++schedulerSeq
  schedulerLoading.value = true
  schedulerError.value = ''
  try {
    const data = await getOciSchedulerOverview(tid)
    if (disposed || current !== schedulerSeq) return
    schedulerOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== schedulerSeq) return
    schedulerError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === schedulerSeq) schedulerLoading.value = false
  }
}

async function loadEmailSenders() {
  const tid = effectiveTenantId.value
  if (!tid) {
    emailSendersOverview.value = null
    return
  }
  const current = ++emailSeq
  emailSendersLoading.value = true
  emailSendersError.value = ''
  try {
    const data = await listOciEmailHttpSenders(tid)
    if (disposed || current !== emailSeq) return
    emailSendersOverview.value = data
    if (!emailForm.value.fromEmail && data.senders.length > 0) {
      const firstActive = data.senders.find(s => s.lifecycleState === 'ACTIVE') || data.senders[0]
      if (firstActive) emailForm.value.fromEmail = firstActive.emailAddress
    }
  } catch (err: unknown) {
    if (disposed || current !== emailSeq) return
    emailSendersError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === emailSeq) emailSendersLoading.value = false
  }
}

async function loadTabData(tab: TabKey) {
  if (!effectiveTenantId.value) return
  if (tab === 'support') await loadSupport()
  else if (tab === 'networkPath') await loadSavedPathTests()
  else if (tab === 'scheduler') await loadScheduler()
  else if (tab === 'emailHttp') await loadEmailSenders()
}

function handleRefreshActive() {
  void loadTabData(activeTab.value)
}

// ---- 1. Support Actions ----
function handleSupportFilterChange() {
  void loadSupport()
}

function severityTone(sev: string): string {
  const u = (sev || '').toUpperCase()
  if (u === 'HIGHEST' || u === 'HIGH') return 'danger'
  if (u === 'MEDIUM') return 'warn'
  return 'neutral'
}

function ticketStateTone(state: string): string {
  return (state || '').toUpperCase() === 'CLOSED' ? 'neutral' : 'ok'
}

async function openTicketDetail(item: OciSupportIncidentItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  detailDrawerOpen.value = true
  detailLoading.value = true
  ticketDetail.value = null
  replyComments.value = ''
  try {
    const detail = await getOciSupportDetail(tid, item.key, item.problemType || supportProblemType.value)
    if (!disposed) ticketDetail.value = detail
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    if (!disposed) detailLoading.value = false
  }
}

async function submitTicketAction(actionType: 'NOTES' | 'CLOSE' | 'REOPEN') {
  const tid = effectiveTenantId.value
  const detail = ticketDetail.value
  if (!tid || !detail) return
  const text = replyComments.value.trim()
  if (!text) {
    ElMessage.warning(t('opsTools.support.replyRequired'))
    return
  }
  replySubmitting.value = true
  try {
    await updateOciSupportIncident({
      tenantId: tid,
      incidentKey: detail.key,
      problemType: detail.problemType || supportProblemType.value,
      actionType,
      comments: text,
    })
    if (actionType === 'CLOSE') ElMessage.success(t('opsTools.support.closeSuccess'))
    else if (actionType === 'REOPEN') ElMessage.success(t('opsTools.support.reopenSuccess'))
    else ElMessage.success(t('opsTools.support.replySuccess'))
    replyComments.value = ''
    await openTicketDetail(detail)
    void loadSupport()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    replySubmitting.value = false
  }
}

let categoriesSeq = 0

async function loadSupportCategoriesForForm(problemType: string) {
  const tid = effectiveTenantId.value
  if (!tid) return
  const current = ++categoriesSeq
  categoriesLoading.value = true
  supportCategories.value = []
  ticketForm.value.categoryKey = ''
  ticketForm.value.subCategoryKey = ''
  ticketForm.value.issueTypeKey = ''
  try {
    const list = await listOciSupportCategories(tid, problemType)
    if (disposed || current !== categoriesSeq) return
    supportCategories.value = list
    if (list.length > 0) {
      ticketForm.value.categoryKey = list[0]!.key
      const firstSub = list[0]!.subCategories[0]
      if (firstSub) {
        ticketForm.value.subCategoryKey = firstSub.key
        const firstIssue = firstSub.issueTypes[0]
        if (firstIssue) ticketForm.value.issueTypeKey = firstIssue.key
      }
    }
  } catch (err: unknown) {
    if (disposed || current !== categoriesSeq) return
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    if (!disposed && current === categoriesSeq) categoriesLoading.value = false
  }
}

function openCreateTicketDialog() {
  createTicketTouched.value = false
  ticketForm.value = {
    problemType: supportProblemType.value || 'TECH',
    severity: 'MEDIUM',
    categoryKey: '',
    subCategoryKey: '',
    issueTypeKey: '',
    title: '',
    description: '',
  }
  createTicketOpen.value = true
  void loadSupportCategoriesForForm(ticketForm.value.problemType)
}

function handleCreateTicketTypeChange(val: string) {
  ticketForm.value.problemType = val
  void loadSupportCategoriesForForm(val)
}

function handleCategoryChange(catKey: string) {
  ticketForm.value.categoryKey = catKey
  const subs = activeSubCategories.value
  ticketForm.value.subCategoryKey = subs[0]?.key || ''
  ticketForm.value.issueTypeKey = subs[0]?.issueTypes[0]?.key || ''
}

function handleSubCategoryChange(subKey: string) {
  ticketForm.value.subCategoryKey = subKey
  const issues = activeIssueTypes.value
  ticketForm.value.issueTypeKey = issues[0]?.key || ''
}

async function submitCreateTicket() {
  const tid = effectiveTenantId.value
  if (!tid) return
  createTicketTouched.value = true
  if (
    !ticketForm.value.title.trim()
    || !ticketForm.value.description.trim()
    || !ticketForm.value.categoryKey
    || (activeSubCategories.value.length > 0 && !ticketForm.value.subCategoryKey)
    || (activeIssueTypes.value.length > 0 && !ticketForm.value.issueTypeKey)
  ) {
    ElMessage.warning(t('opsTools.support.requiredField'))
    return
  }
  createTicketSubmitting.value = true
  try {
    const res = await createOciSupportIncident({
      tenantId: tid,
      problemType: ticketForm.value.problemType,
      severity: ticketForm.value.severity,
      categoryKey: ticketForm.value.categoryKey,
      subCategoryKey: ticketForm.value.subCategoryKey,
      issueTypeKey: ticketForm.value.issueTypeKey,
      title: ticketForm.value.title.trim(),
      description: ticketForm.value.description.trim(),
    })
    ElMessage.success(t('opsTools.support.createSuccess', { ticketNumber: res.ticketNumber || res.key }))
    createTicketOpen.value = false
    supportProblemType.value = ticketForm.value.problemType
    void loadSupport()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    createTicketSubmitting.value = false
  }
}

// ---- 2. Network Path Actions ----
function applyPortPreset(port: number) {
  if (pathForm.value.protocol === 'ICMP') {
    pathForm.value.protocol = 'TCP'
  }
  pathForm.value.destPort = port
}

async function handleRunPathAnalysis() {
  const tid = effectiveTenantId.value
  if (!tid) return
  pathAnalyzing.value = true
  pathError.value = ''
  try {
    const res = await runOciNetworkPathAnalysis({
      tenantId: tid,
      sourceType: pathForm.value.sourceType,
      sourceAddress: pathForm.value.sourceAddress.trim() || undefined,
      sourceVnicId: pathForm.value.sourceVnicId.trim() || undefined,
      destType: pathForm.value.destType,
      destAddress: pathForm.value.destAddress.trim() || undefined,
      destVnicId: pathForm.value.destVnicId.trim() || undefined,
      protocol: pathForm.value.protocol,
      sourcePort: pathForm.value.sourcePort,
      destPort: pathForm.value.destPort,
      icmpType: pathForm.value.icmpType,
      icmpCode: pathForm.value.icmpCode,
      biDirectional: pathForm.value.biDirectional,
    })
    if (!disposed) pathResult.value = res
  } catch (err: unknown) {
    pathError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed) pathAnalyzing.value = false
  }
}

function openSaveTestDialog() {
  saveTestName.value = ''
  saveTestOpen.value = true
}

async function submitSaveTest() {
  const tid = effectiveTenantId.value
  if (!tid) return
  if (!saveTestName.value.trim()) {
    ElMessage.warning(t('opsTools.support.requiredField'))
    return
  }
  saveTestSubmitting.value = true
  try {
    await saveOciPathTest({
      tenantId: tid,
      displayName: saveTestName.value.trim(),
      sourceType: pathForm.value.sourceType,
      sourceAddress: pathForm.value.sourceAddress.trim() || undefined,
      sourceVnicId: pathForm.value.sourceVnicId.trim() || undefined,
      destType: pathForm.value.destType,
      destAddress: pathForm.value.destAddress.trim() || undefined,
      destVnicId: pathForm.value.destVnicId.trim() || undefined,
      protocol: pathForm.value.protocol,
      sourcePort: pathForm.value.sourcePort,
      destPort: pathForm.value.destPort,
      icmpType: pathForm.value.icmpType,
      icmpCode: pathForm.value.icmpCode,
      biDirectional: pathForm.value.biDirectional,
    })
    ElMessage.success(t('opsTools.networkPath.saveSuccess'))
    saveTestOpen.value = false
    void loadSavedPathTests()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    saveTestSubmitting.value = false
  }
}

function loadSavedTestIntoForm(testItem: OciSavedPathTest) {
  pathForm.value.sourceType = testItem.sourceEndpoint.type === 'VNIC' ? 'VNIC' : 'IP'
  pathForm.value.sourceAddress = testItem.sourceEndpoint.address || ''
  pathForm.value.sourceVnicId = testItem.sourceEndpoint.vnicId || ''
  pathForm.value.destType = testItem.destinationEndpoint.type === 'VNIC' ? 'VNIC' : 'IP'
  pathForm.value.destAddress = testItem.destinationEndpoint.address || ''
  pathForm.value.destVnicId = testItem.destinationEndpoint.vnicId || ''
  if (testItem.protocol === 'UDP' || testItem.protocol === 'ICMP') {
    pathForm.value.protocol = testItem.protocol
  } else {
    pathForm.value.protocol = 'TCP'
  }
  pathForm.value.sourcePort = testItem.protocolParameters.sourcePort ?? null
  pathForm.value.destPort = testItem.protocolParameters.destPort ?? null
  pathForm.value.icmpType = testItem.protocolParameters.icmpType ?? 8
  pathForm.value.icmpCode = testItem.protocolParameters.icmpCode ?? 0
  pathForm.value.biDirectional = testItem.biDirectional
}

async function handleDeleteSavedTest(testItem: OciSavedPathTest) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('opsTools.networkPath.deleteConfirm', { name: testItem.displayName }),
      t('opsTools.networkPath.deleteTest'),
      { type: 'warning', confirmButtonText: t('opsTools.networkPath.deleteTest'), cancelButtonText: t('opsTools.support.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciPathTest(tid, testItem.id)
    ElMessage.success(t('opsTools.networkPath.deleteSuccess'))
    void loadSavedPathTests()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

function formatBlockReason(code: string): string {
  const key = `opsTools.networkPath.reasonLabels.${code}`
  const translated = t(key)
  return translated === key ? code : translated
}

function securityActionTone(sec: OciPathSecurityAction | null | undefined): string {
  if (!sec) return 'neutral'
  if (sec.action === 'DENIED' || sec.action === 'ZPR_DENIED') return 'danger'
  if (sec.action === 'ALLOWED' || sec.action === 'ZPR_ALLOWED') return 'ok'
  return 'neutral'
}

function formatEvaluatedIds(sec: OciPathSecurityAction | null | undefined): string {
  if (!sec) return ''
  const ids = [...(sec.evaluatedSecurityListIds || []), ...(sec.evaluatedNsgIds || [])]
  if (ids.length === 0) return ''
  return ids.map(shortenOcid).join(', ')
}

function formatNodeBlockSummary(node: OciPathTrafficNode): string {
  const reasons = (node.blockReasons || []).map(formatBlockReason).join(' / ')
  return `[${node.direction} #${node.hopIndex}] ${node.entityType} (${shortenOcid(node.entityId)}): ${reasons}`
}

// ---- 3. Resource Scheduler Actions ----
function openCreateScheduleDialog() {
  createScheduleTouched.value = false
  scheduleForm.value = {
    displayName: '',
    description: '',
    action: 'STOP_RESOURCE',
    recurrenceType: 'CRON',
    recurrenceDetails: '0 0 * * *',
    localTimeZone: 'Asia/Shanghai',
    selectedInstanceIds: [],
    manualOcids: '',
  }
  createScheduleOpen.value = true
}

function applyCronPreset(expr: string, action: 'START_RESOURCE' | 'STOP_RESOURCE') {
  scheduleForm.value.recurrenceType = 'CRON'
  scheduleForm.value.recurrenceDetails = expr
  scheduleForm.value.action = action
}

function scheduleActionLabel(action: string): string {
  if (action === 'START_RESOURCE') return t('opsTools.scheduler.actionStart')
  if (action === 'STOP_RESOURCE') return t('opsTools.scheduler.actionStop')
  if (action === 'BACKUP_RESOURCE') return t('opsTools.scheduler.actionBackup')
  return action
}

function scheduleActionTone(action: string): string {
  if (action === 'START_RESOURCE') return 'ok'
  if (action === 'STOP_RESOURCE') return 'warn'
  return 'neutral'
}

function scheduleStateTone(state: string): string {
  const u = (state || '').toUpperCase()
  if (u === 'ACTIVE') return 'ok'
  if (u === 'INACTIVE') return 'warn'
  if (u === 'FAILED') return 'danger'
  return 'neutral'
}

async function submitCreateSchedule() {
  const tid = effectiveTenantId.value
  if (!tid) return
  createScheduleTouched.value = true
  const manualList = scheduleForm.value.manualOcids
    .split(/[\n,\s]+/)
    .map(s => s.trim())
    .filter(Boolean)
  const mergedResources = Array.from(new Set([...scheduleForm.value.selectedInstanceIds, ...manualList]))

  if (!scheduleForm.value.displayName.trim() || !scheduleForm.value.recurrenceDetails.trim()) {
    ElMessage.warning(t('opsTools.scheduler.cronRequired'))
    return
  }
  if (mergedResources.length === 0) {
    ElMessage.warning(t('opsTools.scheduler.resourceRequired'))
    return
  }

  createScheduleSubmitting.value = true
  try {
    await createOciSchedule({
      tenantId: tid,
      displayName: scheduleForm.value.displayName.trim(),
      description: scheduleForm.value.description.trim() || undefined,
      action: scheduleForm.value.action,
      recurrenceType: scheduleForm.value.recurrenceType,
      recurrenceDetails: scheduleForm.value.recurrenceDetails.trim(),
      resourceIds: mergedResources,
      localTimeZone: scheduleForm.value.localTimeZone,
    })
    ElMessage.success(t('opsTools.scheduler.createSuccess'))
    createScheduleOpen.value = false
    void loadScheduler()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    createScheduleSubmitting.value = false
  }
}

async function handleToggleSchedule(item: OciScheduleItem, activate: boolean) {
  const tid = effectiveTenantId.value
  if (!tid) return
  schedulerMutatingId.value = item.id
  try {
    if (activate) {
      await activateOciSchedule(tid, item.id)
      ElMessage.success(t('opsTools.scheduler.activateSuccess'))
    } else {
      await deactivateOciSchedule(tid, item.id)
      ElMessage.success(t('opsTools.scheduler.deactivateSuccess'))
    }
    void loadScheduler()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    schedulerMutatingId.value = ''
  }
}

async function handleDeleteSchedule(item: OciScheduleItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('opsTools.scheduler.deleteConfirm', { name: item.displayName }),
      t('opsTools.scheduler.delete'),
      { type: 'warning', confirmButtonText: t('opsTools.scheduler.delete'), cancelButtonText: t('opsTools.support.cancel') },
    )
  } catch {
    return
  }
  schedulerMutatingId.value = item.id
  try {
    await deleteOciSchedule(tid, item.id)
    ElMessage.success(t('opsTools.scheduler.deleteSuccess'))
    void loadScheduler()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    schedulerMutatingId.value = ''
  }
}

// ---- 4. Email HTTPS Actions ----
function splitAddressInput(raw: string): string[] {
  return raw
    .split(/[,;\s\n\r]+/)
    .map(s => s.trim())
    .filter(Boolean)
}

async function handleSubmitEmailHttp() {
  const tid = effectiveTenantId.value
  if (!tid) return
  emailSubmitting.value = true
  try {
    const receipt = await submitOciEmailHttp({
      tenantId: tid,
      fromEmail: emailForm.value.fromEmail.trim(),
      fromName: emailForm.value.fromName.trim() || undefined,
      toEmails: splitAddressInput(emailForm.value.toRaw),
      ccEmails: splitAddressInput(emailForm.value.ccRaw),
      bccEmails: splitAddressInput(emailForm.value.bccRaw),
      replyTo: emailForm.value.replyTo.trim() || undefined,
      subject: emailForm.value.subject.trim(),
      bodyText: emailBodyMode.value !== 'html' ? emailForm.value.bodyText : undefined,
      bodyHtml: emailBodyMode.value !== 'text' ? emailForm.value.bodyHtml : undefined,
    })
    emailReceipt.value = receipt
    ElMessage.success(t('opsTools.emailHttp.sendSuccess'))
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    emailSubmitting.value = false
  }
}

// ---- Lifecycle ----
watch(effectiveTenantId, () => {
  pathResult.value = null
  emailReceipt.value = null
  emailForm.value.fromEmail = ''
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
          :aria-label="t('opsTools.tablistAria')"
          class="hg-tablist"
        >
          <button
            v-for="(item, idx) in tabList"
            :id="`ops-tab-${item.key}`"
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
              :placeholder="t('opsTools.selectTenant')"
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
              :placeholder="t('opsTools.selectRegion')"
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
            <span>{{ t('opsTools.refresh') }}</span>
          </button>

          <template v-if="activeTab === 'support'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateTicketDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('opsTools.support.createBtn') }}</span>
            </button>
          </template>

          <template v-else-if="activeTab === 'networkPath'">
            <GovernanceHintButton
              :title="t('opsTools.networkPath.formTitle')"
              :text="t('opsTools.networkPath.formDesc')"
              variant="info"
            />
          </template>

          <template v-else-if="activeTab === 'scheduler'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateScheduleDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('opsTools.scheduler.createBtn') }}</span>
            </button>
            <GovernanceHintButton
              :text="t('opsTools.scheduler.hintBanner')"
              variant="info"
            />
          </template>

          <template v-else-if="activeTab === 'emailHttp'">
            <GovernanceHintButton
              :title="t('opsTools.emailHttp.bannerTitle')"
              :text="`${t('opsTools.emailHttp.bannerDesc')}\n\n${t('opsTools.emailHttp.isolationWarn')}`"
              variant="warn"
            />
          </template>
        </div>
      </div>

      <!-- No Tenant Selected Empty State -->
      <div v-if="!effectiveTenantId" class="hg-empty-block">
        <i class="i-mdi-wrench-clock-outline hg-empty-ic" aria-hidden="true" />
        <h3 class="hg-section-title">{{ t('opsTools.noTenantTitle') }}</h3>
        <p class="hg-sub-line">{{ t('opsTools.noTenantDesc') }}</p>
      </div>

      <template v-else>
        <!-- TAB 1: Support Tickets (CIMS) -->
        <div
          role="tabpanel"
          aria-labelledby="ops-tab-support"
          :hidden="activeTab !== 'support'"
        >
          <div class="hg-panel-inner">
            <div class="hg-advisor-filters">
              <div class="hg-search-bar">
                <el-select
                  v-model="supportProblemType"
                  class="hg-type-select"
                  @change="handleSupportFilterChange"
                >
                  <el-option value="TECH" :label="t('opsTools.support.typeTech')" />
                  <el-option value="ACCOUNT" :label="t('opsTools.support.typeAccount')" />
                  <el-option value="LIMIT" :label="t('opsTools.support.typeLimit')" />
                </el-select>

                <el-select
                  v-model="supportStateFilter"
                  class="hg-state-select"
                  @change="handleSupportFilterChange"
                >
                  <el-option value="ALL" :label="t('opsTools.support.allStates')" />
                  <el-option value="ACTIVE" :label="t('opsTools.support.activeState')" />
                  <el-option value="CLOSED" :label="t('opsTools.support.closedState')" />
                </el-select>
              </div>
            </div>

            <div v-if="supportError" class="hg-alert danger" role="alert">
              {{ supportError }}
            </div>

            <div v-if="supportOverview" class="hg-kpi-grid">
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.support.kpiTotal') }}</span>
                <span class="hg-kpi-value hg-mono">{{ supportOverview.summary.totalIncidents }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.support.kpiActive') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ supportOverview.summary.activeCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.support.kpiClosed') }}</span>
                <span class="hg-kpi-value hg-mono">{{ supportOverview.summary.closedCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.support.kpiHomeRegion') }}</span>
                <span class="hg-kpi-value hg-mono ops-kpi-sm">{{ supportOverview.homeRegion }}</span>
              </div>
            </div>

            <div v-if="supportLoading" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div
              v-else-if="supportOverview && supportOverview.incidents.length > 0"
              tabindex="0"
              role="region"
              aria-labelledby="ops-support-caption"
              class="hg-table-wrap"
            >
              <table class="hg-table ops-support-table">
                <caption id="ops-support-caption" class="ops-sr-only">
                  {{ t('opsTools.support.tableCaption') }}
                </caption>
                <thead>
                  <tr>
                    <th scope="col" class="ops-col-nowrap">{{ t('opsTools.support.colTicketNo') }}</th>
                    <th scope="col">{{ t('opsTools.support.colTitle') }}</th>
                    <th scope="col" class="ops-col-nowrap">{{ t('opsTools.support.colSeverity') }}</th>
                    <th scope="col" class="ops-col-nowrap">{{ t('opsTools.support.colState') }}</th>
                    <th scope="col" class="ops-col-nowrap">{{ t('opsTools.support.colUpdated') }}</th>
                    <th scope="col" class="ops-col-nowrap">{{ t('opsTools.support.colActions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="inc in supportOverview.incidents" :key="inc.key">
                    <th scope="row" class="hg-mono ops-col-nowrap">{{ inc.ticketNumber || inc.key || '—' }}</th>
                    <td :data-label="t('opsTools.support.colTitle')" class="hg-cell-primary ops-col-title">
                      <div
                        class="hg-name-main ops-title-ellipsis"
                        :title="inc.title || inc.ticketNumber || inc.key"
                      >
                        {{ inc.title || inc.ticketNumber || inc.key }}
                      </div>
                      <div class="hg-sub-line">{{ inc.problemType }}</div>
                    </td>
                    <td :data-label="t('opsTools.support.colSeverity')" class="ops-col-nowrap">
                      <span class="hg-pill" :class="severityTone(inc.severity)">{{ inc.severity }}</span>
                    </td>
                    <td :data-label="t('opsTools.support.colState')" class="ops-col-nowrap">
                      <span class="hg-pill" :class="ticketStateTone(inc.lifecycleState)">{{ inc.lifecycleState }}</span>
                    </td>
                    <td :data-label="t('opsTools.support.colUpdated')" class="hg-mono ops-col-nowrap">
                      {{ formatDate(inc.timeUpdated || inc.timeCreated) }}
                    </td>
                    <td :data-label="t('opsTools.support.colActions')" class="ops-col-nowrap">
                      <button type="button" class="hg-link-btn" @click="openTicketDetail(inc)">
                        {{ t('opsTools.support.viewDetail') }}
                      </button>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-else-if="!supportError" class="hg-empty-block">
              <i class="i-mdi-lifebuoy hg-empty-ic" aria-hidden="true" />
              <div class="hg-name-main">{{ t('opsTools.support.emptyTitle') }}</div>
              <div class="hg-sub-line">{{ t('opsTools.support.emptyDesc') }}</div>
            </div>
          </div>
        </div>

        <!-- TAB 2: Network Path Analyzer -->
        <div
          role="tabpanel"
          aria-labelledby="ops-tab-networkPath"
          :hidden="activeTab !== 'networkPath'"
        >
          <div class="hg-panel-inner">
            <div class="hg-section">
              <h3 class="hg-section-title">{{ t('opsTools.networkPath.formTitle') }}</h3>
            </div>

            <div class="ops-two-col">
              <!-- Source -->
              <div class="hg-sub-form">
                <div class="hg-name-main">{{ t('opsTools.networkPath.sourceSection') }}</div>
                <label class="hg-field">
                  <span>{{ t('opsTools.networkPath.endpointType') }}</span>
                  <el-radio-group v-model="pathForm.sourceType">
                    <el-radio-button value="IP">{{ t('opsTools.networkPath.typeIp') }}</el-radio-button>
                    <el-radio-button value="VNIC">{{ t('opsTools.networkPath.typeVnic') }}</el-radio-button>
                  </el-radio-group>
                </label>
                <label v-if="pathForm.sourceType === 'VNIC'" class="hg-field">
                  <span>VNIC OCID</span>
                  <el-input
                    v-model="pathForm.sourceVnicId"
                    :placeholder="t('opsTools.networkPath.vnicPlaceholder')"
                    class="hg-mono"
                  />
                </label>
                <label class="hg-field">
                  <span>IP</span>
                  <el-input
                    v-model="pathForm.sourceAddress"
                    :placeholder="pathForm.sourceType === 'VNIC' ? t('opsTools.networkPath.optionalIpPlaceholder') : t('opsTools.networkPath.ipPlaceholder')"
                    class="hg-mono"
                  />
                </label>
              </div>

              <!-- Destination -->
              <div class="hg-sub-form">
                <div class="hg-name-main">{{ t('opsTools.networkPath.destSection') }}</div>
                <label class="hg-field">
                  <span>{{ t('opsTools.networkPath.endpointType') }}</span>
                  <el-radio-group v-model="pathForm.destType">
                    <el-radio-button value="IP">{{ t('opsTools.networkPath.typeIp') }}</el-radio-button>
                    <el-radio-button value="VNIC">{{ t('opsTools.networkPath.typeVnic') }}</el-radio-button>
                  </el-radio-group>
                </label>
                <label v-if="pathForm.destType === 'VNIC'" class="hg-field">
                  <span>VNIC OCID</span>
                  <el-input
                    v-model="pathForm.destVnicId"
                    :placeholder="t('opsTools.networkPath.vnicPlaceholder')"
                    class="hg-mono"
                  />
                </label>
                <label class="hg-field">
                  <span>IP</span>
                  <el-input
                    v-model="pathForm.destAddress"
                    :placeholder="pathForm.destType === 'VNIC' ? t('opsTools.networkPath.optionalIpPlaceholder') : t('opsTools.networkPath.ipPlaceholder')"
                    class="hg-mono"
                  />
                </label>
              </div>
            </div>

            <!-- Protocol + Ports -->
            <div class="hg-sub-form">
              <div class="ops-proto-grid">
                <label class="hg-field">
                  <span>{{ t('opsTools.networkPath.protocolLabel') }}</span>
                  <el-select v-model="pathForm.protocol" class="hg-full-w">
                    <el-option value="TCP" label="TCP (6)" />
                    <el-option value="UDP" label="UDP (17)" />
                    <el-option value="ICMP" label="ICMP (1)" />
                  </el-select>
                </label>

                <template v-if="pathForm.protocol !== 'ICMP'">
                  <label class="hg-field">
                    <span>{{ t('opsTools.networkPath.destPortLabel') }}</span>
                    <el-input-number
                      v-model="pathForm.destPort"
                      :min="1"
                      :max="65535"
                      :controls="false"
                      class="hg-full-w"
                    />
                  </label>
                  <label class="hg-field">
                    <span>{{ t('opsTools.networkPath.sourcePortLabel') }}</span>
                    <el-input-number
                      v-model="pathForm.sourcePort"
                      :min="1"
                      :max="65535"
                      :controls="false"
                      class="hg-full-w"
                    />
                  </label>
                </template>
                <template v-else>
                  <label class="hg-field">
                    <span>{{ t('opsTools.networkPath.icmpTypeLabel') }}</span>
                    <el-input-number v-model="pathForm.icmpType" :min="0" :max="255" class="hg-full-w" />
                  </label>
                  <label class="hg-field">
                    <span>{{ t('opsTools.networkPath.icmpCodeLabel') }}</span>
                    <el-input-number v-model="pathForm.icmpCode" :min="0" :max="255" class="hg-full-w" />
                  </label>
                </template>
              </div>

              <div class="hg-presets">
                <span class="hg-sub-line">{{ t('opsTools.networkPath.quickPorts') }}:</span>
                <button
                  v-for="preset in portPresets"
                  :key="preset.port"
                  type="button"
                  class="hg-preset-btn"
                  @click="applyPortPreset(preset.port)"
                >
                  {{ preset.label }}
                </button>
              </div>

              <div class="hg-advisor-filters">
                <el-checkbox v-model="pathForm.biDirectional">
                  {{ t('opsTools.networkPath.biDirectional') }}
                </el-checkbox>

                <div class="hg-row-actions">
                  <button
                    type="button"
                    class="hg-btn"
                    :disabled="pathAnalyzing"
                    @click="openSaveTestDialog"
                  >
                    <i class="i-mdi-content-save-outline" aria-hidden="true" />
                    <span>{{ t('opsTools.networkPath.saveTestBtn') }}</span>
                  </button>
                  <button
                    type="button"
                    class="hg-btn hg-btn-primary"
                    :disabled="pathAnalyzing"
                    @click="handleRunPathAnalysis"
                  >
                    <i :class="pathAnalyzing ? 'i-mdi-loading hg-spin' : 'i-mdi-radar'" aria-hidden="true" />
                    <span>{{ pathAnalyzing ? t('opsTools.networkPath.analyzing') : t('opsTools.networkPath.runAnalyze') }}</span>
                  </button>
                </div>
              </div>
            </div>

            <div v-if="pathError" class="hg-alert danger" role="alert">
              {{ pathError }}
            </div>

            <!-- Diagnosis Result -->
            <template v-if="pathResult">
              <div
                class="hg-alert"
                :class="pathResult.summaryStatus === 'REACHABLE' ? 'ops-alert-ok' : (pathResult.summaryStatus === 'UNREACHABLE' ? 'danger' : 'warn')"
              >
                <div class="hg-advisor-filters">
                  <strong>
                    {{
                      pathResult.summaryStatus === 'REACHABLE'
                        ? t('opsTools.networkPath.verdictReachable')
                        : pathResult.summaryStatus === 'UNREACHABLE'
                          ? t('opsTools.networkPath.verdictUnreachable')
                          : pathResult.summaryStatus === 'IN_PROGRESS'
                            ? t('opsTools.networkPath.verdictInProgress')
                            : t('opsTools.networkPath.verdictIndeterminate')
                    }}
                  </strong>
                  <span class="hg-mono">
                    {{ pathResult.sourceSummary }} → {{ pathResult.destinationSummary }} ({{ pathResult.protocol }})
                  </span>
                </div>
                <div v-if="pathResult.blockingHops.length > 0" class="ops-block-list">
                  <div>{{ t('opsTools.networkPath.blockingTitle', { count: pathResult.blockingHops.length }) }}</div>
                  <ul>
                    <li v-for="(bh, idx) in pathResult.blockingHops" :key="idx" class="hg-mono">
                      {{ formatNodeBlockSummary(bh) }}
                    </li>
                  </ul>
                </div>
              </div>

              <div v-for="(pathItem, pIdx) in pathResult.paths" :key="pIdx" class="hg-section">
                <template v-for="(routeObj, rIdx) in [pathItem.forwardRoute, pathItem.returnRoute]" :key="routeObj ? routeObj.direction : rIdx">
                  <div v-if="routeObj" class="hg-section">
                    <div class="hg-advisor-filters">
                      <h4 class="hg-section-title">
                        {{ routeObj.direction === 'RETURN' ? t('opsTools.networkPath.returnRouteTitle') : t('opsTools.networkPath.forwardRouteTitle') }}
                      </h4>
                      <span
                        class="hg-pill"
                        :class="routeObj.reachabilityStatus === 'REACHABLE' ? 'ok' : (routeObj.reachabilityStatus === 'UNREACHABLE' ? 'danger' : 'warn')"
                      >
                        {{ routeObj.reachabilityStatus }}
                      </span>
                    </div>
                    <p v-if="routeObj.description" class="hg-sub-line">{{ routeObj.description }}</p>

                    <div
                      tabindex="0"
                      role="region"
                      :aria-label="t('opsTools.networkPath.hopTableCaption')"
                      class="hg-table-wrap"
                    >
                      <table class="hg-table">
                        <caption class="ops-sr-only">{{ t('opsTools.networkPath.hopTableCaption') }}</caption>
                        <thead>
                          <tr>
                            <th scope="col">{{ t('opsTools.networkPath.colHop') }}</th>
                            <th scope="col">{{ t('opsTools.networkPath.colEntity') }}</th>
                            <th scope="col">{{ t('opsTools.networkPath.colRouting') }}</th>
                            <th scope="col">{{ t('opsTools.networkPath.colIngress') }}</th>
                            <th scope="col">{{ t('opsTools.networkPath.colEgress') }}</th>
                            <th scope="col">{{ t('opsTools.networkPath.colStatus') }}</th>
                          </tr>
                        </thead>
                        <tbody>
                          <tr v-for="node in routeObj.nodes" :key="`${routeObj.direction}-${node.hopIndex}`">
                            <th scope="row" class="hg-mono">#{{ node.hopIndex }}</th>
                            <td :data-label="t('opsTools.networkPath.colEntity')" class="hg-cell-primary">
                              <div class="hg-name-main">{{ node.entityType }}</div>
                              <div class="hg-ocid-line hg-mono">{{ shortenOcid(node.entityId) }}</div>
                            </td>
                            <td :data-label="t('opsTools.networkPath.colRouting')">
                              <span
                                v-if="node.routingAction"
                                class="hg-pill"
                                :class="node.routingAction.action === 'NO_ROUTE' ? 'danger' : (node.routingAction.action === 'FORWARDED' ? 'ok' : 'neutral')"
                              >
                                {{ node.routingAction.action }}
                              </span>
                              <div v-if="node.routingAction?.evaluatedVcnRouteTableId" class="hg-sub-line hg-mono">
                                {{ shortenOcid(node.routingAction.evaluatedVcnRouteTableId) }}
                              </div>
                            </td>
                            <td :data-label="t('opsTools.networkPath.colIngress')">
                              <span
                                v-if="node.ingressSecurityAction"
                                class="hg-pill"
                                :class="securityActionTone(node.ingressSecurityAction)"
                              >
                                {{ node.ingressSecurityAction.action }}
                              </span>
                              <div v-if="formatEvaluatedIds(node.ingressSecurityAction)" class="hg-sub-line hg-mono">
                                {{ formatEvaluatedIds(node.ingressSecurityAction) }}
                              </div>
                            </td>
                            <td :data-label="t('opsTools.networkPath.colEgress')">
                              <span
                                v-if="node.egressSecurityAction"
                                class="hg-pill"
                                :class="securityActionTone(node.egressSecurityAction)"
                              >
                                {{ node.egressSecurityAction.action }}
                              </span>
                              <div v-if="formatEvaluatedIds(node.egressSecurityAction)" class="hg-sub-line hg-mono">
                                {{ formatEvaluatedIds(node.egressSecurityAction) }}
                              </div>
                            </td>
                            <td :data-label="t('opsTools.networkPath.colStatus')">
                              <span class="hg-pill" :class="node.blocked ? 'danger' : 'ok'">
                                {{ node.blocked ? t('opsTools.networkPath.hopBlocked') : t('opsTools.networkPath.hopOk') }}
                              </span>
                            </td>
                          </tr>
                        </tbody>
                      </table>
                    </div>
                  </div>
                </template>
              </div>
            </template>

            <!-- Saved Path Analyzer Tests -->
            <div class="hg-section">
              <h4 id="ops-saved-tests-caption" class="hg-section-title">
                {{ t('opsTools.networkPath.savedTestsTitle') }}
              </h4>
              <div v-if="savedTestsLoading" class="hg-loading-box">
                <i class="i-mdi-loading hg-spin" aria-hidden="true" />
                <span>{{ t('pageLoading.loading') }}</span>
              </div>
              <div
                v-else-if="savedTestsOverview && savedTestsOverview.tests.length > 0"
                tabindex="0"
                role="region"
                aria-labelledby="ops-saved-tests-caption"
                class="hg-table-wrap"
              >
                <table class="hg-table">
                  <caption class="ops-sr-only">{{ t('opsTools.networkPath.savedTestsCaption') }}</caption>
                  <thead>
                    <tr>
                      <th scope="col">{{ t('opsTools.networkPath.colTestName') }}</th>
                      <th scope="col">{{ t('opsTools.networkPath.colEndpoints') }}</th>
                      <th scope="col">{{ t('opsTools.networkPath.colProto') }}</th>
                      <th scope="col">{{ t('opsTools.networkPath.colCreated') }}</th>
                      <th scope="col">{{ t('opsTools.networkPath.colActions') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="st in savedTestsOverview.tests" :key="st.id">
                      <th scope="row" class="hg-cell-primary">{{ st.displayName }}</th>
                      <td :data-label="t('opsTools.networkPath.colEndpoints')" class="hg-mono">
                        {{ st.sourceSummary }} → {{ st.destinationSummary }}
                      </td>
                      <td :data-label="t('opsTools.networkPath.colProto')">
                        <span class="hg-pill neutral">{{ st.protocol }}</span>
                      </td>
                      <td :data-label="t('opsTools.networkPath.colCreated')" class="hg-mono">
                        {{ formatDate(st.timeCreated) }}
                      </td>
                      <td :data-label="t('opsTools.networkPath.colActions')">
                        <div class="hg-row-actions">
                          <button type="button" class="hg-link-btn" @click="loadSavedTestIntoForm(st)">
                            {{ t('opsTools.networkPath.loadIntoForm') }}
                          </button>
                          <button type="button" class="hg-link-btn danger" @click="handleDeleteSavedTest(st)">
                            {{ t('opsTools.networkPath.deleteTest') }}
                          </button>
                        </div>
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
              <div v-else class="hg-empty-inline">
                <i class="i-mdi-information-outline" aria-hidden="true" />
                <span>{{ t('opsTools.networkPath.noSavedTests') }}</span>
              </div>
            </div>
          </div>
        </div>

        <!-- TAB 3: Resource Scheduler -->
        <div
          role="tabpanel"
          aria-labelledby="ops-tab-scheduler"
          :hidden="activeTab !== 'scheduler'"
        >
          <div class="hg-panel-inner">
            <div v-if="schedulerError" class="hg-alert danger" role="alert">
              {{ schedulerError }}
            </div>

            <div v-if="schedulerOverview?.warnings?.length" class="hg-alert warn">
              <ul>
                <li v-for="(w, idx) in schedulerOverview.warnings" :key="idx">{{ w }}</li>
              </ul>
            </div>

            <div v-if="schedulerOverview" class="hg-kpi-grid">
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.scheduler.kpiTotal') }}</span>
                <span class="hg-kpi-value hg-mono">{{ schedulerOverview.totalCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.scheduler.kpiActive') }}</span>
                <span class="hg-kpi-value hg-mono hg-text-ok">{{ schedulerOverview.activeCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.scheduler.kpiInactive') }}</span>
                <span class="hg-kpi-value hg-mono">{{ schedulerOverview.inactiveCount }}</span>
              </div>
              <div class="hg-kpi-card">
                <span class="hg-kpi-label">{{ t('opsTools.scheduler.kpiStopCount') }}</span>
                <span class="hg-kpi-value hg-mono">{{ schedulerOverview.stopActionCount }}</span>
              </div>
            </div>

            <div v-if="schedulerLoading" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div
              v-else-if="schedulerOverview && schedulerOverview.schedules.length > 0"
              tabindex="0"
              role="region"
              aria-labelledby="ops-scheduler-caption"
              class="hg-table-wrap"
            >
              <table class="hg-table">
                <caption id="ops-scheduler-caption" class="ops-sr-only">
                  {{ t('opsTools.scheduler.tableCaption') }}
                </caption>
                <thead>
                  <tr>
                    <th scope="col">{{ t('opsTools.scheduler.colName') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colAction') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colSchedule') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colResources') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colNextRun') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colState') }}</th>
                    <th scope="col">{{ t('opsTools.scheduler.colActions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="sch in schedulerOverview.schedules" :key="sch.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ sch.displayName }}</div>
                      <div v-if="sch.description" class="hg-sub-line">{{ sch.description }}</div>
                    </th>
                    <td :data-label="t('opsTools.scheduler.colAction')">
                      <span class="hg-pill" :class="scheduleActionTone(sch.action)">
                        {{ scheduleActionLabel(sch.action) }}
                      </span>
                    </td>
                    <td :data-label="t('opsTools.scheduler.colSchedule')">
                      <div class="hg-mono">{{ sch.recurrenceDetails }}</div>
                      <div class="hg-sub-line">{{ sch.recurrenceType }} · {{ sch.localTimeZone }}</div>
                    </td>
                    <td :data-label="t('opsTools.scheduler.colResources')" class="hg-mono">
                      {{ sch.resourceCount }}
                    </td>
                    <td :data-label="t('opsTools.scheduler.colNextRun')">
                      <div class="hg-mono">{{ formatDate(sch.timeNextRun) }}</div>
                      <div v-if="sch.lastRunStatus" class="hg-sub-line">{{ sch.lastRunStatus }}</div>
                    </td>
                    <td :data-label="t('opsTools.scheduler.colState')">
                      <span class="hg-pill" :class="scheduleStateTone(sch.lifecycleState)">
                        {{ sch.lifecycleState }}
                      </span>
                    </td>
                    <td :data-label="t('opsTools.scheduler.colActions')">
                      <div class="hg-row-actions">
                        <button
                          v-if="sch.lifecycleState === 'ACTIVE'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="schedulerMutatingId === sch.id"
                          @click="handleToggleSchedule(sch, false)"
                        >
                          {{ t('opsTools.scheduler.deactivate') }}
                        </button>
                        <button
                          v-else-if="sch.lifecycleState === 'INACTIVE'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="schedulerMutatingId === sch.id"
                          @click="handleToggleSchedule(sch, true)"
                        >
                          {{ t('opsTools.scheduler.activate') }}
                        </button>
                        <button
                          type="button"
                          class="hg-link-btn danger"
                          :disabled="schedulerMutatingId === sch.id"
                          @click="handleDeleteSchedule(sch)"
                        >
                          {{ t('opsTools.scheduler.delete') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>

            <div v-else-if="!schedulerError" class="hg-empty-block">
              <i class="i-mdi-calendar-clock-outline hg-empty-ic" aria-hidden="true" />
              <div class="hg-name-main">{{ t('opsTools.scheduler.emptyTitle') }}</div>
              <div class="hg-sub-line">{{ t('opsTools.scheduler.emptyDesc') }}</div>
            </div>
          </div>
        </div>

        <!-- TAB 4: Email Delivery HTTPS Submission -->
        <div
          role="tabpanel"
          aria-labelledby="ops-tab-emailHttp"
          :hidden="activeTab !== 'emailHttp'"
        >
          <div class="hg-panel-inner">
            <div class="hg-section">
              <h3 class="hg-section-title">{{ t('opsTools.emailHttp.bannerTitle') }}</h3>
            </div>

            <div v-if="emailSendersError" class="hg-alert danger" role="alert">
              {{ emailSendersError }}
            </div>

            <div v-if="emailSendersOverview" class="hg-query-echo">
              <span>{{ t('opsTools.emailHttp.endpointLabel') }}:</span>
              <code class="hg-mono">
                {{ emailSendersOverview.httpSubmitEndpoint || t('opsTools.emailHttp.endpointFallback') }}
              </code>
              <span class="hg-pill neutral">
                {{ t('opsTools.emailHttp.approvedCount', { active: emailSendersOverview.activeSenders, total: emailSendersOverview.totalSenders }) }}
              </span>
            </div>

            <div
              v-if="emailSendersOverview && !emailSendersLoading && emailSendersOverview.senders.length === 0"
              class="hg-alert warn"
            >
              {{ t('opsTools.emailHttp.noSendersHint') }}
            </div>

            <div class="hg-form">
              <div class="hg-field-row">
                <label class="hg-field">
                  <span>{{ t('opsTools.emailHttp.fromEmailLabel') }}</span>
                  <el-select
                    v-model="emailForm.fromEmail"
                    class="hg-full-w"
                    filterable
                    allow-create
                    default-first-option
                    :loading="emailSendersLoading"
                    :placeholder="t('opsTools.emailHttp.fromEmailPlaceholder')"
                  >
                    <el-option
                      v-for="sender in emailSendersOverview?.senders || []"
                      :key="sender.id"
                      :value="sender.emailAddress"
                      :label="`${sender.emailAddress} (${sender.lifecycleState})`"
                    />
                  </el-select>
                </label>

                <label class="hg-field">
                  <span>{{ t('opsTools.emailHttp.fromNameLabel') }}</span>
                  <el-input
                    v-model="emailForm.fromName"
                    :placeholder="t('opsTools.emailHttp.fromNamePlaceholder')"
                  />
                </label>
              </div>

              <label class="hg-field">
                <span>{{ t('opsTools.emailHttp.toLabel') }}</span>
                <el-input
                  v-model="emailForm.toRaw"
                  :placeholder="t('opsTools.emailHttp.toPlaceholder')"
                  class="hg-mono"
                />
              </label>

              <div class="ops-proto-grid">
                <label class="hg-field">
                  <span>{{ t('opsTools.emailHttp.ccLabel') }}</span>
                  <el-input v-model="emailForm.ccRaw" class="hg-mono" />
                </label>
                <label class="hg-field">
                  <span>{{ t('opsTools.emailHttp.bccLabel') }}</span>
                  <el-input v-model="emailForm.bccRaw" class="hg-mono" />
                </label>
                <label class="hg-field">
                  <span>{{ t('opsTools.emailHttp.replyToLabel') }}</span>
                  <el-input v-model="emailForm.replyTo" class="hg-mono" />
                </label>
              </div>

              <label class="hg-field">
                <span>{{ t('opsTools.emailHttp.subjectLabel') }}</span>
                <el-input
                  v-model="emailForm.subject"
                  :placeholder="t('opsTools.emailHttp.subjectPlaceholder')"
                />
              </label>

              <div class="hg-field">
                <span>{{ t('opsTools.emailHttp.bodyModeLabel') }}</span>
                <el-radio-group v-model="emailBodyMode">
                  <el-radio-button value="text">{{ t('opsTools.emailHttp.modeText') }}</el-radio-button>
                  <el-radio-button value="html">{{ t('opsTools.emailHttp.modeHtml') }}</el-radio-button>
                  <el-radio-button value="both">{{ t('opsTools.emailHttp.modeBoth') }}</el-radio-button>
                </el-radio-group>
              </div>

              <label v-if="emailBodyMode !== 'html'" class="hg-field">
                <span>{{ t('opsTools.emailHttp.bodyTextLabel') }}</span>
                <el-input
                  v-model="emailForm.bodyText"
                  type="textarea"
                  :rows="5"
                  :placeholder="t('opsTools.emailHttp.bodyTextPlaceholder')"
                />
              </label>

              <label v-if="emailBodyMode !== 'text'" class="hg-field">
                <span>{{ t('opsTools.emailHttp.bodyHtmlLabel') }}</span>
                <el-input
                  v-model="emailForm.bodyHtml"
                  type="textarea"
                  :rows="5"
                  :placeholder="t('opsTools.emailHttp.bodyHtmlPlaceholder')"
                  class="hg-mono"
                />
              </label>

              <div class="ops-actions-end">
                <button
                  type="button"
                  class="hg-btn hg-btn-primary"
                  :disabled="emailSubmitting"
                  @click="handleSubmitEmailHttp"
                >
                  <i :class="emailSubmitting ? 'i-mdi-loading hg-spin' : 'i-mdi-send-outline'" aria-hidden="true" />
                  <span>{{ emailSubmitting ? t('opsTools.emailHttp.sending') : t('opsTools.emailHttp.sendBtn') }}</span>
                </button>
              </div>
            </div>

            <!-- Submission Receipt -->
            <div v-if="emailReceipt" class="hg-sub-form">
              <div class="hg-name-main">{{ t('opsTools.emailHttp.receiptTitle') }}</div>
              <div class="ops-receipt-grid">
                <div>
                  <span class="hg-sub-line">{{ t('opsTools.emailHttp.receiptMessageId') }}</span>
                  <div class="hg-mono">{{ emailReceipt.messageId || '—' }}</div>
                </div>
                <div>
                  <span class="hg-sub-line">{{ t('opsTools.emailHttp.receiptEnvelopeId') }}</span>
                  <div class="hg-mono">{{ emailReceipt.envelopeId || '—' }}</div>
                </div>
                <div>
                  <span class="hg-sub-line">{{ t('opsTools.emailHttp.receiptEndpoint') }}</span>
                  <div class="hg-mono">{{ emailReceipt.httpSubmitEndpoint || '—' }}</div>
                </div>
                <div>
                  <span class="hg-sub-line">{{ t('opsTools.emailHttp.receiptTime') }}</span>
                  <div class="hg-mono">{{ formatDate(emailReceipt.submittedAt) }}</div>
                </div>
              </div>
              <div>
                <span class="hg-sub-line">{{ t('opsTools.emailHttp.receiptSuppressed') }}: </span>
                <span v-if="emailReceipt.suppressedRecipients.length === 0" class="hg-text-ok">
                  {{ t('opsTools.emailHttp.noSuppressed') }}
                </span>
                <span v-else class="hg-text-danger hg-mono">
                  {{ emailReceipt.suppressedRecipients.join(', ') }}
                </span>
              </div>
            </div>
          </div>
        </div>
      </template>
    </section>

    <!-- Support Ticket Detail Drawer -->
    <el-drawer
      v-model="detailDrawerOpen"
      :title="ticketDetail
        ? `${t('opsTools.support.drawerTitle')} · ${ticketDetail.ticketNumber || ticketDetail.key}`
        : t('opsTools.support.drawerTitle')"
      direction="rtl"
      size="min(640px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div
        v-loading="detailLoading"
        :element-loading-text="t('pageLoading.loading')"
        :aria-busy="detailLoading"
        class="hg-form"
      >
        <template v-if="ticketDetail">
        <div class="hg-advisor-filters">
          <div class="hg-name-main">{{ ticketDetail.title || ticketDetail.ticketNumber || ticketDetail.key }}</div>
          <div class="hg-row-actions">
            <span class="hg-pill" :class="severityTone(ticketDetail.severity)">{{ ticketDetail.severity }}</span>
            <span class="hg-pill" :class="ticketStateTone(ticketDetail.lifecycleState)">{{ ticketDetail.lifecycleState }}</span>
          </div>
        </div>

        <div class="hg-sub-form">
          <div class="hg-sub-line">{{ t('opsTools.support.descriptionLabel') }}</div>
          <SupportRichText :content="ticketDetail.description" />
        </div>

        <div class="hg-section">
          <div class="hg-name-main">{{ t('opsTools.support.timelineTitle') }}</div>
          <div v-if="ticketDetail.activities.length === 0" class="hg-empty-inline">
            <span>{{ t('opsTools.support.noActivities') }}</span>
          </div>
          <div v-else class="ops-timeline">
            <div
              v-for="(act, idx) in ticketDetail.activities"
              :key="act.id || idx"
              class="hg-sub-form"
              :class="{ 'ops-reply-oracle': (act.activityAuthor || '').toUpperCase() === 'ORACLE' }"
            >
              <div class="hg-advisor-filters">
                <span
                  class="hg-pill"
                  :class="(act.activityAuthor || '').toUpperCase() === 'ORACLE' ? 'ops-pill-oracle' : 'neutral'"
                >
                  {{ act.activityAuthor || act.activityType || 'NOTE' }}
                </span>
                <span class="hg-sub-line hg-mono">{{ formatDate(act.timeCreated) }}</span>
              </div>
              <SupportRichText :content="act.comments" />
            </div>
          </div>
        </div>

        <label class="hg-field">
          <span>{{ t('opsTools.support.replyLabel') }}</span>
          <el-input
            v-model="replyComments"
            type="textarea"
            :rows="4"
            :placeholder="t('opsTools.support.replyPlaceholder')"
          />
        </label>

        <div class="hg-row-actions">
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="replySubmitting"
            @click="submitTicketAction('NOTES')"
          >
            {{ t('opsTools.support.sendReply') }}
          </button>
          <button
            v-if="ticketDetail.lifecycleState !== 'CLOSED'"
            type="button"
            class="hg-btn"
            :disabled="replySubmitting"
            @click="submitTicketAction('CLOSE')"
          >
            {{ t('opsTools.support.closeTicket') }}
          </button>
          <button
            v-else
            type="button"
            class="hg-btn"
            :disabled="replySubmitting"
            @click="submitTicketAction('REOPEN')"
          >
            {{ t('opsTools.support.reopenTicket') }}
          </button>
        </div>
        </template>
      </div>
    </el-drawer>

    <!-- Create Support Ticket Drawer -->
    <el-drawer
      v-model="createTicketOpen"
      :title="t('opsTools.support.createDialogTitle')"
      direction="rtl"
      size="min(580px, 100vw)"
      append-to-body
      destroy-on-close
    >
        <div
          v-loading="categoriesLoading || createTicketSubmitting"
          :element-loading-text="t('pageLoading.loading')"
          :aria-busy="categoriesLoading || createTicketSubmitting"
          class="hg-form"
        >
        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('opsTools.support.problemType') }}</span>
            <el-select
              v-model="ticketForm.problemType"
              class="hg-full-w"
              :disabled="categoriesLoading || createTicketSubmitting"
              @change="handleCreateTicketTypeChange"
            >
              <el-option value="TECH" :label="t('opsTools.support.typeTech')" />
              <el-option value="ACCOUNT" :label="t('opsTools.support.typeAccount')" />
              <el-option value="LIMIT" :label="t('opsTools.support.typeLimit')" />
            </el-select>
          </label>

          <label class="hg-field">
            <span>{{ t('opsTools.support.severityLabel') }}</span>
            <el-select
              v-model="ticketForm.severity"
              class="hg-full-w"
              :disabled="categoriesLoading || createTicketSubmitting"
            >
              <el-option value="LOW" label="LOW" />
              <el-option value="MEDIUM" label="MEDIUM" />
              <el-option value="HIGH" label="HIGH" />
              <el-option value="HIGHEST" label="HIGHEST" />
            </el-select>
          </label>
        </div>

        <div v-if="!categoriesLoading && supportCategories.length === 0" class="hg-alert warn">
          {{ t('opsTools.support.noCategoriesHint') }}
        </div>
        <template v-else-if="supportCategories.length > 0">
          <label class="hg-field">
            <span>{{ t('opsTools.support.categoryLabel') }}</span>
            <el-select
              v-model="ticketForm.categoryKey"
              class="hg-full-w"
              filterable
              :disabled="categoriesLoading || createTicketSubmitting"
              @change="handleCategoryChange"
            >
              <el-option
                v-for="cat in supportCategories"
                :key="cat.key"
                :value="cat.key"
                :label="cat.name"
              />
            </el-select>
          </label>

          <div v-if="activeSubCategories.length > 0 || activeIssueTypes.length > 0" class="hg-field-row">
            <label v-if="activeSubCategories.length > 0" class="hg-field">
              <span>{{ t('opsTools.support.subCategoryLabel') }}</span>
              <el-select
                v-model="ticketForm.subCategoryKey"
                class="hg-full-w"
                filterable
                :disabled="categoriesLoading || createTicketSubmitting"
                @change="handleSubCategoryChange"
              >
                <el-option
                  v-for="sub in activeSubCategories"
                  :key="sub.key"
                  :value="sub.key"
                  :label="sub.name"
                />
              </el-select>
            </label>

            <label v-if="activeIssueTypes.length > 0" class="hg-field">
              <span>{{ t('opsTools.support.issueTypeLabel') }}</span>
              <el-select
                v-model="ticketForm.issueTypeKey"
                class="hg-full-w"
                filterable
                :disabled="categoriesLoading || createTicketSubmitting"
              >
                <el-option
                  v-for="iss in activeIssueTypes"
                  :key="iss.key"
                  :value="iss.key"
                  :label="iss.name"
                />
              </el-select>
            </label>
          </div>
        </template>

        <label class="hg-field">
          <span>{{ t('opsTools.support.titleLabel') }}</span>
          <el-input
            v-model="ticketForm.title"
            :disabled="categoriesLoading || createTicketSubmitting"
            :placeholder="t('opsTools.support.titlePlaceholder')"
          />
          <small v-if="createTicketTouched && !ticketForm.title.trim()" class="hg-field-err">
            {{ t('opsTools.support.requiredField') }}
          </small>
        </label>

        <label class="hg-field">
          <span>{{ t('opsTools.support.descLabel') }}</span>
          <el-input
            v-model="ticketForm.description"
            type="textarea"
            :rows="5"
            :disabled="categoriesLoading || createTicketSubmitting"
            :placeholder="t('opsTools.support.descPlaceholder')"
          />
          <small v-if="createTicketTouched && !ticketForm.description.trim()" class="hg-field-err">
            {{ t('opsTools.support.requiredField') }}
          </small>
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="createTicketOpen = false">
            {{ t('opsTools.support.cancel') }}
          </button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="categoriesLoading || createTicketSubmitting"
            @click="submitCreateTicket"
          >
            {{ t('opsTools.support.submitCreate') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Save Network Path Test Drawer -->
    <el-drawer
      v-model="saveTestOpen"
      :title="t('opsTools.networkPath.saveDialogTitle')"
      direction="rtl"
      size="min(460px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('opsTools.networkPath.testNameLabel') }}</span>
          <el-input
            v-model="saveTestName"
            :placeholder="t('opsTools.networkPath.testNamePlaceholder')"
          />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="saveTestOpen = false">
            {{ t('opsTools.support.cancel') }}
          </button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="saveTestSubmitting"
            @click="submitSaveTest"
          >
            {{ t('opsTools.networkPath.saveTestBtn') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Create Resource Schedule Drawer -->
    <el-drawer
      v-model="createScheduleOpen"
      :title="t('opsTools.scheduler.dialogTitle')"
      direction="rtl"
      size="min(600px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('opsTools.scheduler.nameLabel') }}</span>
          <el-input
            v-model="scheduleForm.displayName"
            :placeholder="t('opsTools.scheduler.namePlaceholder')"
          />
          <small v-if="createScheduleTouched && !scheduleForm.displayName.trim()" class="hg-field-err">
            {{ t('opsTools.support.requiredField') }}
          </small>
        </label>

        <label class="hg-field">
          <span>{{ t('opsTools.scheduler.descLabel') }}</span>
          <el-input v-model="scheduleForm.description" />
        </label>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('opsTools.scheduler.actionLabel') }}</span>
            <el-select v-model="scheduleForm.action" class="hg-full-w">
              <el-option value="STOP_RESOURCE" :label="t('opsTools.scheduler.actionStop')" />
              <el-option value="START_RESOURCE" :label="t('opsTools.scheduler.actionStart')" />
              <el-option value="BACKUP_RESOURCE" :label="t('opsTools.scheduler.actionBackup')" />
            </el-select>
          </label>

          <label class="hg-field">
            <span>{{ t('opsTools.scheduler.tzLabel') }}</span>
            <el-select v-model="scheduleForm.localTimeZone" class="hg-full-w" filterable allow-create>
              <el-option v-for="tz in timeZoneOptions" :key="tz" :value="tz" :label="tz" />
            </el-select>
          </label>
        </div>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('opsTools.scheduler.recurrenceTypeLabel') }}</span>
            <el-select v-model="scheduleForm.recurrenceType" class="hg-full-w">
              <el-option value="CRON" label="CRON (5-field)" />
              <el-option value="ICAL" label="iCal RRULE" />
            </el-select>
          </label>

          <label class="hg-field">
            <span>
              {{ scheduleForm.recurrenceType === 'ICAL' ? t('opsTools.scheduler.icalLabel') : t('opsTools.scheduler.cronLabel') }}
            </span>
            <el-input v-model="scheduleForm.recurrenceDetails" class="hg-mono" />
          </label>
        </div>

        <div class="hg-presets">
          <span class="hg-sub-line">{{ t('opsTools.scheduler.cronPresets') }}:</span>
          <button type="button" class="hg-preset-btn" @click="applyCronPreset('0 0 * * *', 'STOP_RESOURCE')">
            {{ t('opsTools.scheduler.presetNightStop') }} (0 0 * * *)
          </button>
          <button type="button" class="hg-preset-btn" @click="applyCronPreset('30 8 * * 1-5', 'START_RESOURCE')">
            {{ t('opsTools.scheduler.presetMorningStart') }} (30 8 * * 1-5)
          </button>
          <button type="button" class="hg-preset-btn" @click="applyCronPreset('0 1 * * 6', 'STOP_RESOURCE')">
            {{ t('opsTools.scheduler.presetWeekendStop') }} (0 1 * * 6)
          </button>
        </div>

        <label class="hg-field">
          <span>{{ t('opsTools.scheduler.targetInstancesLabel') }}</span>
          <el-select
            v-model="scheduleForm.selectedInstanceIds"
            class="hg-full-w"
            multiple
            filterable
            :placeholder="t('opsTools.scheduler.targetInstancesPlaceholder')"
          >
            <el-option
              v-for="inst in schedulerOverview?.candidateInstances || []"
              :key="inst.id"
              :value="inst.id"
              :label="`${inst.displayName} (${inst.shape} · ${inst.lifecycleState})`"
            />
          </el-select>
        </label>

        <label class="hg-field">
          <span>{{ t('opsTools.scheduler.manualOcidsLabel') }}</span>
          <el-input
            v-model="scheduleForm.manualOcids"
            type="textarea"
            :rows="2"
            :placeholder="t('opsTools.scheduler.manualOcidsPlaceholder')"
            class="hg-mono"
          />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="createScheduleOpen = false">
            {{ t('opsTools.support.cancel') }}
          </button>
          <button
            type="button"
            class="hg-btn hg-btn-primary"
            :disabled="createScheduleSubmitting"
            @click="submitCreateSchedule"
          >
            {{ t('opsTools.scheduler.submitCreate') }}
          </button>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss" src="./health-guard.scss" />

<style scoped lang="scss">
.ops-sr-only {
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

.ops-kpi-sm {
  font-size: var(--font-size-section);
}

.ops-two-col {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: var(--space-m);
}

.ops-proto-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.ops-receipt-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px 16px;
}

@media (max-width: 820px) {
  .ops-two-col,
  .ops-proto-grid,
  .ops-receipt-grid {
    grid-template-columns: 1fr;
  }
}

.ops-alert-ok {
  color: var(--status-ok);
  background: var(--status-ok-bg);
  border-color: color-mix(in srgb, var(--status-ok) 35%, transparent);
}

.ops-info-bar {
  flex: 1 1 360px;
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
}

.ops-block-list {
  margin-top: 8px;
}

.ops-pre-wrap {
  white-space: pre-wrap;
  word-break: break-word;
  color: var(--text-primary);
}

.ops-timeline {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.ops-reply-oracle {
  background: color-mix(in srgb, var(--status-info) 5%, var(--bg-card-subtle));
}

.ops-pill-oracle {
  color: var(--status-info);
  background: var(--status-info-bg);
}

.ops-actions-end {
  display: flex;
  justify-content: flex-end;
}

.ops-support-table .ops-col-nowrap {
  white-space: nowrap;
  width: 1%;
}

.ops-support-table .ops-col-title {
  width: 100%;
  max-width: 0;
}

.ops-support-table .ops-title-ellipsis {
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  word-break: normal;
}

@container (width < 640px) {
  .ops-support-table .ops-col-nowrap {
    width: auto;
  }

  .ops-support-table .ops-col-title {
    width: auto;
    max-width: none;
  }
}
</style>
