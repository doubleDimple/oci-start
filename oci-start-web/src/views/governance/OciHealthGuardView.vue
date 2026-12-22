<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  auditOciResources,
  createOciBudget,
  createOciBudgetAlertRule,
  deleteOciBudget,
  deleteOciBudgetAlertRule,
  getOciAdvisorOverview,
  getOciBudgetOverview,
  listHealthGuardTenants,
  listOciAdvisorActions,
  listOciResourceTypes,
  listTenantRegionOptions,
  queryOciResources,
  updateOciAdvisorActionStatus,
  updateOciAdvisorRecommendationStatus,
  updateOciBudget,
  type HealthGuardTenantOption,
  type OciAdvisorOverview,
  type OciAdvisorRecommendationItem,
  type OciAdvisorResourceActionItem,
  type OciBudgetAlertRuleItem,
  type OciBudgetItem,
  type OciBudgetOverview,
  type OciIdleFindingItem,
  type OciResourceAuditResult,
  type OciSearchedResourceItem,
} from '@/api/ociHealthGuard'
import { isRedwoodSkin } from '@/composables/useUiSkin'
import { accountDisplayName, useRedwoodScopeStore } from '@/skins/oci-redwood/stores/useRedwoodScope'
import GovernanceHintButton from './components/GovernanceHintButton.vue'

type TabKey = 'budgets' | 'resources' | 'advisor'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()

const activeTab = ref<TabKey>('budgets')
const tabKeys: TabKey[] = ['budgets', 'resources', 'advisor']

// Tenant selection (Redwood follows topbar scope; Default skin uses toolbar selector)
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

// ---- Budgets state ----
const budgetLoading = ref(false)
const budgetError = ref('')
const budgetOverview = ref<OciBudgetOverview | null>(null)
const budgetDialogOpen = ref(false)
const budgetDialogMode = ref<'create' | 'edit'>('create')
const budgetSubmitting = ref(false)
const budgetFormTouched = ref(false)
const editingBudgetId = ref('')
const OCI_BUDGET_NAME_RE = /^[a-zA-Z0-9._-]{1,100}$/
const budgetForm = ref({
  displayName: 'Monthly-Cost-Budget',
  amount: 5,
  startOffset: 1 as number | null,
  description: '',
  createInitialAlert: true,
  alertType: 'ACTUAL',
  thresholdType: 'PERCENTAGE',
  alertThreshold: 80,
  alertRecipients: '',
  alertMessage: '',
})

const ruleDialogOpen = ref(false)
const ruleSubmitting = ref(false)
const ruleFormTouched = ref(false)
const ruleTargetBudget = ref<OciBudgetItem | null>(null)
const ruleForm = ref({
  displayName: '',
  alertType: 'ACTUAL',
  thresholdType: 'PERCENTAGE',
  threshold: 80,
  recipients: '',
  message: '',
})

// ---- Resource Search & Audit state ----
const auditLoading = ref(false)
const auditError = ref('')
const auditResult = ref<OciResourceAuditResult | null>(null)
const resourceTypes = ref<string[]>([])
const searchMode = ref<'STRUCTURED' | 'FREETEXT' | 'CUSTOM'>('STRUCTURED')
const searchType = ref('ALL')
const searchState = ref('ACTIVE_ONLY')
const searchKeyword = ref('')
const customQuery = ref("query all resources where lifeCycleState != 'TERMINATED' && lifeCycleState != 'DELETED'")
const searchLoading = ref(false)
const searchError = ref('')
const searchExecutedQuery = ref('')
const searchItems = ref<OciSearchedResourceItem[]>([])
const searchNextPage = ref<string | null>(null)
const searchHasRun = ref(false)

// ---- Cloud Advisor state ----
const advisorLoading = ref(false)
const advisorError = ref('')
const advisorOverview = ref<OciAdvisorOverview | null>(null)
const advisorStatusFilter = ref('ALL')
const advisorCategoryFilter = ref('ALL')
const advisorMutatingId = ref('')

const actionsDrawerOpen = ref(false)
const actionsLoading = ref(false)
const activeRecommendation = ref<OciAdvisorRecommendationItem | null>(null)
const actionItems = ref<OciAdvisorResourceActionItem[]>([])

let disposed = false
let budgetSeq = 0
let auditSeq = 0
let advisorSeq = 0
let searchSeq = 0

const tabList = computed(() => [
  { key: 'budgets' as TabKey, label: t('healthGuard.tabs.budgets'), icon: 'i-mdi-wallet-outline' },
  { key: 'resources' as TabKey, label: t('healthGuard.tabs.resources'), icon: 'i-mdi-magnify-scan' },
  { key: 'advisor' as TabKey, label: t('healthGuard.tabs.advisor'), icon: 'i-mdi-lightbulb-on-outline' },
])

const filteredRecommendations = computed(() => {
  const list = advisorOverview.value?.recommendations || []
  if (advisorCategoryFilter.value === 'ALL') return list
  return list.filter(item => item.categoryId === advisorCategoryFilter.value)
})

const mergedResourceTypes = computed(() => {
  const set = new Set<string>(resourceTypes.value)
  for (const tc of auditResult.value?.typeCounts || []) {
    if (tc.resourceType) set.add(tc.resourceType)
  }
  return Array.from(set).sort((a, b) => a.localeCompare(b))
})

const budgetNameError = computed(() => {
  if (!budgetFormTouched.value) return ''
  const trimmed = budgetForm.value.displayName.trim()
  if (!trimmed) return t('healthGuard.budgets.validateName')
  if (!OCI_BUDGET_NAME_RE.test(trimmed)) return t('healthGuard.budgets.validateNameFormat')
  return ''
})
const budgetNameInvalid = computed(() => Boolean(budgetNameError.value))
const budgetAmountInvalid = computed(() => budgetFormTouched.value && !(Number(budgetForm.value.amount) > 0))
const budgetEmailInvalid = computed(() => {
  if (!budgetFormTouched.value || budgetDialogMode.value !== 'create' || !budgetForm.value.createInitialAlert) return false
  return !budgetForm.value.alertRecipients.trim()
})
const ruleNameInvalid = computed(() => {
  if (!ruleFormTouched.value) return false
  const trimmed = ruleForm.value.displayName.trim()
  return Boolean(trimmed) && !OCI_BUDGET_NAME_RE.test(trimmed)
})
const ruleRecipientsInvalid = computed(() => ruleFormTouched.value && !ruleForm.value.recipients.trim())

function formatUsd(value: number | null | undefined): string {
  if (value == null || !Number.isFinite(value)) return '—'
  return new Intl.NumberFormat(locale.value, {
    style: 'currency',
    currency: 'USD',
    minimumFractionDigits: 2,
    maximumFractionDigits: 2,
  }).format(value)
}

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

async function copyText(value: string | null | undefined) {
  if (!value) return
  try {
    await navigator.clipboard.writeText(value)
    ElMessage.success(t('healthGuard.copied'))
  } catch {
    ElMessage.error(t('healthGuard.copyFailed'))
  }
}

function selectTab(key: TabKey) {
  activeTab.value = key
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
  const target = document.getElementById(`hg-tab-${tabKeys[nextIdx]}`)
  target?.focus()
}

// ---- Tenant Loading for Default Skin ----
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
    // Silent fallback; Redwood topbar or URL query can still supply tenantId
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

// ---- Data Loaders ----
async function loadBudgets() {
  const tid = effectiveTenantId.value
  if (!tid) {
    budgetOverview.value = null
    return
  }
  const current = ++budgetSeq
  budgetLoading.value = true
  budgetError.value = ''
  try {
    const data = await getOciBudgetOverview(tid)
    if (disposed || current !== budgetSeq) return
    budgetOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== budgetSeq) return
    budgetError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === budgetSeq) budgetLoading.value = false
  }
}

async function loadResourceAudit() {
  const tid = effectiveTenantId.value
  if (!tid) {
    auditResult.value = null
    return
  }
  const current = ++auditSeq
  auditLoading.value = true
  auditError.value = ''
  try {
    const [audit, types] = await Promise.all([
      auditOciResources(tid),
      listOciResourceTypes(tid).catch(() => [] as string[]),
    ])
    if (disposed || current !== auditSeq) return
    auditResult.value = audit
    if (types.length > 0) resourceTypes.value = types
  } catch (err: unknown) {
    if (disposed || current !== auditSeq) return
    auditError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === auditSeq) auditLoading.value = false
  }
}

async function runResourceSearch(append = false) {
  const tid = effectiveTenantId.value
  if (!tid) return
  const current = ++searchSeq
  searchLoading.value = true
  searchError.value = ''
  try {
    const res = await queryOciResources({
      tenantId: tid,
      mode: searchMode.value === 'FREETEXT' ? 'FREETEXT' : 'STRUCTURED',
      resourceType: searchMode.value === 'STRUCTURED' ? searchType.value : undefined,
      lifecycleState: searchMode.value === 'STRUCTURED' ? searchState.value : undefined,
      keyword: searchMode.value === 'CUSTOM' ? undefined : searchKeyword.value.trim() || undefined,
      customQuery: searchMode.value === 'CUSTOM' ? customQuery.value.trim() : undefined,
      limit: 50,
      page: append ? (searchNextPage.value || undefined) : undefined,
    })
    if (disposed || current !== searchSeq) return
    searchHasRun.value = true
    searchExecutedQuery.value = res.query
    searchNextPage.value = res.nextPage
    searchItems.value = append ? [...searchItems.value, ...res.items] : res.items
  } catch (err: unknown) {
    if (disposed || current !== searchSeq) return
    searchError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === searchSeq) searchLoading.value = false
  }
}

function quickFilterByResourceType(type: string) {
  searchMode.value = 'STRUCTURED'
  searchType.value = type
  searchState.value = 'ACTIVE_ONLY'
  searchKeyword.value = ''
  void runResourceSearch(false)
}

async function loadAdvisor() {
  const tid = effectiveTenantId.value
  if (!tid) {
    advisorOverview.value = null
    return
  }
  const current = ++advisorSeq
  advisorLoading.value = true
  advisorError.value = ''
  try {
    const data = await getOciAdvisorOverview(tid, advisorStatusFilter.value)
    if (disposed || current !== advisorSeq) return
    advisorOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== advisorSeq) return
    advisorError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === advisorSeq) advisorLoading.value = false
  }
}

async function loadTabData(tab: TabKey) {
  if (!effectiveTenantId.value) return
  if (tab === 'budgets') await loadBudgets()
  else if (tab === 'resources') await loadResourceAudit()
  else if (tab === 'advisor') await loadAdvisor()
}

function handleRefreshActive() {
  void loadTabData(activeTab.value)
}

// ---- Budget Mutations ----
function openCreateBudgetDialog() {
  budgetDialogMode.value = 'create'
  editingBudgetId.value = ''
  budgetFormTouched.value = false
  budgetForm.value = {
    displayName: 'Monthly-Cost-Budget',
    amount: 5,
    startOffset: 1,
    description: '',
    createInitialAlert: true,
    alertType: 'ACTUAL',
    thresholdType: 'PERCENTAGE',
    alertThreshold: 80,
    alertRecipients: '',
    alertMessage: '',
  }
  budgetDialogOpen.value = true
}

function openEditBudgetDialog(item: OciBudgetItem) {
  budgetDialogMode.value = 'edit'
  editingBudgetId.value = item.id
  budgetFormTouched.value = false
  budgetForm.value = {
    displayName: item.displayName,
    amount: item.amount,
    startOffset: item.budgetProcessingPeriodStartOffset ?? 1,
    description: item.description || '',
    createInitialAlert: false,
    alertType: 'ACTUAL',
    thresholdType: 'PERCENTAGE',
    alertThreshold: 80,
    alertRecipients: '',
    alertMessage: '',
  }
  budgetDialogOpen.value = true
}

function applyBudgetPreset(val: number) {
  budgetForm.value.amount = val
}

async function submitBudgetDialog() {
  const tid = effectiveTenantId.value
  if (!tid) return
  budgetFormTouched.value = true
  const trimmedName = budgetForm.value.displayName.trim()
  if (!trimmedName) {
    ElMessage.warning(t('healthGuard.budgets.validateName'))
    return
  }
  if (!OCI_BUDGET_NAME_RE.test(trimmedName)) {
    ElMessage.warning(t('healthGuard.budgets.validateNameFormat'))
    return
  }
  if (!(Number(budgetForm.value.amount) > 0)) {
    ElMessage.warning(t('healthGuard.budgets.validateAmount'))
    return
  }
  if (budgetDialogMode.value === 'create' && budgetForm.value.createInitialAlert) {
    if (!(Number(budgetForm.value.alertThreshold) > 0)) {
      ElMessage.warning(t('healthGuard.budgets.validateThreshold'))
      return
    }
    if (!budgetForm.value.alertRecipients.trim()) {
      ElMessage.warning(t('healthGuard.budgets.validateRecipients'))
      return
    }
  }

  budgetSubmitting.value = true
  try {
    if (budgetDialogMode.value === 'create') {
      const res = await createOciBudget({
        tenantId: tid,
        displayName: trimmedName,
        description: budgetForm.value.description.trim() || undefined,
        amount: Number(budgetForm.value.amount),
        budgetProcessingPeriodStartOffset: budgetForm.value.startOffset || undefined,
        ...(budgetForm.value.createInitialAlert
          ? {
              alertType: budgetForm.value.alertType,
              thresholdType: budgetForm.value.thresholdType,
              alertThreshold: Number(budgetForm.value.alertThreshold),
              alertRecipients: budgetForm.value.alertRecipients.trim(),
              alertMessage: budgetForm.value.alertMessage.trim() || undefined,
            }
          : {}),
      })
      if (res.alertRuleWarning) {
        ElMessage.warning(res.alertRuleWarning)
      } else {
        ElMessage.success(t('healthGuard.budgets.createdMsg'))
      }
    } else {
      await updateOciBudget({
        tenantId: tid,
        budgetId: editingBudgetId.value,
        displayName: trimmedName,
        description: budgetForm.value.description.trim(),
        amount: Number(budgetForm.value.amount),
        budgetProcessingPeriodStartOffset: budgetForm.value.startOffset || undefined,
      })
      ElMessage.success(t('healthGuard.budgets.updatedMsg'))
    }
    budgetDialogOpen.value = false
    void loadBudgets()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    budgetSubmitting.value = false
  }
}

async function handleDeleteBudget(item: OciBudgetItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('healthGuard.budgets.deleteBudgetConfirm', { name: item.displayName }),
      t('healthGuard.budgets.deleteBudgetTitle'),
      { type: 'warning', confirmButtonText: t('healthGuard.delete'), cancelButtonText: t('healthGuard.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciBudget({ tenantId: tid, budgetId: item.id })
    ElMessage.success(t('healthGuard.budgets.deletedMsg'))
    void loadBudgets()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

function openCreateRuleDialog(budget: OciBudgetItem) {
  ruleTargetBudget.value = budget
  ruleFormTouched.value = false
  ruleForm.value = {
    displayName: '',
    alertType: 'ACTUAL',
    thresholdType: 'PERCENTAGE',
    threshold: 80,
    recipients: '',
    message: '',
  }
  ruleDialogOpen.value = true
}

async function submitRuleDialog() {
  const tid = effectiveTenantId.value
  if (!tid || !ruleTargetBudget.value) return
  ruleFormTouched.value = true
  const trimmedRuleName = ruleForm.value.displayName.trim()
  if (trimmedRuleName && !OCI_BUDGET_NAME_RE.test(trimmedRuleName)) {
    ElMessage.warning(t('healthGuard.budgets.validateNameFormat'))
    return
  }
  if (!(Number(ruleForm.value.threshold) > 0)) {
    ElMessage.warning(t('healthGuard.budgets.validateThreshold'))
    return
  }
  if (!ruleForm.value.recipients.trim()) {
    ElMessage.warning(t('healthGuard.budgets.validateRecipients'))
    return
  }
  ruleSubmitting.value = true
  try {
    await createOciBudgetAlertRule({
      tenantId: tid,
      budgetId: ruleTargetBudget.value.id,
      displayName: trimmedRuleName || undefined,
      alertType: ruleForm.value.alertType,
      thresholdType: ruleForm.value.thresholdType,
      threshold: Number(ruleForm.value.threshold),
      recipients: ruleForm.value.recipients.trim(),
      message: ruleForm.value.message.trim() || undefined,
    })
    ElMessage.success(t('healthGuard.budgets.ruleCreatedMsg'))
    ruleDialogOpen.value = false
    void loadBudgets()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    ruleSubmitting.value = false
  }
}

async function handleDeleteRule(budget: OciBudgetItem, rule: OciBudgetAlertRuleItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('healthGuard.budgets.deleteRuleConfirm', { name: rule.displayName }),
      t('healthGuard.budgets.deleteRuleTitle'),
      { type: 'warning', confirmButtonText: t('healthGuard.delete'), cancelButtonText: t('healthGuard.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciBudgetAlertRule({ tenantId: tid, budgetId: budget.id, alertRuleId: rule.id })
    ElMessage.success(t('healthGuard.budgets.ruleDeletedMsg'))
    void loadBudgets()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

// ---- Cloud Advisor Actions ----
async function openRecommendationActions(rec: OciAdvisorRecommendationItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  activeRecommendation.value = rec
  actionItems.value = []
  actionsDrawerOpen.value = true
  actionsLoading.value = true
  try {
    const res = await listOciAdvisorActions(tid, rec.id, advisorStatusFilter.value)
    if (!disposed) actionItems.value = res.actions || []
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    if (!disposed) actionsLoading.value = false
  }
}

async function handleRecStatusChange(
  rec: OciAdvisorRecommendationItem,
  status: 'PENDING' | 'DISMISSED' | 'POSTPONED',
  postponeDays?: number,
) {
  const tid = effectiveTenantId.value
  if (!tid) return
  advisorMutatingId.value = rec.id
  try {
    await updateOciAdvisorRecommendationStatus({
      tenantId: tid,
      recommendationId: rec.id,
      status,
      postponeDays,
    })
    ElMessage.success(t('healthGuard.advisor.statusUpdated'))
    void loadAdvisor()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    advisorMutatingId.value = ''
  }
}

async function handleActionStatusChange(
  action: OciAdvisorResourceActionItem,
  status: 'PENDING' | 'DISMISSED' | 'POSTPONED',
  postponeDays?: number,
) {
  const tid = effectiveTenantId.value
  if (!tid) return
  advisorMutatingId.value = action.id
  try {
    await updateOciAdvisorActionStatus({
      tenantId: tid,
      resourceActionId: action.id,
      status,
      postponeDays,
    })
    ElMessage.success(t('healthGuard.advisor.actionStatusUpdated'))
    if (activeRecommendation.value) {
      await openRecommendationActions(activeRecommendation.value)
    }
    void loadAdvisor()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    advisorMutatingId.value = ''
  }
}

function budgetStatusLabel(status: string): string {
  if (status === 'EXCEEDED') return t('healthGuard.budgets.statusExceeded')
  if (status === 'WARNING') return t('healthGuard.budgets.statusWarning')
  return t('healthGuard.budgets.statusHealthy')
}

function budgetStatusTone(status: string): string {
  if (status === 'EXCEEDED') return 'danger'
  if (status === 'WARNING') return 'warn'
  return 'ok'
}

function findingCategoryLabel(cat: string): string {
  if (cat === 'UNATTACHED_BLOCK_VOLUME') return t('healthGuard.resources.catBlockVol')
  if (cat === 'UNATTACHED_BOOT_VOLUME') return t('healthGuard.resources.catBootVol')
  if (cat === 'UNASSIGNED_RESERVED_IP') return t('healthGuard.resources.catReservedIp')
  if (cat === 'STOPPED_INSTANCE') return t('healthGuard.resources.catStoppedInst')
  return cat
}

function findingSeverityLabel(sev: string): string {
  if (sev === 'HIGH') return t('healthGuard.resources.sevHigh')
  if (sev === 'MEDIUM') return t('healthGuard.resources.sevMedium')
  return t('healthGuard.resources.sevLow')
}

function findingSeverityTone(sev: string): string {
  if (sev === 'HIGH') return 'danger'
  if (sev === 'MEDIUM') return 'warn'
  return 'neutral'
}

function importanceLabel(imp: string): string {
  const key = (imp || '').toUpperCase()
  if (key === 'CRITICAL') return t('healthGuard.advisor.impCritical')
  if (key === 'HIGH') return t('healthGuard.advisor.impHigh')
  if (key === 'MODERATE') return t('healthGuard.advisor.impModerate')
  if (key === 'MINOR') return t('healthGuard.advisor.impMinor')
  return t('healthGuard.advisor.impLow')
}

function importanceTone(imp: string): string {
  const key = (imp || '').toUpperCase()
  if (key === 'CRITICAL' || key === 'HIGH') return 'danger'
  if (key === 'MODERATE') return 'warn'
  return 'neutral'
}

function advisorStatusLabel(status: string): string {
  const key = (status || '').toUpperCase()
  if (key === 'PENDING') return t('healthGuard.advisor.statusPending')
  if (key === 'POSTPONED') return t('healthGuard.advisor.statusPostponed')
  if (key === 'DISMISSED') return t('healthGuard.advisor.statusDismissed')
  if (key === 'IMPLEMENTED') return t('healthGuard.advisor.statusImplemented')
  return status
}

function selectAdvisorCategory(catId: string) {
  advisorCategoryFilter.value = advisorCategoryFilter.value === catId ? 'ALL' : catId
}

function handleAdvisorStatusFilterChange() {
  void loadAdvisor()
}

function progressWidth(pct: number): string {
  const safe = Number.isFinite(pct) ? Math.max(0, Math.min(100, pct)) : 0
  return `${safe}%`
}

watch(effectiveTenantId, next => {
  budgetOverview.value = null
  auditResult.value = null
  advisorOverview.value = null
  searchItems.value = []
  searchHasRun.value = false
  searchNextPage.value = null
  advisorCategoryFilter.value = 'ALL'
  if (next) {
    void loadTabData(activeTab.value)
  }
}, { immediate: true })

onMounted(() => {
  void initTenantOptions()
})

onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <div class="hg-page">
    <!-- Unified Card Shell -->
    <section class="hg-shell-card">
      <!-- Compact Toolbar + Semantic Tabs -->
      <div class="hg-toolbar">
        <div
          class="hg-tablist"
          role="tablist"
          :aria-label="t('healthGuard.tabsAria')"
        >
          <button
            v-for="(tab, idx) in tabList"
            :id="`hg-tab-${tab.key}`"
            :key="tab.key"
            type="button"
            role="tab"
            class="hg-tab"
            :aria-selected="activeTab === tab.key"
            :tabindex="activeTab === tab.key ? 0 : -1"
            @click="selectTab(tab.key)"
            @keydown="handleTabKeydown($event, idx)"
          >
            <i :class="tab.icon" aria-hidden="true" />
            <span>{{ tab.label }}</span>
          </button>
        </div>

        <div class="hg-toolbar-right">
          <template v-if="!isRedwoodSkin">
            <el-select
              :model-value="selectedParentId"
              :placeholder="t('healthGuard.selectTenant')"
              :loading="tenantsLoading"
              filterable
              class="hg-tenant-select"
              @update:model-value="handleParentTenantChange"
            >
              <el-option
                v-for="item in parentTenants"
                :key="item.id"
                :label="item.label"
                :value="item.id"
              />
            </el-select>
            <el-select
              v-if="regionOptions.length > 1"
              :model-value="selectedLocalTenantId"
              :placeholder="t('healthGuard.selectRegion')"
              class="hg-region-select"
              @update:model-value="handleRegionTenantChange"
            >
              <el-option
                v-for="r in regionOptions"
                :key="r.id"
                :label="r.region || r.label"
                :value="r.id"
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
            :disabled="!effectiveTenantId || budgetLoading || auditLoading || advisorLoading"
            @click="handleRefreshActive"
          >
            <i
              class="i-mdi-refresh"
              :class="{ 'hg-spin': budgetLoading || auditLoading || advisorLoading }"
              aria-hidden="true"
            />
            <span>{{ t('healthGuard.refresh') }}</span>
          </button>

          <template v-if="activeTab === 'budgets'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateBudgetDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('healthGuard.budgets.createBtn') }}</span>
            </button>
            <GovernanceHintButton
              :text="t('healthGuard.budgets.antiLinkWarn')"
              variant="warn"
            />
          </template>
        </div>
      </div>

      <!-- Empty Tenant Guard -->
      <div v-if="!effectiveTenantId" class="hg-empty-block">
        <i class="i-mdi-shield-check-outline hg-empty-ic" aria-hidden="true" />
        <p>{{ t('healthGuard.noTenantHint') }}</p>
      </div>

      <template v-else>
        <!-- ==================== TAB 1: BUDGETS ==================== -->
        <div
          v-show="activeTab === 'budgets'"
          role="tabpanel"
          aria-labelledby="hg-tab-budgets"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="budgetError" class="hg-alert danger">{{ budgetError }}</div>
            <div v-if="budgetOverview?.warnings?.length" class="hg-alert warn">
              <strong>{{ t('healthGuard.partialWarningTitle') }}</strong>
              <ul>
                <li v-for="(w, i) in budgetOverview.warnings" :key="i">{{ w }}</li>
              </ul>
            </div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.budgets.protectionLabel') }}</div>
                <div class="hg-kpi-value">
                  <span
                    class="hg-pill"
                    :class="budgetOverview?.summary.protected ? 'ok' : 'danger'"
                  >
                    {{ budgetOverview
                      ? (budgetOverview.summary.protected ? t('healthGuard.budgets.protectedOn') : t('healthGuard.budgets.protectedOff'))
                      : '—' }}
                  </span>
                </div>
                <div class="hg-kpi-sub">
                  {{ budgetOverview
                    ? (budgetOverview.summary.protected
                      ? t('healthGuard.budgets.protectedHintOn', { budgets: budgetOverview.summary.activeBudgets, rules: budgetOverview.summary.alertRuleCount })
                      : t('healthGuard.budgets.protectedHintOff'))
                    : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.budgets.totalAmount') }}</div>
                <div class="hg-kpi-value hg-mono">
                  {{ budgetOverview ? formatUsd(budgetOverview.summary.totalBudgetAmount) : '—' }}
                </div>
                <div class="hg-kpi-sub">
                  {{ budgetOverview?.homeRegion ? t('healthGuard.homeRegionTag', { region: budgetOverview.homeRegion }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.budgets.actualSpend') }}</div>
                <div class="hg-kpi-value hg-mono">
                  {{ budgetOverview ? formatUsd(budgetOverview.summary.totalActualSpend) : '—' }}
                </div>
                <div class="hg-kpi-sub">
                  {{ t('healthGuard.budgets.forecastSpend') }}: {{ budgetOverview ? formatUsd(budgetOverview.summary.totalForecastedSpend) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.budgets.riskCount') }}</div>
                <div
                  class="hg-kpi-value hg-mono"
                  :class="{ 'hg-text-danger': (budgetOverview?.summary.exceededCount || 0) > 0 }"
                >
                  {{ budgetOverview ? `${budgetOverview.summary.exceededCount} / ${budgetOverview.summary.warningCount}` : '—' }}
                </div>
                <div class="hg-kpi-sub">
                  {{ t('healthGuard.budgets.statusExceeded') }} / {{ t('healthGuard.budgets.statusWarning') }}
                </div>
              </article>
            </div>

            <div v-if="budgetLoading && !budgetOverview" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div v-else-if="budgetOverview && budgetOverview.budgets.length === 0" class="hg-empty-block">
              <i class="i-mdi-wallet-plus-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('healthGuard.budgets.emptyTitle') }}</strong>
              <p>{{ t('healthGuard.budgets.emptyDesc') }}</p>
            </div>

            <div
              v-else-if="budgetOverview"
              class="hg-table-wrap"
              tabindex="0"
              role="region"
              :aria-label="t('healthGuard.budgets.tableAria')"
            >
              <table class="hg-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('healthGuard.budgets.colName') }}</th>
                    <th scope="col">{{ t('healthGuard.budgets.colAmount') }}</th>
                    <th scope="col">{{ t('healthGuard.budgets.colActual') }}</th>
                    <th scope="col">{{ t('healthGuard.budgets.colForecast') }}</th>
                    <th scope="col">{{ t('healthGuard.budgets.colStatus') }}</th>
                    <th scope="col">{{ t('healthGuard.budgets.colRules') }}</th>
                    <th scope="col">{{ t('healthGuard.actions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="b in budgetOverview.budgets" :key="b.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ b.displayName }}</div>
                      <div class="hg-sub-line">
                        <span>{{ b.targetType }} · {{ b.resetPeriod }}</span>
                        <span v-if="b.description"> · {{ b.description }}</span>
                      </div>
                    </th>
                    <td :data-label="t('healthGuard.budgets.colAmount')" class="hg-mono">
                      {{ formatUsd(b.amount) }}
                    </td>
                    <td :data-label="t('healthGuard.budgets.colActual')">
                      <div class="hg-spend-cell">
                        <span class="hg-mono">{{ formatUsd(b.actualSpend) }} ({{ b.usagePercent }}%)</span>
                        <div class="hg-bar-track">
                          <div
                            class="hg-bar-fill"
                            :class="budgetStatusTone(b.status)"
                            :style="{ width: progressWidth(b.usagePercent) }"
                          />
                        </div>
                      </div>
                    </td>
                    <td :data-label="t('healthGuard.budgets.colForecast')" class="hg-mono">
                      {{ formatUsd(b.forecastedSpend) }} ({{ b.forecastPercent }}%)
                    </td>
                    <td :data-label="t('healthGuard.budgets.colStatus')">
                      <span class="hg-pill" :class="budgetStatusTone(b.status)">
                        {{ budgetStatusLabel(b.status) }}
                      </span>
                    </td>
                    <td :data-label="t('healthGuard.budgets.colRules')">
                      <div v-if="b.alertRules.length === 0" class="hg-sub-line">
                        {{ t('healthGuard.budgets.noRules') }}
                      </div>
                      <div v-else class="hg-rules-list">
                        <div v-for="rule in b.alertRules" :key="rule.id" class="hg-rule-chip">
                          <span>
                            {{ rule.type === 'FORECAST' ? t('healthGuard.budgets.ruleForecast') : t('healthGuard.budgets.ruleActual') }}
                            ≥ {{ rule.threshold }}{{ rule.thresholdType === 'PERCENTAGE' ? '%' : ' USD' }}
                          </span>
                          <span v-if="rule.recipients" class="hg-rule-rcpt" :title="rule.recipients">{{ rule.recipients }}</span>
                          <button
                            type="button"
                            class="hg-icon-btn danger"
                            :title="t('healthGuard.budgets.deleteRuleTitle')"
                            :aria-label="t('healthGuard.budgets.deleteRuleTitle')"
                            @click="handleDeleteRule(b, rule)"
                          >
                            <i class="i-mdi-close" aria-hidden="true" />
                          </button>
                        </div>
                      </div>
                    </td>
                    <td :data-label="t('healthGuard.actions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openCreateRuleDialog(b)">
                          {{ t('healthGuard.budgets.addRule') }}
                        </button>
                        <button type="button" class="hg-link-btn" @click="openEditBudgetDialog(b)">
                          {{ t('healthGuard.edit') }}
                        </button>
                        <button type="button" class="hg-link-btn danger" @click="handleDeleteBudget(b)">
                          {{ t('healthGuard.delete') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 2: RESOURCE AUDIT & SEARCH ==================== -->
        <div
          v-show="activeTab === 'resources'"
          role="tabpanel"
          aria-labelledby="hg-tab-resources"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="auditError" class="hg-alert danger">{{ auditError }}</div>
            <div v-if="auditResult?.warnings?.length" class="hg-alert warn">
              <strong>{{ t('healthGuard.partialWarningTitle') }}</strong>
              <ul>
                <li v-for="(w, i) in auditResult.warnings" :key="i">{{ w }}</li>
              </ul>
            </div>
            <div v-if="auditResult?.summary.truncated" class="hg-alert warn">
              {{ t('healthGuard.resources.truncatedHint') }}
            </div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.resources.totalActive') }}</div>
                <div class="hg-kpi-value hg-mono">{{ auditResult ? auditResult.summary.totalResources : '—' }}</div>
                <div class="hg-kpi-sub">
                  {{ auditResult?.region ? t('healthGuard.currentRegionTag', { region: auditResult.region }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.resources.idleCount') }}</div>
                <div
                  class="hg-kpi-value hg-mono"
                  :class="{ 'hg-text-danger': (auditResult?.summary.idleTotalCount || 0) > 0 }"
                >
                  {{ auditResult ? auditResult.summary.idleTotalCount : '—' }}
                </div>
                <div class="hg-kpi-sub">
                  {{ auditResult ? `${auditResult.summary.unattachedBlockVolumeCount} Block / ${auditResult.summary.unattachedBootVolumeCount} Boot` : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.resources.orphanStorage') }}</div>
                <div class="hg-kpi-value hg-mono">
                  {{ auditResult ? `${auditResult.summary.unattachedStorageGb} GB` : '—' }}
                </div>
                <div class="hg-kpi-sub">Block + Boot Volumes</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.resources.ipAndStopped') }}</div>
                <div class="hg-kpi-value hg-mono">
                  {{ auditResult ? `${auditResult.summary.unassignedPublicIpCount} / ${auditResult.summary.stoppedInstanceCount}` : '—' }}
                </div>
                <div class="hg-kpi-sub">Reserved IP / Stopped VM</div>
              </article>
            </div>

            <!-- Type distribution chips -->
            <div v-if="auditResult && auditResult.typeCounts.length > 0" class="hg-section">
              <h2 class="hg-section-title">{{ t('healthGuard.resources.typeDistTitle') }}</h2>
              <div class="hg-chip-cloud">
                <button
                  v-for="tc in auditResult.typeCounts"
                  :key="tc.resourceType"
                  type="button"
                  class="hg-type-chip"
                  @click="quickFilterByResourceType(tc.resourceType)"
                >
                  <span>{{ tc.resourceType }}</span>
                  <strong class="hg-mono">{{ tc.count }}</strong>
                </button>
              </div>
            </div>

            <!-- Idle Findings Table -->
            <div class="hg-section">
              <h2 class="hg-section-title">{{ t('healthGuard.resources.idleTitle') }}</h2>
              <div v-if="auditLoading && !auditResult" class="hg-loading-box">
                <i class="i-mdi-loading hg-spin" aria-hidden="true" />
                <span>{{ t('pageLoading.loading') }}</span>
              </div>
              <div v-else-if="auditResult && auditResult.idleFindings.length === 0" class="hg-empty-inline">
                <i class="i-mdi-check-circle-outline" aria-hidden="true" />
                <span>{{ t('healthGuard.resources.idleEmpty') }}</span>
              </div>
              <div
                v-else-if="auditResult"
                class="hg-table-wrap"
                tabindex="0"
                role="region"
                :aria-label="t('healthGuard.resources.idleTableAria')"
              >
                <table class="hg-table">
                  <thead>
                    <tr>
                      <th scope="col">{{ t('healthGuard.resources.colSeverity') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colCategory') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colResource') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colDetail') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colCreated') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="item in (auditResult.idleFindings as OciIdleFindingItem[])" :key="`${item.category}-${item.identifier}`">
                      <td :data-label="t('healthGuard.resources.colSeverity')">
                        <span class="hg-pill" :class="findingSeverityTone(item.severity)">
                          {{ findingSeverityLabel(item.severity) }}
                        </span>
                      </td>
                      <td :data-label="t('healthGuard.resources.colCategory')">
                        {{ findingCategoryLabel(item.category) }}
                      </td>
                      <th scope="row" class="hg-cell-primary">
                        <div class="hg-name-main">{{ item.displayName }}</div>
                        <div class="hg-ocid-line">
                          <span class="hg-mono" :title="item.identifier">{{ shortenOcid(item.identifier) }}</span>
                          <button
                            type="button"
                            class="hg-icon-btn"
                            :title="t('healthGuard.copyOcid')"
                            :aria-label="t('healthGuard.copyOcid')"
                            @click="copyText(item.identifier)"
                          >
                            <i class="i-mdi-content-copy" aria-hidden="true" />
                          </button>
                        </div>
                      </th>
                      <td :data-label="t('healthGuard.resources.colDetail')">{{ item.detail }}</td>
                      <td :data-label="t('healthGuard.resources.colCreated')" class="hg-mono">
                        {{ formatDate(item.timeCreated) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>

            <!-- Global Resource Search -->
            <div class="hg-section">
              <h2 class="hg-section-title">{{ t('healthGuard.resources.searchTitle') }}</h2>
              <form class="hg-search-bar" @submit.prevent="runResourceSearch(false)">
                <el-select v-model="searchMode" class="hg-mode-select">
                  <el-option value="STRUCTURED" :label="t('healthGuard.resources.modeStructured')" />
                  <el-option value="FREETEXT" :label="t('healthGuard.resources.modeFreetext')" />
                  <el-option value="CUSTOM" :label="t('healthGuard.resources.modeCustom')" />
                </el-select>

                <template v-if="searchMode === 'STRUCTURED'">
                  <el-select v-model="searchType" filterable class="hg-type-select">
                    <el-option value="ALL" :label="t('healthGuard.resources.typeAll')" />
                    <el-option v-for="rt in mergedResourceTypes" :key="rt" :value="rt" :label="rt" />
                  </el-select>
                  <el-select v-model="searchState" class="hg-state-select">
                    <el-option value="ACTIVE_ONLY" :label="t('healthGuard.resources.stateActive')" />
                    <el-option value="ALL" :label="t('healthGuard.resources.stateAll')" />
                    <el-option value="RUNNING" :label="t('healthGuard.resources.stateRunning')" />
                    <el-option value="STOPPED" :label="t('healthGuard.resources.stateStopped')" />
                    <el-option value="AVAILABLE" :label="t('healthGuard.resources.stateAvailable')" />
                  </el-select>
                  <el-input
                    v-model="searchKeyword"
                    clearable
                    class="hg-kw-input"
                    :placeholder="t('healthGuard.resources.keywordPlaceholder')"
                  />
                </template>

                <el-input
                  v-else-if="searchMode === 'FREETEXT'"
                  v-model="searchKeyword"
                  clearable
                  class="hg-kw-input wide"
                  :placeholder="t('healthGuard.resources.freetextPlaceholder')"
                />

                <el-input
                  v-else
                  v-model="customQuery"
                  clearable
                  class="hg-kw-input wide hg-mono"
                  :placeholder="t('healthGuard.resources.customQueryPlaceholder')"
                />

                <button type="submit" class="hg-btn hg-btn-primary" :disabled="searchLoading">
                  <i class="i-mdi-magnify" aria-hidden="true" />
                  <span>{{ t('healthGuard.resources.searchBtn') }}</span>
                </button>
              </form>

              <div v-if="searchError" class="hg-alert danger">{{ searchError }}</div>
              <div v-if="searchExecutedQuery" class="hg-query-echo">
                <span>{{ t('healthGuard.resources.executedQuery') }}:</span>
                <code class="hg-mono">{{ searchExecutedQuery }}</code>
              </div>

              <div v-if="searchHasRun && !searchLoading && searchItems.length === 0" class="hg-empty-inline">
                <span>{{ t('healthGuard.resources.searchEmpty') }}</span>
              </div>

              <div
                v-else-if="searchItems.length > 0"
                class="hg-table-wrap"
                tabindex="0"
                role="region"
                :aria-label="t('healthGuard.resources.searchTableAria')"
              >
                <table class="hg-table">
                  <thead>
                    <tr>
                      <th scope="col">{{ t('healthGuard.resources.colCategory') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colResource') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colState') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colAd') }}</th>
                      <th scope="col">{{ t('healthGuard.resources.colCreated') }}</th>
                    </tr>
                  </thead>
                  <tbody>
                    <tr v-for="item in searchItems" :key="item.identifier">
                      <td :data-label="t('healthGuard.resources.colCategory')">{{ item.resourceType }}</td>
                      <th scope="row" class="hg-cell-primary">
                        <div class="hg-name-main">{{ item.displayName }}</div>
                        <div class="hg-ocid-line">
                          <span class="hg-mono" :title="item.identifier">{{ shortenOcid(item.identifier) }}</span>
                          <button
                            type="button"
                            class="hg-icon-btn"
                            :title="t('healthGuard.copyOcid')"
                            :aria-label="t('healthGuard.copyOcid')"
                            @click="copyText(item.identifier)"
                          >
                            <i class="i-mdi-content-copy" aria-hidden="true" />
                          </button>
                        </div>
                      </th>
                      <td :data-label="t('healthGuard.resources.colState')">
                        <span class="hg-pill neutral">{{ item.lifecycleState || '—' }}</span>
                      </td>
                      <td :data-label="t('healthGuard.resources.colAd')">{{ item.availabilityDomain || '—' }}</td>
                      <td :data-label="t('healthGuard.resources.colCreated')" class="hg-mono">
                        {{ formatDate(item.timeCreated) }}
                      </td>
                    </tr>
                  </tbody>
                </table>
              </div>

              <div v-if="searchNextPage" class="hg-more-row">
                <button type="button" class="hg-btn" :disabled="searchLoading" @click="runResourceSearch(true)">
                  {{ t('healthGuard.resources.loadMore') }}
                </button>
              </div>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 3: CLOUD ADVISOR ==================== -->
        <div
          v-show="activeTab === 'advisor'"
          role="tabpanel"
          aria-labelledby="hg-tab-advisor"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="advisorError" class="hg-alert danger">{{ advisorError }}</div>
            <div v-if="advisorOverview?.warnings?.length" class="hg-alert warn">
              <strong>{{ t('healthGuard.partialWarningTitle') }}</strong>
              <ul>
                <li v-for="(w, i) in advisorOverview.warnings" :key="i">{{ w }}</li>
              </ul>
            </div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.advisor.savingLabel') }}</div>
                <div class="hg-kpi-value hg-mono hg-text-ok">
                  {{ advisorOverview ? formatUsd(advisorOverview.summary.estimatedMonthlySaving) : '—' }}
                </div>
                <div class="hg-kpi-sub">
                  {{ advisorOverview?.homeRegion ? t('healthGuard.homeRegionTag', { region: advisorOverview.homeRegion }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.advisor.pendingRecs') }}</div>
                <div class="hg-kpi-value hg-mono">{{ advisorOverview ? advisorOverview.summary.pendingRecommendations : '—' }}</div>
                <div class="hg-kpi-sub">
                  {{ advisorOverview ? `${advisorOverview.summary.totalRecommendations} total` : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.advisor.pendingResources') }}</div>
                <div class="hg-kpi-value hg-mono">{{ advisorOverview ? advisorOverview.summary.totalPendingResources : '—' }}</div>
                <div class="hg-kpi-sub">Cloud Advisor Optimizer</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('healthGuard.advisor.criticalHigh') }}</div>
                <div
                  class="hg-kpi-value hg-mono"
                  :class="{ 'hg-text-danger': ((advisorOverview?.summary.criticalCount || 0) + (advisorOverview?.summary.highCount || 0)) > 0 }"
                >
                  {{ advisorOverview ? `${advisorOverview.summary.criticalCount} / ${advisorOverview.summary.highCount}` : '—' }}
                </div>
                <div class="hg-kpi-sub">CRITICAL / HIGH</div>
              </article>
            </div>

            <!-- Category filter cards + status select -->
            <div class="hg-advisor-filters">
              <div class="hg-chip-cloud">
                <button
                  type="button"
                  class="hg-type-chip"
                  :class="{ active: advisorCategoryFilter === 'ALL' }"
                  @click="advisorCategoryFilter = 'ALL'"
                >
                  <span>{{ t('healthGuard.advisor.allCategories') }}</span>
                </button>
                <button
                  v-for="cat in advisorOverview?.categories || []"
                  :key="cat.id"
                  type="button"
                  class="hg-type-chip"
                  :class="{ active: advisorCategoryFilter === cat.id }"
                  @click="selectAdvisorCategory(cat.id)"
                >
                  <span>{{ cat.name }}</span>
                  <strong class="hg-mono">{{ cat.pendingResources }}</strong>
                  <span v-if="cat.estimatedCostSaving > 0" class="hg-mono hg-text-ok">
                    {{ formatUsd(cat.estimatedCostSaving) }}
                  </span>
                </button>
              </div>

              <el-select
                v-model="advisorStatusFilter"
                class="hg-state-select"
                @change="handleAdvisorStatusFilterChange"
              >
                <el-option value="ALL" :label="t('healthGuard.advisor.statusAll')" />
                <el-option value="PENDING" :label="t('healthGuard.advisor.statusPending')" />
                <el-option value="POSTPONED" :label="t('healthGuard.advisor.statusPostponed')" />
                <el-option value="DISMISSED" :label="t('healthGuard.advisor.statusDismissed')" />
                <el-option value="IMPLEMENTED" :label="t('healthGuard.advisor.statusImplemented')" />
              </el-select>
            </div>

            <div v-if="advisorLoading && !advisorOverview" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div v-else-if="filteredRecommendations.length === 0" class="hg-empty-block">
              <i class="i-mdi-check-decagram-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('healthGuard.advisor.emptyTitle') }}</strong>
              <p>{{ t('healthGuard.advisor.emptyDesc') }}</p>
            </div>

            <div
              v-else
              class="hg-table-wrap"
              tabindex="0"
              role="region"
              :aria-label="t('healthGuard.advisor.tableAria')"
            >
              <table class="hg-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('healthGuard.advisor.colRec') }}</th>
                    <th scope="col">{{ t('healthGuard.advisor.colImportance') }}</th>
                    <th scope="col">{{ t('healthGuard.advisor.colSaving') }}</th>
                    <th scope="col">{{ t('healthGuard.advisor.colAffected') }}</th>
                    <th scope="col">{{ t('healthGuard.advisor.colStatus') }}</th>
                    <th scope="col">{{ t('healthGuard.actions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="rec in filteredRecommendations" :key="rec.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ rec.name }}</div>
                      <div class="hg-sub-line">{{ rec.description || rec.categoryName }}</div>
                    </th>
                    <td :data-label="t('healthGuard.advisor.colImportance')">
                      <span class="hg-pill" :class="importanceTone(rec.importance)">
                        {{ importanceLabel(rec.importance) }}
                      </span>
                    </td>
                    <td :data-label="t('healthGuard.advisor.colSaving')" class="hg-mono">
                      {{ rec.estimatedCostSaving > 0 ? formatUsd(rec.estimatedCostSaving) : '—' }}
                    </td>
                    <td :data-label="t('healthGuard.advisor.colAffected')" class="hg-mono">
                      {{ rec.pendingResourceCount }}
                    </td>
                    <td :data-label="t('healthGuard.advisor.colStatus')">
                      <span class="hg-pill neutral">{{ advisorStatusLabel(rec.status) }}</span>
                    </td>
                    <td :data-label="t('healthGuard.actions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openRecommendationActions(rec)">
                          {{ t('healthGuard.advisor.viewActions') }}
                        </button>
                        <button
                          v-if="rec.status === 'PENDING'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="advisorMutatingId === rec.id"
                          @click="handleRecStatusChange(rec, 'POSTPONED', 7)"
                        >
                          {{ t('healthGuard.advisor.postpone7d') }}
                        </button>
                        <button
                          v-if="rec.status === 'PENDING'"
                          type="button"
                          class="hg-link-btn danger"
                          :disabled="advisorMutatingId === rec.id"
                          @click="handleRecStatusChange(rec, 'DISMISSED')"
                        >
                          {{ t('healthGuard.advisor.dismiss') }}
                        </button>
                        <button
                          v-if="rec.status === 'DISMISSED' || rec.status === 'POSTPONED'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="advisorMutatingId === rec.id"
                          @click="handleRecStatusChange(rec, 'PENDING')"
                        >
                          {{ t('healthGuard.advisor.restore') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>
      </template>
    </section>

    <!-- Create / Edit Budget Drawer -->
    <el-drawer
      v-model="budgetDialogOpen"
      :title="budgetDialogMode === 'create' ? t('healthGuard.budgets.dialogCreateTitle') : t('healthGuard.budgets.dialogEditTitle')"
      direction="rtl"
      size="min(540px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('healthGuard.budgets.fieldName') }}</span>
          <el-input
            v-model="budgetForm.displayName"
            maxlength="100"
            :placeholder="t('healthGuard.budgets.fieldNamePlaceholder')"
            :aria-invalid="budgetNameInvalid"
          />
          <small v-if="budgetNameInvalid" class="hg-field-err">{{ budgetNameError }}</small>
        </label>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('healthGuard.budgets.fieldAmount') }}</span>
            <el-input-number v-model="budgetForm.amount" :min="0.01" :step="1" :precision="2" class="hg-full-w" />
            <small v-if="budgetAmountInvalid" class="hg-field-err">{{ t('healthGuard.budgets.validateAmount') }}</small>
          </label>
          <label class="hg-field">
            <span>{{ t('healthGuard.budgets.fieldOffset') }}</span>
            <el-input-number v-model="budgetForm.startOffset" :min="1" :max="28" class="hg-full-w" />
          </label>
        </div>

        <div class="hg-presets">
          <span class="hg-sub-line">{{ t('healthGuard.budgets.fieldAmountPresets') }}:</span>
          <button type="button" class="hg-preset-btn" @click="applyBudgetPreset(1)">$1</button>
          <button type="button" class="hg-preset-btn" @click="applyBudgetPreset(5)">$5</button>
          <button type="button" class="hg-preset-btn" @click="applyBudgetPreset(10)">$10</button>
          <button type="button" class="hg-preset-btn" @click="applyBudgetPreset(50)">$50</button>
        </div>

        <label class="hg-field">
          <span>{{ t('healthGuard.budgets.fieldDesc') }}</span>
          <el-input v-model="budgetForm.description" />
        </label>

        <template v-if="budgetDialogMode === 'create'">
          <el-checkbox v-model="budgetForm.createInitialAlert">
            {{ t('healthGuard.budgets.fieldInitAlert') }}
          </el-checkbox>

          <div v-if="budgetForm.createInitialAlert" class="hg-sub-form">
            <div class="hg-field-row">
              <label class="hg-field">
                <span>{{ t('healthGuard.budgets.fieldAlertType') }}</span>
                <el-select v-model="budgetForm.alertType" class="hg-full-w">
                  <el-option value="ACTUAL" :label="t('healthGuard.budgets.ruleActual')" />
                  <el-option value="FORECAST" :label="t('healthGuard.budgets.ruleForecast')" />
                </el-select>
              </label>
              <label class="hg-field">
                <span>{{ t('healthGuard.budgets.fieldThresholdType') }}</span>
                <el-select v-model="budgetForm.thresholdType" class="hg-full-w">
                  <el-option value="PERCENTAGE" :label="t('healthGuard.budgets.thresholdPercent')" />
                  <el-option value="ABSOLUTE" :label="t('healthGuard.budgets.thresholdAbsolute')" />
                </el-select>
              </label>
            </div>
            <label class="hg-field">
              <span>{{ t('healthGuard.budgets.fieldThreshold') }}</span>
              <el-input-number v-model="budgetForm.alertThreshold" :min="1" :step="10" class="hg-full-w" />
            </label>
            <label class="hg-field">
              <span class="hg-field-head">
                <span>{{ t('healthGuard.budgets.fieldRecipients') }}</span>
                <GovernanceHintButton
                  :text="t('healthGuard.budgets.antiLinkWarn')"
                  variant="warn"
                  size="sm"
                  placement="bottom-start"
                />
              </span>
              <el-input
                v-model="budgetForm.alertRecipients"
                :placeholder="t('healthGuard.budgets.fieldRecipientsPlaceholder')"
                :aria-invalid="budgetEmailInvalid"
              />
              <small v-if="budgetEmailInvalid" class="hg-field-err">{{ t('healthGuard.budgets.validateRecipients') }}</small>
            </label>
            <label class="hg-field">
              <span>{{ t('healthGuard.budgets.fieldMessage') }}</span>
              <el-input
                v-model="budgetForm.alertMessage"
                type="textarea"
                :rows="2"
                :placeholder="t('healthGuard.budgets.fieldMessagePlaceholder')"
              />
            </label>
          </div>
        </template>
      </div>

      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="budgetDialogOpen = false">{{ t('healthGuard.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="budgetSubmitting" @click="submitBudgetDialog">
            {{ t('healthGuard.save') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Add Alert Rule Drawer -->
    <el-drawer
      v-model="ruleDialogOpen"
      :title="t('healthGuard.budgets.dialogRuleTitle')"
      direction="rtl"
      size="min(500px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('healthGuard.budgets.fieldRuleName') }}</span>
          <el-input
            v-model="ruleForm.displayName"
            maxlength="100"
            :placeholder="t('healthGuard.budgets.fieldRuleNamePlaceholder')"
            :aria-invalid="ruleNameInvalid"
          />
          <small v-if="ruleNameInvalid" class="hg-field-err">{{ t('healthGuard.budgets.validateNameFormat') }}</small>
        </label>

        <div class="hg-field-row">
          <label class="hg-field">
            <span>{{ t('healthGuard.budgets.fieldAlertType') }}</span>
            <el-select v-model="ruleForm.alertType" class="hg-full-w">
              <el-option value="ACTUAL" :label="t('healthGuard.budgets.ruleActual')" />
              <el-option value="FORECAST" :label="t('healthGuard.budgets.ruleForecast')" />
            </el-select>
          </label>
          <label class="hg-field">
            <span>{{ t('healthGuard.budgets.fieldThresholdType') }}</span>
            <el-select v-model="ruleForm.thresholdType" class="hg-full-w">
              <el-option value="PERCENTAGE" :label="t('healthGuard.budgets.thresholdPercent')" />
              <el-option value="ABSOLUTE" :label="t('healthGuard.budgets.thresholdAbsolute')" />
            </el-select>
          </label>
        </div>

        <label class="hg-field">
          <span>{{ t('healthGuard.budgets.fieldThreshold') }}</span>
          <el-input-number v-model="ruleForm.threshold" :min="1" :step="10" class="hg-full-w" />
        </label>

        <label class="hg-field">
          <span class="hg-field-head">
            <span>{{ t('healthGuard.budgets.fieldRecipients') }}</span>
            <GovernanceHintButton
              :text="t('healthGuard.budgets.antiLinkWarn')"
              variant="warn"
              size="sm"
              placement="bottom-start"
            />
          </span>
          <el-input
            v-model="ruleForm.recipients"
            :placeholder="t('healthGuard.budgets.fieldRecipientsPlaceholder')"
            :aria-invalid="ruleRecipientsInvalid"
          />
          <small v-if="ruleRecipientsInvalid" class="hg-field-err">{{ t('healthGuard.budgets.validateRecipients') }}</small>
        </label>

        <label class="hg-field">
          <span>{{ t('healthGuard.budgets.fieldMessage') }}</span>
          <el-input
            v-model="ruleForm.message"
            type="textarea"
            :rows="2"
            :placeholder="t('healthGuard.budgets.fieldMessagePlaceholder')"
          />
        </label>
      </div>

      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="ruleDialogOpen = false">{{ t('healthGuard.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="ruleSubmitting" @click="submitRuleDialog">
            {{ t('healthGuard.confirm') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Cloud Advisor Resource Actions Drawer -->
    <el-drawer
      v-model="actionsDrawerOpen"
      :title="activeRecommendation ? `${t('healthGuard.advisor.drawerTitle')} · ${activeRecommendation.name}` : t('healthGuard.advisor.drawerTitle')"
      direction="rtl"
      size="min(680px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div
        v-loading="actionsLoading"
        :element-loading-text="t('pageLoading.loading')"
        :aria-busy="actionsLoading"
        class="hg-drawer-body"
      >
        <div v-if="!actionsLoading && actionItems.length === 0" class="hg-empty-block">
          <p>{{ t('healthGuard.advisor.drawerEmpty') }}</p>
        </div>

        <div
          v-else-if="actionItems.length > 0"
          class="hg-table-wrap"
          tabindex="0"
          role="region"
          :aria-label="t('healthGuard.advisor.actionsTableAria')"
        >
        <table class="hg-table">
          <thead>
            <tr>
              <th scope="col">{{ t('healthGuard.advisor.colResName') }}</th>
              <th scope="col">{{ t('healthGuard.advisor.colResType') }}</th>
              <th scope="col">{{ t('healthGuard.advisor.colActionDesc') }}</th>
              <th scope="col">{{ t('healthGuard.actions') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="act in actionItems" :key="act.id">
              <th scope="row" class="hg-cell-primary">
                <div class="hg-name-main">{{ act.name }}</div>
                <div class="hg-ocid-line">
                  <span class="hg-mono" :title="act.resourceId">{{ shortenOcid(act.resourceId) }}</span>
                  <button
                    type="button"
                    class="hg-icon-btn"
                    :title="t('healthGuard.copyOcid')"
                    :aria-label="t('healthGuard.copyOcid')"
                    @click="copyText(act.resourceId)"
                  >
                    <i class="i-mdi-content-copy" aria-hidden="true" />
                  </button>
                </div>
              </th>
              <td :data-label="t('healthGuard.advisor.colResType')">
                <div>{{ act.resourceType }}</div>
                <div class="hg-sub-line">{{ act.compartmentName || '—' }}</div>
              </td>
              <td :data-label="t('healthGuard.advisor.colActionDesc')">
                <div>{{ act.actionDescription || '—' }}</div>
                <div v-if="act.estimatedCostSaving > 0" class="hg-sub-line hg-mono hg-text-ok">
                  {{ formatUsd(act.estimatedCostSaving) }}/mo
                </div>
              </td>
              <td :data-label="t('healthGuard.actions')">
                <div class="hg-row-actions">
                  <button
                    v-if="act.status === 'PENDING'"
                    type="button"
                    class="hg-link-btn"
                    :disabled="advisorMutatingId === act.id"
                    @click="handleActionStatusChange(act, 'POSTPONED', 7)"
                  >
                    {{ t('healthGuard.advisor.postpone7d') }}
                  </button>
                  <button
                    v-if="act.status === 'PENDING'"
                    type="button"
                    class="hg-link-btn danger"
                    :disabled="advisorMutatingId === act.id"
                    @click="handleActionStatusChange(act, 'DISMISSED')"
                  >
                    {{ t('healthGuard.advisor.dismiss') }}
                  </button>
                  <button
                    v-if="act.status === 'DISMISSED' || act.status === 'POSTPONED'"
                    type="button"
                    class="hg-link-btn"
                    :disabled="advisorMutatingId === act.id"
                    @click="handleActionStatusChange(act, 'PENDING')"
                  >
                    {{ t('healthGuard.advisor.restore') }}
                  </button>
                </div>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss" src="./health-guard.scss" />
