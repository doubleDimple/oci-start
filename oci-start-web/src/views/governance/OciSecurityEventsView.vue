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
  createOciEventRule,
  createOciOnsSubscription,
  createOciOnsTopic,
  deleteOciEventRule,
  deleteOciOnsSubscription,
  deleteOciOnsTopic,
  getOciCloudGuardOverview,
  getOciCloudGuardProblem,
  getOciEventsOverview,
  getOciOnsOverview,
  publishOciOnsMessage,
  resendOciOnsSubscription,
  toggleOciEventRule,
  updateOciCloudGuardProblemStatus,
  type OciCloudGuardOverview,
  type OciCloudGuardProblemDetail,
  type OciCloudGuardProblemItem,
  type OciEventRuleItem,
  type OciEventsOverview,
  type OciEventTemplateItem,
  type OciOnsOverview,
  type OciOnsSubscriptionItem,
  type OciOnsTopicItem,
} from '@/api/ociSecurityEvents'
import { isRedwoodSkin } from '@/composables/useUiSkin'
import { accountDisplayName, useRedwoodScopeStore } from '@/skins/oci-redwood/stores/useRedwoodScope'
import GovernanceHintButton from './components/GovernanceHintButton.vue'

type TabKey = 'cloudGuard' | 'ons' | 'events'

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const activeTab = ref<TabKey>('cloudGuard')
const tabKeys: TabKey[] = ['cloudGuard', 'ons', 'events']

// Tenant selection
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

// ---- Cloud Guard state ----
const cgLoading = ref(false)
const cgError = ref('')
const cgOverview = ref<OciCloudGuardOverview | null>(null)
const cgRiskFilter = ref('ALL')
const cgStateFilter = ref('ALL')
const cgMutatingId = ref('')
const detailDrawerOpen = ref(false)
const detailLoading = ref(false)
const problemDetail = ref<OciCloudGuardProblemDetail | null>(null)

// ---- ONS state ----
const onsLoading = ref(false)
const onsError = ref('')
const onsOverview = ref<OciOnsOverview | null>(null)
const topicDialogOpen = ref(false)
const topicSubmitting = ref(false)
const topicFormTouched = ref(false)
const topicForm = ref({ name: '', description: '' })

const subDialogOpen = ref(false)
const subSubmitting = ref(false)
const subFormTouched = ref(false)
const subTargetTopic = ref<OciOnsTopicItem | null>(null)
const subForm = ref({ protocol: 'EMAIL', endpoint: '' })

const publishDialogOpen = ref(false)
const publishSubmitting = ref(false)
const publishTargetTopic = ref<OciOnsTopicItem | null>(null)
const publishForm = ref({ title: 'OCI-Start Test Notification', body: 'This is a test notification from OCI-Start.' })

// ---- Events state ----
const eventsLoading = ref(false)
const eventsError = ref('')
const eventsOverview = ref<OciEventsOverview | null>(null)
const togglingRuleId = ref('')
const ruleDialogOpen = ref(false)
const ruleSubmitting = ref(false)
const ruleFormTouched = ref(false)
const ruleForm = ref({
  displayName: '',
  description: '',
  templateKey: 'IAM_SECURITY',
  condition: '{"eventType":["com.oraclecloud.identitycontrolplane.createuser","com.oraclecloud.identitycontrolplane.uploadapikey"]}',
  topicId: '',
  isEnabled: true,
})

let disposed = false
let cgSeq = 0
let onsSeq = 0
let eventsSeq = 0

const tabList = computed(() => [
  { key: 'cloudGuard' as TabKey, label: t('securityEvents.tabs.cloudGuard'), icon: 'i-mdi-shield-alert-outline' },
  { key: 'ons' as TabKey, label: t('securityEvents.tabs.ons'), icon: 'i-mdi-bell-badge-outline' },
  { key: 'events' as TabKey, label: t('securityEvents.tabs.events'), icon: 'i-mdi-lightning-bolt-outline' },
])

const topicNameMap = computed(() => {
  const map: Record<string, string> = {}
  for (const tp of onsOverview.value?.topics || []) {
    map[tp.topicId] = tp.name
  }
  return map
})

const topicNameInvalid = computed(() => topicFormTouched.value && !topicForm.value.name.trim())
const subEndpointInvalid = computed(() => subFormTouched.value && !subForm.value.endpoint.trim())
const ruleNameInvalid = computed(() => ruleFormTouched.value && !ruleForm.value.displayName.trim())
const ruleTopicInvalid = computed(() => ruleFormTouched.value && !ruleForm.value.topicId.trim())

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
    ElMessage.success(t('securityEvents.copied'))
  } catch {
    ElMessage.error(t('securityEvents.copyFailed'))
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
  const target = document.getElementById(`se-tab-${tabKeys[nextIdx]}`)
  target?.focus()
}

// ---- Tenant selector ----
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
    // Fallback to topbar scope or URL query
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
async function loadCloudGuard() {
  const tid = effectiveTenantId.value
  if (!tid) {
    cgOverview.value = null
    return
  }
  const current = ++cgSeq
  cgLoading.value = true
  cgError.value = ''
  try {
    const data = await getOciCloudGuardOverview(tid, {
      riskLevel: cgRiskFilter.value,
      lifecycleDetail: cgStateFilter.value,
    })
    if (disposed || current !== cgSeq) return
    cgOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== cgSeq) return
    cgError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === cgSeq) cgLoading.value = false
  }
}

async function loadOns() {
  const tid = effectiveTenantId.value
  if (!tid) {
    onsOverview.value = null
    return
  }
  const current = ++onsSeq
  onsLoading.value = true
  onsError.value = ''
  try {
    const data = await getOciOnsOverview(tid)
    if (disposed || current !== onsSeq) return
    onsOverview.value = data
  } catch (err: unknown) {
    if (disposed || current !== onsSeq) return
    onsError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === onsSeq) onsLoading.value = false
  }
}

async function loadEvents() {
  const tid = effectiveTenantId.value
  if (!tid) {
    eventsOverview.value = null
    return
  }
  const current = ++eventsSeq
  eventsLoading.value = true
  eventsError.value = ''
  try {
    const [evData] = await Promise.all([
      getOciEventsOverview(tid),
      onsOverview.value ? Promise.resolve(onsOverview.value) : loadOns(),
    ])
    if (disposed || current !== eventsSeq) return
    eventsOverview.value = evData
  } catch (err: unknown) {
    if (disposed || current !== eventsSeq) return
    eventsError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (!disposed && current === eventsSeq) eventsLoading.value = false
  }
}

async function loadTabData(tab: TabKey) {
  if (!effectiveTenantId.value) return
  if (tab === 'cloudGuard') await loadCloudGuard()
  else if (tab === 'ons') await loadOns()
  else if (tab === 'events') await loadEvents()
}

function handleRefreshActive() {
  void loadTabData(activeTab.value)
}

// ---- Cloud Guard actions ----
async function openProblemDetail(item: OciCloudGuardProblemItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  detailDrawerOpen.value = true
  detailLoading.value = true
  problemDetail.value = null
  try {
    const detail = await getOciCloudGuardProblem(tid, item.id)
    if (!disposed) problemDetail.value = detail
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    if (!disposed) detailLoading.value = false
  }
}

async function handleProblemStatus(item: { id: string }, status: 'OPEN' | 'RESOLVED' | 'DISMISSED') {
  const tid = effectiveTenantId.value
  if (!tid) return
  cgMutatingId.value = item.id
  try {
    await updateOciCloudGuardProblemStatus({ tenantId: tid, problemId: item.id, status })
    ElMessage.success(t('securityEvents.cloudGuard.statusUpdated'))
    if (problemDetail.value?.id === item.id) {
      problemDetail.value.lifecycleDetail = status
    }
    void loadCloudGuard()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    cgMutatingId.value = ''
  }
}

function handleCgFilterChange() {
  void loadCloudGuard()
}

function riskTone(level: string): string {
  const u = (level || '').toUpperCase()
  if (u === 'CRITICAL' || u === 'HIGH') return 'danger'
  if (u === 'MEDIUM') return 'warn'
  return 'neutral'
}

// ---- ONS actions ----
function openCreateTopicDialog() {
  topicFormTouched.value = false
  topicForm.value = { name: '', description: '' }
  topicDialogOpen.value = true
}

async function submitCreateTopic() {
  const tid = effectiveTenantId.value
  if (!tid) return
  topicFormTouched.value = true
  if (!topicForm.value.name.trim()) {
    ElMessage.warning(t('securityEvents.ons.validateTopicName'))
    return
  }
  topicSubmitting.value = true
  try {
    await createOciOnsTopic({
      tenantId: tid,
      name: topicForm.value.name.trim(),
      description: topicForm.value.description.trim() || undefined,
    })
    ElMessage.success(t('securityEvents.ons.topicCreated'))
    topicDialogOpen.value = false
    void loadOns()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    topicSubmitting.value = false
  }
}

async function handleDeleteTopic(topic: OciOnsTopicItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('securityEvents.ons.deleteTopicConfirm', { name: topic.name }),
      t('securityEvents.ons.deleteTopicTitle'),
      { type: 'warning', confirmButtonText: t('securityEvents.delete'), cancelButtonText: t('securityEvents.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciOnsTopic({ tenantId: tid, topicId: topic.topicId })
    ElMessage.success(t('securityEvents.ons.topicDeleted'))
    void loadOns()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

function openAddSubDialog(topic: OciOnsTopicItem) {
  subTargetTopic.value = topic
  subFormTouched.value = false
  subForm.value = { protocol: 'EMAIL', endpoint: '' }
  subDialogOpen.value = true
}

async function submitCreateSub() {
  const tid = effectiveTenantId.value
  if (!tid || !subTargetTopic.value) return
  subFormTouched.value = true
  if (!subForm.value.endpoint.trim()) {
    ElMessage.warning(t('securityEvents.ons.validateEndpoint'))
    return
  }
  subSubmitting.value = true
  try {
    await createOciOnsSubscription({
      tenantId: tid,
      topicId: subTargetTopic.value.topicId,
      protocol: subForm.value.protocol,
      endpoint: subForm.value.endpoint.trim(),
    })
    ElMessage.success(t('securityEvents.ons.subCreated'))
    subDialogOpen.value = false
    void loadOns()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    subSubmitting.value = false
  }
}

async function handleResendSub(sub: OciOnsSubscriptionItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await resendOciOnsSubscription({ tenantId: tid, subscriptionId: sub.id })
    ElMessage.success(t('securityEvents.ons.subResent'))
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

async function handleDeleteSub(sub: OciOnsSubscriptionItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('securityEvents.ons.deleteSubConfirm', { endpoint: sub.endpoint }),
      t('securityEvents.ons.deleteSubTitle'),
      { type: 'warning', confirmButtonText: t('securityEvents.delete'), cancelButtonText: t('securityEvents.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciOnsSubscription({ tenantId: tid, subscriptionId: sub.id })
    ElMessage.success(t('securityEvents.ons.subDeleted'))
    void loadOns()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

function openPublishDialog(topic: OciOnsTopicItem) {
  publishTargetTopic.value = topic
  publishForm.value = {
    title: 'OCI-Start Test Notification',
    body: `Test notification for topic ${topic.name} at ${new Date().toISOString()}`,
  }
  publishDialogOpen.value = true
}

async function submitPublish() {
  const tid = effectiveTenantId.value
  if (!tid || !publishTargetTopic.value) return
  if (!publishForm.value.body.trim()) {
    ElMessage.warning(t('securityEvents.ons.validateBody'))
    return
  }
  publishSubmitting.value = true
  try {
    await publishOciOnsMessage({
      tenantId: tid,
      topicId: publishTargetTopic.value.topicId,
      title: publishForm.value.title.trim() || undefined,
      body: publishForm.value.body.trim(),
    })
    ElMessage.success(t('securityEvents.ons.msgPublished'))
    publishDialogOpen.value = false
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    publishSubmitting.value = false
  }
}

// ---- Events actions ----
function openCreateRuleDialog(tpl?: OciEventTemplateItem) {
  ruleFormTouched.value = false
  const firstTopicId = onsOverview.value?.topics?.[0]?.topicId || ''
  if (tpl) {
    ruleForm.value = {
      displayName: isEn.value ? tpl.labelEn : tpl.labelZh,
      description: isEn.value ? tpl.descEn : tpl.descZh,
      templateKey: tpl.key,
      condition: tpl.condition,
      topicId: firstTopicId,
      isEnabled: true,
    }
  } else {
    const firstTpl = eventsOverview.value?.templates?.[0]
    ruleForm.value = {
      displayName: firstTpl ? (isEn.value ? firstTpl.labelEn : firstTpl.labelZh) : '',
      description: firstTpl ? (isEn.value ? firstTpl.descEn : firstTpl.descZh) : '',
      templateKey: firstTpl ? firstTpl.key : 'CUSTOM',
      condition: firstTpl ? firstTpl.condition : '{"eventType":["com.oraclecloud.computeapi.terminateinstance.end"]}',
      topicId: firstTopicId,
      isEnabled: true,
    }
  }
  ruleDialogOpen.value = true
}

function handleTemplateSelect(key: string) {
  if (key === 'CUSTOM') return
  const tpl = (eventsOverview.value?.templates || []).find(item => item.key === key)
  if (!tpl) return
  ruleForm.value.condition = tpl.condition
  if (!ruleForm.value.displayName.trim()) {
    ruleForm.value.displayName = isEn.value ? tpl.labelEn : tpl.labelZh
  }
}

async function submitCreateRule() {
  const tid = effectiveTenantId.value
  if (!tid) return
  ruleFormTouched.value = true
  if (!ruleForm.value.displayName.trim()) {
    ElMessage.warning(t('securityEvents.events.validateName'))
    return
  }
  if (!ruleForm.value.topicId.trim()) {
    ElMessage.warning(t('securityEvents.events.validateTopic'))
    return
  }
  ruleSubmitting.value = true
  try {
    await createOciEventRule({
      tenantId: tid,
      displayName: ruleForm.value.displayName.trim(),
      description: ruleForm.value.description.trim() || undefined,
      templateKey: ruleForm.value.templateKey,
      condition: ruleForm.value.templateKey === 'CUSTOM' ? ruleForm.value.condition.trim() : undefined,
      topicId: ruleForm.value.topicId,
      isEnabled: ruleForm.value.isEnabled,
    })
    ElMessage.success(t('securityEvents.events.ruleCreated'))
    ruleDialogOpen.value = false
    void loadEvents()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    ruleSubmitting.value = false
  }
}

async function handleToggleRule(rule: OciEventRuleItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  togglingRuleId.value = rule.id
  try {
    await toggleOciEventRule({ tenantId: tid, ruleId: rule.id, isEnabled: !rule.isEnabled })
    ElMessage.success(t('securityEvents.events.ruleToggled'))
    void loadEvents()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  } finally {
    togglingRuleId.value = ''
  }
}

async function handleDeleteRule(rule: OciEventRuleItem) {
  const tid = effectiveTenantId.value
  if (!tid) return
  try {
    await ElMessageBox.confirm(
      t('securityEvents.events.deleteRuleConfirm', { name: rule.displayName }),
      t('securityEvents.events.deleteRuleTitle'),
      { type: 'warning', confirmButtonText: t('securityEvents.delete'), cancelButtonText: t('securityEvents.cancel') },
    )
  } catch {
    return
  }
  try {
    await deleteOciEventRule({ tenantId: tid, ruleId: rule.id })
    ElMessage.success(t('securityEvents.events.ruleDeleted'))
    void loadEvents()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : String(err))
  }
}

watch(effectiveTenantId, next => {
  cgOverview.value = null
  onsOverview.value = null
  eventsOverview.value = null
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
    <section class="hg-shell-card">
      <div class="hg-toolbar">
        <div
          class="hg-tablist"
          role="tablist"
          :aria-label="t('securityEvents.tabsAria')"
        >
          <button
            v-for="(tab, idx) in tabList"
            :id="`se-tab-${tab.key}`"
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
              :placeholder="t('securityEvents.selectTenant')"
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
              :placeholder="t('securityEvents.selectRegion')"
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
            :disabled="!effectiveTenantId || cgLoading || onsLoading || eventsLoading"
            @click="handleRefreshActive"
          >
            <i
              class="i-mdi-refresh"
              :class="{ 'hg-spin': cgLoading || onsLoading || eventsLoading }"
              aria-hidden="true"
            />
            <span>{{ t('securityEvents.refresh') }}</span>
          </button>

          <template v-if="activeTab === 'ons'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateTopicDialog"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('securityEvents.ons.createTopicBtn') }}</span>
            </button>
            <GovernanceHintButton
              :title="t('securityEvents.antiLinkWarnTitle')"
              :text="t('securityEvents.antiLinkWarnDesc')"
              variant="warn"
            />
          </template>

          <template v-else-if="activeTab === 'events'">
            <button
              type="button"
              class="hg-btn hg-btn-primary"
              :disabled="!effectiveTenantId"
              @click="openCreateRuleDialog()"
            >
              <i class="i-mdi-plus" aria-hidden="true" />
              <span>{{ t('securityEvents.events.createRuleBtn') }}</span>
            </button>
            <GovernanceHintButton
              v-if="onsOverview && onsOverview.topics.length === 0"
              :text="t('securityEvents.events.needTopicHint')"
              variant="warn"
            />
          </template>
        </div>
      </div>

      <div v-if="!effectiveTenantId" class="hg-empty-block">
        <i class="i-mdi-shield-alert-outline hg-empty-ic" aria-hidden="true" />
        <p>{{ t('securityEvents.noTenantHint') }}</p>
      </div>

      <template v-else>
        <!-- ==================== TAB 1: CLOUD GUARD ==================== -->
        <div
          v-show="activeTab === 'cloudGuard'"
          role="tabpanel"
          aria-labelledby="se-tab-cloudGuard"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="cgError" class="hg-alert danger">{{ cgError }}</div>
            <div v-if="cgOverview?.warnings?.length" class="hg-alert warn">
              <strong>{{ t('securityEvents.partialWarningTitle') }}</strong>
              <ul>
                <li v-for="(w, i) in cgOverview.warnings" :key="i">{{ w }}</li>
              </ul>
            </div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.cloudGuard.statusLabel') }}</div>
                <div class="hg-kpi-value">
                  <span class="hg-pill" :class="cgOverview?.summary.enabled ? 'ok' : 'warn'">
                    {{ cgOverview
                      ? (cgOverview.summary.enabled ? t('securityEvents.cloudGuard.enabled') : t('securityEvents.cloudGuard.disabled'))
                      : '—' }}
                  </span>
                </div>
                <div class="hg-kpi-sub">
                  {{ cgOverview?.reportingRegion ? t('securityEvents.cloudGuard.reportingRegion', { region: cgOverview.reportingRegion }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.cloudGuard.scoreLabel') }}</div>
                <div class="hg-kpi-value hg-mono">
                  {{ cgOverview?.summary.securityScore != null ? cgOverview.summary.securityScore : '—' }}
                </div>
                <div class="hg-kpi-sub">{{ cgOverview?.summary.securityRating || 'Always Free' }}</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.cloudGuard.openProblems') }}</div>
                <div class="hg-kpi-value hg-mono">{{ cgOverview ? cgOverview.summary.openCount : '—' }}</div>
                <div class="hg-kpi-sub">
                  {{ cgOverview ? `${cgOverview.summary.totalProblems} total` : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.cloudGuard.criticalHigh') }}</div>
                <div
                  class="hg-kpi-value hg-mono"
                  :class="{ 'hg-text-danger': ((cgOverview?.summary.criticalCount || 0) + (cgOverview?.summary.highCount || 0)) > 0 }"
                >
                  {{ cgOverview ? `${cgOverview.summary.criticalCount} / ${cgOverview.summary.highCount}` : '—' }}
                </div>
                <div class="hg-kpi-sub">CRITICAL / HIGH</div>
              </article>
            </div>

            <div class="hg-search-bar">
              <el-select v-model="cgRiskFilter" class="hg-state-select" @change="handleCgFilterChange">
                <el-option value="ALL" :label="t('securityEvents.cloudGuard.filterRiskAll')" />
                <el-option value="CRITICAL" :label="t('securityEvents.cloudGuard.filterRiskCritical')" />
                <el-option value="HIGH" :label="t('securityEvents.cloudGuard.filterRiskHigh')" />
                <el-option value="MEDIUM" :label="t('securityEvents.cloudGuard.filterRiskMedium')" />
                <el-option value="LOW" :label="t('securityEvents.cloudGuard.filterRiskLow')" />
              </el-select>
              <el-select v-model="cgStateFilter" class="hg-state-select" @change="handleCgFilterChange">
                <el-option value="ALL" :label="t('securityEvents.cloudGuard.filterStateActive')" />
                <el-option value="OPEN" :label="t('securityEvents.cloudGuard.filterStateOpen')" />
                <el-option value="RESOLVED" :label="t('securityEvents.cloudGuard.filterStateResolved')" />
                <el-option value="DISMISSED" :label="t('securityEvents.cloudGuard.filterStateDismissed')" />
              </el-select>
            </div>

            <div v-if="cgLoading && !cgOverview" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div v-else-if="cgOverview && !cgOverview.summary.enabled" class="hg-empty-block">
              <i class="i-mdi-shield-off-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('securityEvents.cloudGuard.disabledTitle') }}</strong>
              <p>{{ t('securityEvents.cloudGuard.disabledDesc') }}</p>
            </div>

            <div v-else-if="cgOverview && cgOverview.problems.length === 0" class="hg-empty-block">
              <i class="i-mdi-shield-check-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('securityEvents.cloudGuard.emptyTitle') }}</strong>
              <p>{{ t('securityEvents.cloudGuard.emptyDesc') }}</p>
            </div>

            <div
              v-else-if="cgOverview"
              class="hg-table-wrap"
              tabindex="0"
              role="region"
              :aria-label="t('securityEvents.cloudGuard.tableAria')"
            >
              <table class="hg-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('securityEvents.cloudGuard.colRisk') }}</th>
                    <th scope="col">{{ t('securityEvents.cloudGuard.colRule') }}</th>
                    <th scope="col">{{ t('securityEvents.cloudGuard.colResource') }}</th>
                    <th scope="col">{{ t('securityEvents.cloudGuard.colStatus') }}</th>
                    <th scope="col">{{ t('securityEvents.cloudGuard.colLastDetected') }}</th>
                    <th scope="col">{{ t('securityEvents.actions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="p in cgOverview.problems" :key="p.id">
                    <td :data-label="t('securityEvents.cloudGuard.colRisk')">
                      <span class="hg-pill" :class="riskTone(p.riskLevel)">{{ p.riskLevel }}</span>
                    </td>
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ p.detectorRuleId }}</div>
                      <div class="hg-sub-line">{{ p.detectorId || '—' }}</div>
                    </th>
                    <td :data-label="t('securityEvents.cloudGuard.colResource')">
                      <div class="hg-name-main">{{ p.resourceName }}</div>
                      <div class="hg-sub-line">{{ p.resourceType || '—' }} · {{ p.region || '—' }}</div>
                    </td>
                    <td :data-label="t('securityEvents.cloudGuard.colStatus')">
                      <span class="hg-pill neutral">{{ p.lifecycleDetail }}</span>
                    </td>
                    <td :data-label="t('securityEvents.cloudGuard.colLastDetected')" class="hg-mono">
                      {{ formatDate(p.timeLastDetected) }}
                    </td>
                    <td :data-label="t('securityEvents.actions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openProblemDetail(p)">
                          {{ t('securityEvents.cloudGuard.detailBtn') }}
                        </button>
                        <button
                          v-if="p.lifecycleDetail === 'OPEN'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="cgMutatingId === p.id"
                          @click="handleProblemStatus(p, 'RESOLVED')"
                        >
                          {{ t('securityEvents.cloudGuard.markResolved') }}
                        </button>
                        <button
                          v-if="p.lifecycleDetail === 'OPEN'"
                          type="button"
                          class="hg-link-btn danger"
                          :disabled="cgMutatingId === p.id"
                          @click="handleProblemStatus(p, 'DISMISSED')"
                        >
                          {{ t('securityEvents.cloudGuard.dismiss') }}
                        </button>
                        <button
                          v-if="p.lifecycleDetail !== 'OPEN'"
                          type="button"
                          class="hg-link-btn"
                          :disabled="cgMutatingId === p.id"
                          @click="handleProblemStatus(p, 'OPEN')"
                        >
                          {{ t('securityEvents.cloudGuard.reopen') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 2: ONS NOTIFICATIONS ==================== -->
        <div
          v-show="activeTab === 'ons'"
          role="tabpanel"
          aria-labelledby="se-tab-ons"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="onsError" class="hg-alert danger">{{ onsError }}</div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.ons.totalTopics') }}</div>
                <div class="hg-kpi-value hg-mono">{{ onsOverview ? onsOverview.summary.totalTopics : '—' }}</div>
                <div class="hg-kpi-sub">
                  {{ onsOverview?.region ? t('securityEvents.ons.currentRegion', { region: onsOverview.region }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.ons.activeSubs') }}</div>
                <div class="hg-kpi-value hg-mono hg-text-ok">{{ onsOverview ? onsOverview.summary.activeSubscriptions : '—' }}</div>
                <div class="hg-kpi-sub">ACTIVE</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.ons.pendingSubs') }}</div>
                <div class="hg-kpi-value hg-mono">{{ onsOverview ? onsOverview.summary.pendingSubscriptions : '—' }}</div>
                <div class="hg-kpi-sub">PENDING</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">Monitoring / Events</div>
                <div class="hg-kpi-value">
                  <span class="hg-pill ok">Always Free</span>
                </div>
                <div class="hg-kpi-sub">1,000 Emails + 1M HTTPS / mo</div>
              </article>
            </div>

            <div v-if="onsLoading && !onsOverview" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div v-else-if="onsOverview && onsOverview.topics.length === 0" class="hg-empty-block">
              <i class="i-mdi-bell-plus-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('securityEvents.ons.emptyTitle') }}</strong>
              <p>{{ t('securityEvents.ons.emptyDesc') }}</p>
            </div>

            <div
              v-else-if="onsOverview"
              class="hg-table-wrap"
              tabindex="0"
              role="region"
              :aria-label="t('securityEvents.ons.tableAria')"
            >
              <table class="hg-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('securityEvents.ons.colTopic') }}</th>
                    <th scope="col">{{ t('securityEvents.ons.colSubs') }}</th>
                    <th scope="col">{{ t('securityEvents.actions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="tp in onsOverview.topics" :key="tp.topicId">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ tp.name }}</div>
                      <div v-if="tp.description" class="hg-sub-line">{{ tp.description }}</div>
                      <div class="hg-ocid-line">
                        <span class="hg-mono" :title="tp.topicId">{{ shortenOcid(tp.topicId) }}</span>
                        <button
                          type="button"
                          class="hg-icon-btn"
                          :title="t('securityEvents.copy')"
                          :aria-label="t('securityEvents.copy')"
                          @click="copyText(tp.topicId)"
                        >
                          <i class="i-mdi-content-copy" aria-hidden="true" />
                        </button>
                      </div>
                    </th>
                    <td :data-label="t('securityEvents.ons.colSubs')">
                      <div v-if="tp.subscriptions.length === 0" class="hg-sub-line">
                        {{ t('securityEvents.ons.noSubs') }}
                      </div>
                      <div v-else class="hg-rules-list">
                        <div v-for="sub in tp.subscriptions" :key="sub.id" class="hg-rule-chip">
                          <span class="hg-pill" :class="sub.lifecycleState === 'ACTIVE' ? 'ok' : 'warn'">
                            {{ sub.protocol }} · {{ sub.lifecycleState }}
                          </span>
                          <span class="hg-mono" :title="sub.endpoint">{{ sub.endpoint }}</span>
                          <button
                            v-if="sub.lifecycleState === 'PENDING'"
                            type="button"
                            class="hg-link-btn"
                            @click="handleResendSub(sub)"
                          >
                            {{ t('securityEvents.ons.resendConfirm') }}
                          </button>
                          <button
                            type="button"
                            class="hg-icon-btn danger"
                            :title="t('securityEvents.ons.deleteSubTitle')"
                            :aria-label="t('securityEvents.ons.deleteSubTitle')"
                            @click="handleDeleteSub(sub)"
                          >
                            <i class="i-mdi-close" aria-hidden="true" />
                          </button>
                        </div>
                      </div>
                    </td>
                    <td :data-label="t('securityEvents.actions')">
                      <div class="hg-row-actions">
                        <button type="button" class="hg-link-btn" @click="openAddSubDialog(tp)">
                          {{ t('securityEvents.ons.addSub') }}
                        </button>
                        <button type="button" class="hg-link-btn" @click="openPublishDialog(tp)">
                          {{ t('securityEvents.ons.publishTest') }}
                        </button>
                        <button type="button" class="hg-link-btn danger" @click="handleDeleteTopic(tp)">
                          {{ t('securityEvents.delete') }}
                        </button>
                      </div>
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
          </div>
        </div>

        <!-- ==================== TAB 3: EVENTS RULES ==================== -->
        <div
          v-show="activeTab === 'events'"
          role="tabpanel"
          aria-labelledby="se-tab-events"
          class="hg-panel"
        >
          <div class="hg-panel-inner">
            <div v-if="eventsError" class="hg-alert danger">{{ eventsError }}</div>

            <div class="hg-kpi-grid">
              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.events.totalRules') }}</div>
                <div class="hg-kpi-value hg-mono">{{ eventsOverview ? eventsOverview.summary.totalRules : '—' }}</div>
                <div class="hg-kpi-sub">
                  {{ eventsOverview?.region ? t('securityEvents.ons.currentRegion', { region: eventsOverview.region }) : '—' }}
                </div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.events.enabledRules') }}</div>
                <div class="hg-kpi-value hg-mono hg-text-ok">{{ eventsOverview ? eventsOverview.summary.enabledRules : '—' }}</div>
                <div class="hg-kpi-sub">{{ t('securityEvents.events.enabled') }}</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.events.disabledRules') }}</div>
                <div class="hg-kpi-value hg-mono">{{ eventsOverview ? eventsOverview.summary.disabledRules : '—' }}</div>
                <div class="hg-kpi-sub">{{ t('securityEvents.events.disabled') }}</div>
              </article>

              <article class="hg-kpi-card">
                <div class="hg-kpi-label">{{ t('securityEvents.ons.totalTopics') }}</div>
                <div class="hg-kpi-value hg-mono">{{ onsOverview ? onsOverview.summary.totalTopics : '—' }}</div>
                <div class="hg-kpi-sub">ONS Targets</div>
              </article>
            </div>

            <!-- Quick Event Templates -->
            <div v-if="eventsOverview && eventsOverview.templates.length > 0" class="hg-section">
              <h2 class="hg-section-title">{{ t('securityEvents.events.templatesTitle') }}</h2>
              <div class="hg-chip-cloud">
                <button
                  v-for="tpl in eventsOverview.templates"
                  :key="tpl.key"
                  type="button"
                  class="hg-type-chip"
                  @click="openCreateRuleDialog(tpl)"
                >
                  <i class="i-mdi-lightning-bolt-outline" aria-hidden="true" />
                  <span>{{ isEn ? tpl.labelEn : tpl.labelZh }}</span>
                </button>
              </div>
            </div>

            <div v-if="eventsLoading && !eventsOverview" class="hg-loading-box">
              <i class="i-mdi-loading hg-spin" aria-hidden="true" />
              <span>{{ t('pageLoading.loading') }}</span>
            </div>

            <div v-else-if="eventsOverview && eventsOverview.rules.length === 0" class="hg-empty-block">
              <i class="i-mdi-lightning-bolt-outline hg-empty-ic" aria-hidden="true" />
              <strong>{{ t('securityEvents.events.emptyTitle') }}</strong>
              <p>{{ t('securityEvents.events.emptyDesc') }}</p>
            </div>

            <div
              v-else-if="eventsOverview"
              class="hg-table-wrap"
              tabindex="0"
              role="region"
              :aria-label="t('securityEvents.events.tableAria')"
            >
              <table class="hg-table">
                <thead>
                  <tr>
                    <th scope="col">{{ t('securityEvents.events.colRule') }}</th>
                    <th scope="col">{{ t('securityEvents.events.colCondition') }}</th>
                    <th scope="col">{{ t('securityEvents.events.colTarget') }}</th>
                    <th scope="col">{{ t('securityEvents.events.colStatus') }}</th>
                    <th scope="col">{{ t('securityEvents.actions') }}</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="rule in eventsOverview.rules" :key="rule.id">
                    <th scope="row" class="hg-cell-primary">
                      <div class="hg-name-main">{{ rule.displayName }}</div>
                      <div v-if="rule.description" class="hg-sub-line">{{ rule.description }}</div>
                    </th>
                    <td :data-label="t('securityEvents.events.colCondition')">
                      <code class="hg-mono hg-sub-line">{{ rule.condition }}</code>
                    </td>
                    <td :data-label="t('securityEvents.events.colTarget')">
                      <div v-for="act in rule.actions" :key="act.id" class="hg-sub-line">
                        <span class="hg-pill neutral">{{ act.actionType }}</span>
                        <span v-if="act.topicId" class="hg-mono">
                          {{ topicNameMap[act.topicId] || shortenOcid(act.topicId) }}
                        </span>
                      </div>
                    </td>
                    <td :data-label="t('securityEvents.events.colStatus')">
                      <span class="hg-pill" :class="rule.isEnabled ? 'ok' : 'neutral'">
                        {{ rule.isEnabled ? t('securityEvents.events.enabled') : t('securityEvents.events.disabled') }}
                      </span>
                    </td>
                    <td :data-label="t('securityEvents.actions')">
                      <div class="hg-row-actions">
                        <button
                          type="button"
                          class="hg-link-btn"
                          :disabled="togglingRuleId === rule.id"
                          @click="handleToggleRule(rule)"
                        >
                          {{ rule.isEnabled ? t('securityEvents.events.disableBtn') : t('securityEvents.events.enableBtn') }}
                        </button>
                        <button type="button" class="hg-link-btn danger" @click="handleDeleteRule(rule)">
                          {{ t('securityEvents.delete') }}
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

    <!-- Cloud Guard Problem Detail Drawer -->
    <el-drawer
      v-model="detailDrawerOpen"
      :title="t('securityEvents.cloudGuard.drawerTitle')"
      direction="rtl"
      size="min(600px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div
        v-loading="detailLoading"
        :element-loading-text="t('pageLoading.loading')"
        :aria-busy="detailLoading"
        class="hg-form"
      >
        <template v-if="problemDetail">
        <div class="hg-row-actions">
          <span class="hg-pill" :class="riskTone(problemDetail.riskLevel)">{{ problemDetail.riskLevel }}</span>
          <span class="hg-pill neutral">{{ problemDetail.lifecycleDetail }}</span>
          <span class="hg-mono hg-sub-line">{{ problemDetail.detectorRuleId }}</span>
        </div>

        <div class="hg-sub-form">
          <strong>{{ problemDetail.resourceName }}</strong>
          <div class="hg-sub-line">{{ problemDetail.resourceType || '—' }} · {{ problemDetail.region || '—' }}</div>
          <div v-if="problemDetail.resourceId" class="hg-ocid-line">
            <span class="hg-mono">{{ problemDetail.resourceId }}</span>
            <button type="button" class="hg-icon-btn" :aria-label="t('securityEvents.copy')" @click="copyText(problemDetail.resourceId)">
              <i class="i-mdi-content-copy" aria-hidden="true" />
            </button>
          </div>
        </div>

        <div v-if="problemDetail.description" class="hg-field">
          <strong>{{ t('securityEvents.cloudGuard.detailDesc') }}</strong>
          <p class="hg-sub-line">{{ problemDetail.description }}</p>
        </div>

        <div v-if="problemDetail.recommendation" class="hg-field">
          <strong>{{ t('securityEvents.cloudGuard.detailRecommendation') }}</strong>
          <div class="hg-alert warn">{{ problemDetail.recommendation }}</div>
        </div>

        <div v-if="Object.keys(problemDetail.additionalDetails || {}).length > 0" class="hg-field">
          <strong>{{ t('securityEvents.cloudGuard.detailMeta') }}</strong>
          <div class="hg-sub-form">
            <div v-for="(val, key) in problemDetail.additionalDetails" :key="key" class="hg-sub-line">
              <strong>{{ key }}:</strong> <span class="hg-mono">{{ val }}</span>
            </div>
          </div>
        </div>
        </template>
      </div>
    </el-drawer>

    <!-- Create Topic Drawer -->
    <el-drawer
      v-model="topicDialogOpen"
      :title="t('securityEvents.ons.dialogTopicTitle')"
      direction="rtl"
      size="min(480px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('securityEvents.ons.fieldTopicName') }}</span>
          <el-input
            v-model="topicForm.name"
            :placeholder="t('securityEvents.ons.fieldTopicNamePlaceholder')"
            :aria-invalid="topicNameInvalid"
          />
          <small v-if="topicNameInvalid" class="hg-field-err">{{ t('securityEvents.ons.validateTopicName') }}</small>
        </label>
        <label class="hg-field">
          <span>{{ t('securityEvents.ons.fieldTopicDesc') }}</span>
          <el-input v-model="topicForm.description" />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="topicDialogOpen = false">{{ t('securityEvents.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="topicSubmitting" @click="submitCreateTopic">
            {{ t('securityEvents.confirm') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Add Subscription Drawer -->
    <el-drawer
      v-model="subDialogOpen"
      :title="t('securityEvents.ons.dialogSubTitle')"
      direction="rtl"
      size="min(520px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('securityEvents.ons.fieldProtocol') }}</span>
          <el-select v-model="subForm.protocol" class="hg-full-w">
            <el-option value="EMAIL" :label="t('securityEvents.ons.protoEmail')" />
            <el-option value="CUSTOM_HTTPS" :label="t('securityEvents.ons.protoHttps')" />
            <el-option value="SLACK" :label="t('securityEvents.ons.protoSlack')" />
            <el-option value="PAGERDUTY" :label="t('securityEvents.ons.protoPagerDuty')" />
          </el-select>
        </label>

        <label class="hg-field">
          <span class="hg-field-head">
            <span>{{ t('securityEvents.ons.fieldEndpoint') }}</span>
            <GovernanceHintButton
              :title="t('securityEvents.antiLinkWarnTitle')"
              :text="t('securityEvents.antiLinkWarnDesc')"
              variant="warn"
              size="sm"
              placement="bottom-start"
            />
          </span>
          <el-input
            v-model="subForm.endpoint"
            :placeholder="subForm.protocol === 'EMAIL'
              ? t('securityEvents.ons.fieldEndpointEmailPlaceholder')
              : t('securityEvents.ons.fieldEndpointHttpsPlaceholder')"
            :aria-invalid="subEndpointInvalid"
          />
          <small v-if="subEndpointInvalid" class="hg-field-err">{{ t('securityEvents.ons.validateEndpoint') }}</small>
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="subDialogOpen = false">{{ t('securityEvents.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="subSubmitting" @click="submitCreateSub">
            {{ t('securityEvents.confirm') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Publish Test Message Drawer -->
    <el-drawer
      v-model="publishDialogOpen"
      :title="t('securityEvents.ons.dialogPublishTitle')"
      direction="rtl"
      size="min(500px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('securityEvents.ons.fieldMsgTitle') }}</span>
          <el-input v-model="publishForm.title" />
        </label>
        <label class="hg-field">
          <span>{{ t('securityEvents.ons.fieldMsgBody') }}</span>
          <el-input v-model="publishForm.body" type="textarea" :rows="4" />
        </label>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="publishDialogOpen = false">{{ t('securityEvents.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="publishSubmitting" @click="submitPublish">
            {{ t('securityEvents.confirm') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Create Event Rule Drawer -->
    <el-drawer
      v-model="ruleDialogOpen"
      :title="t('securityEvents.events.dialogCreateTitle')"
      direction="rtl"
      size="min(560px, 100vw)"
      append-to-body
      destroy-on-close
    >
      <div class="hg-form">
        <label class="hg-field">
          <span>{{ t('securityEvents.events.fieldName') }}</span>
          <el-input
            v-model="ruleForm.displayName"
            :placeholder="t('securityEvents.events.fieldNamePlaceholder')"
            :aria-invalid="ruleNameInvalid"
          />
          <small v-if="ruleNameInvalid" class="hg-field-err">{{ t('securityEvents.events.validateName') }}</small>
        </label>

        <label class="hg-field">
          <span>{{ t('securityEvents.events.fieldDesc') }}</span>
          <el-input v-model="ruleForm.description" />
        </label>

        <label class="hg-field">
          <span>{{ t('securityEvents.events.fieldTemplate') }}</span>
          <el-select v-model="ruleForm.templateKey" class="hg-full-w" @change="handleTemplateSelect">
            <el-option
              v-for="tpl in eventsOverview?.templates || []"
              :key="tpl.key"
              :value="tpl.key"
              :label="isEn ? tpl.labelEn : tpl.labelZh"
            />
            <el-option value="CUSTOM" :label="t('securityEvents.events.tplCustom')" />
          </el-select>
        </label>

        <label class="hg-field">
          <span>{{ t('securityEvents.events.fieldCondition') }}</span>
          <el-input
            v-model="ruleForm.condition"
            type="textarea"
            :rows="3"
            :readonly="ruleForm.templateKey !== 'CUSTOM'"
            class="hg-mono"
          />
        </label>

        <label class="hg-field">
          <span>{{ t('securityEvents.events.fieldTopic') }}</span>
          <el-select
            v-model="ruleForm.topicId"
            class="hg-full-w"
            :placeholder="t('securityEvents.events.fieldTopicPlaceholder')"
            :aria-invalid="ruleTopicInvalid"
          >
            <el-option
              v-for="tp in onsOverview?.topics || []"
              :key="tp.topicId"
              :value="tp.topicId"
              :label="tp.name"
            />
          </el-select>
          <small v-if="ruleTopicInvalid" class="hg-field-err">{{ t('securityEvents.events.validateTopic') }}</small>
        </label>

        <el-checkbox v-model="ruleForm.isEnabled">
          {{ t('securityEvents.events.fieldEnabled') }}
        </el-checkbox>
      </div>
      <template #footer>
        <div class="hg-drawer-footer">
          <button type="button" class="hg-btn" @click="ruleDialogOpen = false">{{ t('securityEvents.cancel') }}</button>
          <button type="button" class="hg-btn hg-btn-primary" :disabled="ruleSubmitting" @click="submitCreateRule">
            {{ t('securityEvents.save') }}
          </button>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss" src="./health-guard.scss" />
