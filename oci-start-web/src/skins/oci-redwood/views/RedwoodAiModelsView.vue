<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import { useAiModelsData } from '@/views/ai/useAiModelsData'
import {
  addAiModelConfig,
  aiModelsError,
  deleteAiModelConfig,
  isAiModelsWriteUncertain,
  setAiModelConfigEnabled,
  setAllAiModelConfigsEnabled,
  type AiModelConfig,
  type AiModelTenant,
  type AvailableAiModel,
} from '@/api/aiModels'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type Action =
  | { kind: 'add'; model: AvailableAiModel; tenant: AiModelTenant }
  | { kind: 'toggle'; config: AiModelConfig; enabled: boolean }
  | { kind: 'delete'; config: AiModelConfig }
  | { kind: 'batch'; enabled: boolean; count: number }

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const {
  tenantId,
  filterByTenant,
  selectedTenant,
  tenants,
  models,
  configs,
  visibleConfigs,
  isModelConfigured,
  loadTenants,
  loadModels,
  loadConfigs,
  refreshAll,
  cancelReads,
} = useAiModelsData({ preserveExternalTenant: true })

const modelSearch = ref('')
const providerFilter = ref('ALL')
const configSearch = ref('')
const configStatusFilter = ref<'ALL' | 'ENABLED' | 'DISABLED'>('ALL')
const catalogPage = ref(1)
const configuredPage = ref(1)
const PAGE_SIZE = 8

const action = shallowRef<Action | null>(null)
const actionState = ref<'idle' | 'pending' | 'failed' | 'uncertain' | 'saved'>('idle')
const actionProblem = shallowRef<ReturnType<typeof aiModelsError> | null>(null)
const actionReceipt = shallowRef<{ key: string; count: number } | null>(null)
const unverifiedConfigs = ref(false)
let disposed = false
let actionSequence = 0

const topbarPreferredId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})
const hasTopbarScope = computed(() => Boolean(topbarPreferredId.value))

const sortedTenants = computed(() =>
  [...tenants.rows].sort((a, b) => tenantName(a).localeCompare(tenantName(b), locale.value)),
)

const supportedAiTenantMap = computed(() => {
  const map = new Map<string, AiModelTenant>()
  for (const row of tenants.rows) map.set(row.id, row)
  return map
})

const isActiveTenantAiSupported = computed(() => {
  if (!tenantId.value || !tenants.loaded) return true
  return supportedAiTenantMap.value.has(tenantId.value)
})

const accountSupportedAiRegions = computed(() => {
  if (!scope.activeAccountId || !tenants.loaded) return []
  const candidates = scope.activeAccountRegions.length
    ? scope.activeAccountRegions
    : scope.activeAccount
      ? [scope.activeAccount]
      : []
  const seen = new Set<string>()
  const out: Array<{ id: string; label: string }> = []
  for (const reg of candidates) {
    if (!reg.id || seen.has(reg.id)) continue
    const aiRow = supportedAiTenantMap.value.get(reg.id)
    if (aiRow) {
      seen.add(reg.id)
      out.push({ id: reg.id, label: reg.region || aiRow.name })
    }
  }
  return out
})

const activeTenantTitle = computed(() => {
  if (hasTopbarScope.value && scope.activeAccount) return accountDisplayName(scope.activeAccount)
  if (selectedTenant.value) return tenantName(selectedTenant.value)
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return tenantId.value ? `#${tenantId.value}` : ''
})

const activeTenantRegion = computed(() => {
  if (hasTopbarScope.value) return scope.activeRegion?.region || scope.activeAccount?.region || ''
  return ''
})

const providers = computed(() => {
  const set = new Set<string>()
  for (const row of models.rows) {
    if (row.provider) set.add(row.provider)
  }
  return Array.from(set).sort()
})

const filteredCatalog = computed(() => {
  const q = modelSearch.value.trim().toLowerCase()
  return models.rows.filter(row => {
    if (providerFilter.value !== 'ALL' && row.provider !== providerFilter.value) return false
    if (!q) return true
    return `${row.name} ${row.modelName} ${row.id} ${row.provider} ${row.description}`.toLowerCase().includes(q)
  })
})

const catalogTotalPages = computed(() => Math.max(1, Math.ceil(filteredCatalog.value.length / PAGE_SIZE)))
const pagedCatalog = computed(() => {
  const p = Math.min(Math.max(1, catalogPage.value), catalogTotalPages.value)
  return filteredCatalog.value.slice((p - 1) * PAGE_SIZE, p * PAGE_SIZE)
})

const filteredConfigured = computed(() => {
  const q = configSearch.value.trim().toLowerCase()
  return visibleConfigs.value.filter(row => {
    if (configStatusFilter.value === 'ENABLED' && row.enabled !== true) return false
    if (configStatusFilter.value === 'DISABLED' && row.enabled !== false) return false
    if (!q) return true
    return `${row.modelName} ${row.modelId} ${row.provider} ${configTenant(row)}`.toLowerCase().includes(q)
  })
})

const configuredTotalPages = computed(() => Math.max(1, Math.ceil(filteredConfigured.value.length / PAGE_SIZE)))
const pagedConfigured = computed(() => {
  const p = Math.min(Math.max(1, configuredPage.value), configuredTotalPages.value)
  return filteredConfigured.value.slice((p - 1) * PAGE_SIZE, p * PAGE_SIZE)
})

const enabledConfigCount = computed(() => visibleConfigs.value.filter(row => row.enabled === true).length)
const busy = computed(() => actionState.value === 'pending')
const configsReady = computed(() => configs.loaded && !configs.loading && !configs.problem && !unverifiedConfigs.value)
const writeLocked = computed(() => busy.value || tenants.loading || !configsReady.value)
const refreshing = computed(() => tenants.loading || models.loading || configs.loading)
const canEnableAll = computed(() => configs.rows.some(row => row.enabled !== true))
const canDisableAll = computed(() => configs.rows.some(row => row.enabled !== false))

const actionKind = computed(() => {
  const current = action.value
  if (!current) return ''
  return current.kind === 'toggle'
    ? current.enabled ? 'enable' : 'disable'
    : current.kind === 'batch'
      ? current.enabled ? 'enableAll' : 'disableAll'
      : current.kind
})
const actionTitle = computed(() => (actionKind.value ? t(`aiModels.${actionKind.value}Title`) : ''))
const actionHint = computed(() => {
  if (!action.value) return ''
  return action.value.kind === 'batch'
    ? t(action.value.enabled ? 'aiModels.batchEnableHint' : 'aiModels.batchDisableHint')
    : t(`aiModels.${actionKind.value}Hint`)
})
const needsInspection = computed(
  () => actionState.value === 'uncertain' || actionState.value === 'saved' || ['alreadyConfigured', 'configMissing'].includes(actionProblem.value?.key || ''),
)

function number(value: number) {
  return new Intl.NumberFormat(locale.value).format(value)
}
function errorText(cause: unknown) {
  const err = aiModelsError(cause)
  return err.detail || t(`aiModels.errors.${err.key}`)
}
function tenantName(row: AiModelTenant) {
  return row.name || t('aiModels.tenantId', { id: row.id })
}
function modelName(row: AvailableAiModel) {
  return row.name || row.modelName || row.id
}
function configName(row: AiModelConfig) {
  return row.modelName || row.modelId || t('aiModels.unknown')
}
function configTenant(row: AiModelConfig) {
  const known = tenants.rows.find(item => item.id === row.tenantId)
  if (known) return tenantName(known)
  const parts = [row.userName, row.region].filter(Boolean)
  return parts.length ? parts.join(' · ') : row.tenantId ? t('aiModels.tenantId', { id: row.tenantId }) : t('aiModels.unknown')
}

function openAction(value: Action, immediate = false) {
  if (writeLocked.value) return
  actionSequence++
  action.value = value
  actionState.value = 'idle'
  actionProblem.value = null
  actionReceipt.value = null
  if (immediate) void submitAction()
}

function addModel(model: AvailableAiModel) {
  const currentTenant = selectedTenant.value || (tenantId.value ? { id: tenantId.value, name: activeTenantTitle.value } : null)
  if (!currentTenant || models.loading || models.problem || !models.loaded || isModelConfigured(model.id)) return
  if (model.tenantId !== tenantId.value) return
  openAction({ kind: 'add', model: { ...model }, tenant: { ...currentTenant } }, true)
}

function toggleConfig(cfg: AiModelConfig) {
  openAction({ kind: 'toggle', config: { ...cfg }, enabled: cfg.enabled !== true }, true)
}
function confirmDelete(cfg: AiModelConfig) {
  openAction({ kind: 'delete', config: { ...cfg } })
}
function confirmBatch(enabledFlag: boolean) {
  if (!configs.rows.length || (enabledFlag ? !canEnableAll.value : !canDisableAll.value)) return
  openAction({ kind: 'batch', enabled: enabledFlag, count: configs.rows.length })
}
function closeAction() {
  if (busy.value) return
  actionSequence++
  action.value = null
  actionReceipt.value = null
}
function inspectLatest() {
  closeAction()
  void loadConfigs()
}

async function submitAction() {
  const target = action.value
  if (!target || busy.value || needsInspection.value) return
  const sequence = ++actionSequence
  const interruptedModels = models.loading
  cancelReads()
  actionState.value = 'pending'
  actionProblem.value = null
  unverifiedConfigs.value = true
  try {
    let messageKey = ''
    let updatedCount = 0
    if (target.kind === 'add') {
      await addAiModelConfig({
        tenantId: target.tenant.id,
        modelId: target.model.id,
        modelName: modelName(target.model),
        provider: target.model.provider,
        userName: target.model.userName || '',
      })
      messageKey = 'addedSuccess'
    } else if (target.kind === 'toggle') {
      await setAiModelConfigEnabled(target.config.id, target.enabled)
      messageKey = target.enabled ? 'enabledSuccess' : 'disabledSuccess'
    } else if (target.kind === 'delete') {
      await deleteAiModelConfig(target.config.id)
      messageKey = 'deletedSuccess'
    } else {
      const result = await setAllAiModelConfigsEnabled(target.enabled)
      updatedCount = result.updatedCount
      messageKey = target.enabled ? 'batchEnabledSuccess' : 'batchDisabledSuccess'
    }
    if (disposed || sequence !== actionSequence) return
    actionReceipt.value = { key: messageKey, count: updatedCount }
    const refreshed = await loadConfigs()
    if (disposed || sequence !== actionSequence) return
    if (!refreshed) {
      actionState.value = 'saved'
      return
    }
    actionState.value = 'idle'
    closeAction()
    ElMessage.success(t(`aiModels.${messageKey}`, { count: number(updatedCount) }))
  } catch (cause) {
    if (disposed || sequence !== actionSequence) return
    actionProblem.value = aiModelsError(cause)
    actionState.value = isAiModelsWriteUncertain(cause) ? 'uncertain' : 'failed'
  } finally {
    if (!disposed && interruptedModels && tenantId.value && !models.loading) void loadModels()
    if (!disposed && sequence === actionSequence && actionState.value === 'pending') actionState.value = 'idle'
  }
}

function switchToSupportedRegion(regionId: string) {
  if (!scope.activeAccountId || !regionId) return
  scope.selectRegion(regionId)
  void router.push({
    path: route.path,
    query: { ...route.query, tenantId: regionId, cloudType: '1' },
  })
}

function syncTenantFromTopbar(preferred = topbarPreferredId.value, previous?: string) {
  if (!preferred) {
    if (previous) {
      tenantId.value = ''
      filterByTenant.value = false
    }
    return
  }
  filterByTenant.value = true
  if (scope.activeAccountId) void scope.loadRegions(scope.activeAccountId)
  if (tenantId.value !== preferred) tenantId.value = preferred
}

function guardLeaving() {
  if (!busy.value) return true
  ElMessage.warning(t('aiModels.busyLeave'))
  return false
}

function beforeUnload(event: BeforeUnloadEvent) {
  if (busy.value) {
    event.preventDefault()
    event.returnValue = ''
  }
}

watch(topbarPreferredId, (next, prev) => {
  syncTenantFromTopbar(next, prev)
}, { immediate: true })

watch([modelSearch, providerFilter, tenantId], () => { catalogPage.value = 1 })
watch([configSearch, configStatusFilter, filterByTenant, tenantId], () => { configuredPage.value = 1 })
watch(() => configs.rows, () => { unverifiedConfigs.value = false }, { flush: 'sync' })

onBeforeRouteLeave(guardLeaving)
onBeforeRouteUpdate(guardLeaving)

onMounted(() => {
  window.addEventListener('beforeunload', beforeUnload)
  syncTenantFromTopbar()
})
onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('beforeunload', beforeUnload)
})
</script>

<template>
  <div class="rw-ai-wrap">
    <!-- Resource Banner -->
    <header class="rw-ai-banner">
      <div class="rw-ai-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-brain" />
        </div>
        <div>
          <h1>{{ t('redwood.nav.aiModels') }}</h1>
          <p class="rw-ai-sub">
            <span>{{ isEn ? 'Discover cloud Generative AI models for the active tenancy and manage enabled inference endpoints.' : '同步当前租户的云端生成式 AI 模型目录，一键接入并统一启停模型配置。' }}</span>
            <span v-if="activeTenantTitle" class="rw-meta-chip rw-mono">
              <i class="i-mdi-link-variant" aria-hidden="true" />
              {{ activeTenantTitle }}<template v-if="activeTenantRegion"> · {{ activeTenantRegion }}</template>
            </span>
          </p>
        </div>
      </div>

      <div class="rw-ai-actions" data-page-error-anchor>
        <el-select
          v-if="!hasTopbarScope"
          v-model="tenantId"
          class="rw-ai-tenant-select"
          clearable
          filterable
          :disabled="busy || tenants.loading"
          :loading="tenants.loading"
          :placeholder="t('aiModels.selectTenant')"
          :no-data-text="t('aiModels.noTenants')"
        >
          <el-option v-for="row in sortedTenants" :key="row.id" :value="row.id" :label="tenantName(row)" />
        </el-select>
        <button type="button" class="rw-btn rw-btn-sm" :disabled="writeLocked || !canEnableAll" @click="confirmBatch(true)">
          <i class="i-mdi-play-circle-outline" aria-hidden="true" />
          <span>{{ t('aiModels.enableAll') }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm" :disabled="writeLocked || !canDisableAll" @click="confirmBatch(false)">
          <i class="i-mdi-pause-circle-outline" aria-hidden="true" />
          <span>{{ t('aiModels.disableAll') }}</span>
        </button>
        <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="busy" @click="refreshAll">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': refreshing }" aria-hidden="true" />
          <span>{{ t('aiModels.refresh') }}</span>
        </button>
      </div>
    </header>

    <PageErrorNotice v-if="tenants.problem">
      <span>{{ errorText(tenants.problem) }}</span>
      <GhostBtn :disabled="busy" :loading="tenants.loading" @click="loadTenants">{{ t('aiModels.reloadTenants') }}</GhostBtn>
    </PageErrorNotice>

    <!-- KPI Strip -->
    <section class="rw-kpi-grid" aria-label="AI models summary">
      <article class="rw-kpi-card rw-kpi-pine">
        <div class="rw-kpi-label">{{ t('aiModels.available') }}</div>
        <div class="rw-kpi-value rw-mono">{{ tenantId ? (models.loaded ? models.rows.length : '—') : '—' }}</div>
        <div class="rw-kpi-sub">{{ tenantId ? (isEn ? 'Returned by active tenant region' : '当前选中租户可用云端模型') : (isEn ? 'Select a tenant first' : '请在顶栏或上方选择租户') }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-neutral">
        <div class="rw-kpi-label">{{ t('aiModels.configured') }}</div>
        <div class="rw-kpi-value rw-mono">{{ configs.loaded ? visibleConfigs.length : '—' }}</div>
        <div class="rw-kpi-sub">{{ filterByTenant && tenantId ? (isEn ? `Scoped to tenant · ${configs.rows.length} total` : `当前租户 · 全站共 ${configs.rows.length} 个`) : (isEn ? 'Across all managed tenants' : '全站已接入模型总数') }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-ok">
        <div class="rw-kpi-label">{{ t('aiModels.enabled') }}</div>
        <div class="rw-kpi-value rw-mono">{{ configs.loaded ? enabledConfigCount : '—' }}</div>
        <div class="rw-kpi-sub">{{ isEn ? 'Active for AI chat & API' : '可用于 AI 对话与接口调用' }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-warn">
        <div class="rw-kpi-label">{{ t('aiModels.provider') }}</div>
        <div class="rw-kpi-value rw-mono">{{ providers.length }}</div>
        <div class="rw-kpi-sub">{{ providers.length ? providers.slice(0, 3).join(' · ') : '—' }}</div>
      </article>
    </section>

    <!-- Split Workspace -->
    <div class="rw-ai-split">
      <!-- Left: Available Cloud Models -->
      <section class="rw-card" :aria-busy="models.loading" v-loading="models.loading">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ t('aiModels.available') }}</h3>
            <span class="rw-count-badge rw-mono">{{ filteredCatalog.length }}</span>
          </div>
          <div class="rw-head-tools">
            <div class="rw-search-box">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input v-model="modelSearch" type="search" :placeholder="isEn ? 'Search model or ID…' : '搜索模型名或 OCID…'" />
            </div>
            <button type="button" class="rw-icon-act" :disabled="busy || !tenantId || models.loading" :title="t('aiModels.refreshModels')" @click="loadModels">
              <i class="i-mdi-refresh" :class="{ 'rw-spin': models.loading }" aria-hidden="true" />
            </button>
          </div>
        </div>

        <div v-if="providers.length > 1" class="rw-chip-bar">
          <button type="button" class="rw-chip" :class="{ active: providerFilter === 'ALL' }" @click="providerFilter = 'ALL'">
            {{ isEn ? 'All' : '全部厂商' }}
          </button>
          <button
            v-for="prov in providers"
            :key="prov"
            type="button"
            class="rw-chip"
            :class="{ active: providerFilter === prov }"
            @click="providerFilter = prov"
          >
            {{ prov }}
          </button>
        </div>

        <PageErrorNotice v-if="models.problem" class="rw-pane-err">
          <span>{{ errorText(models.problem) }}</span>
          <GhostBtn :disabled="busy" :loading="models.loading" @click="loadModels">{{ t('aiModels.retry') }}</GhostBtn>
        </PageErrorNotice>

        <div v-if="!tenantId" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-domain rw-empty-ic" aria-hidden="true" />
          <span>{{ t('aiModels.chooseTenant') }}</span>
        </div>
        <div v-else-if="hasTopbarScope && tenants.loaded && !isActiveTenantAiSupported" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-earth-off rw-empty-ic" aria-hidden="true" />
          <strong class="rw-unsupported-title">
            {{ isEn
              ? `Current region (${activeTenantRegion || activeTenantTitle}) does not support OCI Generative AI`
              : `当前区域（${activeTenantRegion || activeTenantTitle}）暂不支持 OCI 生成式 AI 服务` }}
          </strong>
          <span class="rw-unsupported-hint">
            {{ isEn
              ? 'Supported regions: us-ashburn-1, us-chicago-1, us-phoenix-1, ap-osaka-1.'
              : '目前支持区域：阿什本 (us-ashburn-1)、芝加哥 (us-chicago-1)、凤凰城 (us-phoenix-1)、大阪 (ap-osaka-1)。' }}
          </span>
          <div v-if="accountSupportedAiRegions.length" class="rw-jump-regions">
            <button
              v-for="reg in accountSupportedAiRegions"
              :key="reg.id"
              type="button"
              class="rw-btn rw-btn-xs rw-btn-pine-outline"
              @click="switchToSupportedRegion(reg.id)"
            >
              <i class="i-mdi-swap-horizontal" aria-hidden="true" />
              <span>{{ isEn ? `Switch to ${reg.label}` : `切换至 ${reg.label}` }}</span>
            </button>
          </div>
        </div>
        <div v-else-if="models.loading && !models.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('aiModels.loading') }}</div>
        <div v-else-if="!pagedCatalog.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-robot-off-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('aiModels.noModels') }}</span>
        </div>
        <div v-else class="rw-model-list">
          <article v-for="row in pagedCatalog" :key="row.id" class="rw-model-row">
            <div class="rw-model-main">
              <div class="rw-model-top">
                <strong class="rw-model-name">{{ modelName(row) }}</strong>
                <span v-if="row.provider" class="rw-pill">{{ row.provider }}</span>
              </div>
              <div class="rw-model-id"><RedwoodCopyValue :value="row.id" /></div>
              <p v-if="row.description" class="rw-model-desc">{{ row.description }}</p>
            </div>
            <div class="rw-model-act">
              <span v-if="isModelConfigured(row.id)" class="rw-status-tag ok">
                <i class="i-mdi-check-circle-outline" aria-hidden="true" />
                {{ t('aiModels.added') }}
              </span>
              <button
                v-else
                type="button"
                class="rw-btn rw-btn-xs rw-btn-pine-outline"
                :disabled="writeLocked || models.loading || !!models.problem"
                @click="addModel(row)"
              >
                <i class="i-mdi-plus" aria-hidden="true" />
                <span>{{ t('aiModels.add') }}</span>
              </button>
            </div>
          </article>
        </div>

        <div class="rw-pager-bar">
          <span class="rw-muted rw-mono">{{ isEn ? `Page ${catalogPage} / ${catalogTotalPages}` : `第 ${catalogPage} / ${catalogTotalPages} 页` }}</span>
          <div class="rw-pager-nav">
            <button type="button" class="rw-pager-btn" :disabled="catalogPage <= 1" @click="catalogPage--">
              <i class="i-mdi-chevron-left" aria-hidden="true" /><span>{{ t('redwood.prevPage') }}</span>
            </button>
            <button type="button" class="rw-pager-btn" :disabled="catalogPage >= catalogTotalPages" @click="catalogPage++">
              <span>{{ t('redwood.nextPage') }}</span><i class="i-mdi-chevron-right" aria-hidden="true" />
            </button>
          </div>
        </div>
      </section>

      <!-- Right: Configured Models -->
      <section class="rw-card" :aria-busy="configs.loading">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ t('aiModels.configured') }}</h3>
            <span class="rw-count-badge rw-mono">{{ filteredConfigured.length }}</span>
          </div>
          <div class="rw-head-tools">
            <label v-if="tenantId" class="rw-inline-check">
              <input v-model="filterByTenant" type="checkbox" :disabled="busy" />
              <span>{{ t('aiModels.filterTenant') }}</span>
            </label>
            <div class="rw-search-box">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input v-model="configSearch" type="search" :placeholder="isEn ? 'Search configured…' : '搜索已接入模型…'" />
            </div>
            <button type="button" class="rw-icon-act" :disabled="busy || configs.loading" :title="t('aiModels.refreshConfigs')" @click="loadConfigs">
              <i class="i-mdi-refresh" :class="{ 'rw-spin': configs.loading }" aria-hidden="true" />
            </button>
          </div>
        </div>

        <div class="rw-chip-bar">
          <button type="button" class="rw-chip" :class="{ active: configStatusFilter === 'ALL' }" @click="configStatusFilter = 'ALL'">
            {{ isEn ? 'All' : '全部状态' }}
          </button>
          <button type="button" class="rw-chip" :class="{ active: configStatusFilter === 'ENABLED' }" @click="configStatusFilter = 'ENABLED'">
            {{ t('aiModels.enabled') }}
          </button>
          <button type="button" class="rw-chip" :class="{ active: configStatusFilter === 'DISABLED' }" @click="configStatusFilter = 'DISABLED'">
            {{ t('aiModels.disabled') }}
          </button>
        </div>

        <PageErrorNotice v-if="configs.problem" class="rw-pane-err">
          <span>{{ errorText(configs.problem) }}</span>
          <GhostBtn :disabled="busy" :loading="configs.loading" @click="loadConfigs">{{ t('aiModels.retry') }}</GhostBtn>
        </PageErrorNotice>

        <div v-if="configs.loading && !configs.rows.length" class="rw-sub-empty rw-empty-lg">{{ t('aiModels.loading') }}</div>
        <div v-else-if="!pagedConfigured.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-cube-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ filterByTenant && tenantId ? t('aiModels.noTenantConfigs') : t('aiModels.noConfigs') }}</span>
          <button v-if="filterByTenant && tenantId && configs.rows.length" type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" @click="filterByTenant = false">
            {{ isEn ? 'View all tenants' : '查看全部租户配置' }}
          </button>
        </div>
        <div v-else class="rw-model-list">
          <article v-for="row in pagedConfigured" :key="row.id" class="rw-model-row">
            <div class="rw-model-main">
              <div class="rw-model-top">
                <strong class="rw-model-name">{{ configName(row) }}</strong>
                <span class="rw-status-tag" :class="row.enabled === true ? 'ok' : row.enabled === false ? 'neutral' : 'warn'">
                  <span class="rw-dot" aria-hidden="true" />
                  {{ t(row.enabled === true ? 'aiModels.enabled' : row.enabled === false ? 'aiModels.disabled' : 'aiModels.statusUnknown') }}
                </span>
              </div>
              <div class="rw-model-meta">
                <span>{{ configTenant(row) }}</span>
                <span v-if="row.provider" class="rw-pill">{{ row.provider }}</span>
              </div>
              <div v-if="row.modelId" class="rw-model-id"><RedwoodCopyValue :value="row.modelId" /></div>
            </div>
            <div class="rw-model-act">
              <button type="button" class="rw-btn rw-btn-xs" :disabled="writeLocked" @click="toggleConfig(row)">
                <i :class="row.enabled === true ? 'i-mdi-pause-circle-outline' : 'i-mdi-play-circle-outline'" aria-hidden="true" />
                <span>{{ t(row.enabled === true ? 'aiModels.disable' : 'aiModels.enable') }}</span>
              </button>
              <button type="button" class="rw-btn rw-btn-xs rw-btn-danger-outline" :disabled="writeLocked" @click="confirmDelete(row)">
                <i class="i-mdi-trash-can-outline" aria-hidden="true" />
              </button>
            </div>
          </article>
        </div>

        <div class="rw-pager-bar">
          <span class="rw-muted rw-mono">{{ isEn ? `Page ${configuredPage} / ${configuredTotalPages}` : `第 ${configuredPage} / ${configuredTotalPages} 页` }}</span>
          <div class="rw-pager-nav">
            <button type="button" class="rw-pager-btn" :disabled="configuredPage <= 1" @click="configuredPage--">
              <i class="i-mdi-chevron-left" aria-hidden="true" /><span>{{ t('redwood.prevPage') }}</span>
            </button>
            <button type="button" class="rw-pager-btn" :disabled="configuredPage >= configuredTotalPages" @click="configuredPage++">
              <span>{{ t('redwood.nextPage') }}</span><i class="i-mdi-chevron-right" aria-hidden="true" />
            </button>
          </div>
        </div>
      </section>
    </div>

    <el-dialog
      :model-value="!!action"
      :title="actionTitle"
      width="500px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="!busy"
      :show-close="!busy"
      @update:model-value="!$event && closeAction()"
    >
      <form v-if="action" id="rw-ai-action-form" class="rw-dialog-form" @submit.prevent="submitAction">
        <div v-if="action.kind === 'add'" class="rw-dialog-context rw-mono">
          <strong>{{ modelName(action.model) }}</strong>
          <span>{{ tenantName(action.tenant) }}</span>
        </div>
        <div v-else-if="action.kind !== 'batch'" class="rw-dialog-context rw-mono">
          <strong>{{ configName(action.config) }}</strong>
          <span>{{ configTenant(action.config) }}</span>
        </div>
        <p class="rw-dialog-hint">{{ actionHint }}</p>
        <p v-if="action.kind === 'batch'" class="rw-dialog-hint">{{ t('aiModels.batchCount', { count: number(action.count) }) }}</p>
        <PageErrorNotice v-if="actionProblem">{{ errorText(actionProblem) }}</PageErrorNotice>
        <p v-if="actionState === 'uncertain' || actionState === 'saved'" class="rw-dialog-warn" role="status">
          {{ t(actionState === 'saved' ? 'aiModels.refreshAfterSave' : 'aiModels.uncertain') }}
        </p>
      </form>
      <template #footer>
        <GhostBtn :disabled="busy" @click="closeAction">{{ t(needsInspection || actionState === 'failed' ? 'aiModels.close' : 'aiModels.cancel') }}</GhostBtn>
        <GhostBtn v-if="needsInspection" @click="inspectLatest">{{ t('aiModels.inspect') }}</GhostBtn>
        <PrimaryBtn v-else type="submit" form="rw-ai-action-form" :loading="busy">
          {{ t(action?.kind === 'delete' ? 'aiModels.confirmDelete' : actionState === 'failed' ? 'aiModels.retryAction' : 'aiModels.confirm') }}
        </PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.rw-ai-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-ai-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-ai-title-group { display: flex; align-items: center; gap: 14px; min-width: 0; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-ai-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-ai-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-meta-chip {
  display: inline-flex; align-items: center; gap: 4px; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-ai-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-ai-tenant-select { width: 220px; }

.rw-kpi-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.rw-kpi-card {
  padding: 14px 16px; border: 1px solid var(--rw-border);
  border-radius: 4px; background: var(--rw-surface); display: flex; flex-direction: column; gap: 6px;
}
.rw-kpi-label { font-size: 12px; font-weight: 600; color: var(--rw-text-muted); }
.rw-kpi-value { font-size: 22px; font-weight: 700; color: var(--rw-text); line-height: 1.2; }
.rw-kpi-sub { font-size: 12px; color: var(--rw-text-muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

.rw-ai-split { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; align-items: stretch; }
.rw-card {
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
  display: flex; flex-direction: column; min-width: 0; overflow: hidden;
}
.rw-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-count-badge { padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600; }
.rw-head-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-inline-check { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--rw-text-2); cursor: pointer; user-select: none; }
.rw-inline-check input { accent-color: var(--rw-pine); cursor: pointer; }

.rw-search-box {
  display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 150px; outline: none; }

.rw-chip-bar { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; padding: 9px 16px; border-bottom: 1px solid var(--rw-divider); }
.rw-chip {
  height: 24px; padding: 0 9px; border: 1px solid var(--rw-border); border-radius: 999px;
  background: var(--rw-surface); color: var(--rw-text-2); font-size: 11.5px; font-weight: 600; cursor: pointer;
}
.rw-chip.active { border-color: var(--rw-pine); background: var(--rw-pine-bg); color: var(--rw-pine); }

.rw-pane-err { margin: 10px 16px; }
.rw-model-list { flex: 1; display: flex; flex-direction: column; }
.rw-model-row {
  display: flex; align-items: flex-start; justify-content: space-between; gap: 12px;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider);
}
.rw-model-row:hover { background: var(--rw-hover); }
.rw-model-main { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 5px; }
.rw-model-top { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-model-name { font-size: 13.5px; font-weight: 600; color: var(--rw-text); word-break: break-word; }
.rw-model-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; color: var(--rw-text-2); }
.rw-model-id { font-size: 11.5px; color: var(--rw-text-muted); max-width: 100%; overflow: hidden; }
.rw-model-desc { margin: 0; font-size: 12px; color: var(--rw-text-muted); line-height: 1.5; }
.rw-model-act { display: inline-flex; align-items: center; gap: 6px; flex: none; }

.rw-pill {
  display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600;
  border: 1px solid var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2);
}
.rw-status-tag {
  display: inline-flex; align-items: center; gap: 5px; padding: 2px 8px; border-radius: 999px; font-size: 11.5px; font-weight: 600;
  border: 1px solid var(--rw-border); background: var(--rw-banner); color: var(--rw-text-2);
}
.rw-status-tag.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }
.rw-status-tag.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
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
.rw-btn-pine-outline { border-color: var(--rw-pine-border); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-btn-danger-outline { border-color: rgba(196, 54, 37, 0.35); color: #c43625; }
.rw-btn-danger-outline:hover:not(:disabled) { background: rgba(196, 54, 37, 0.08); border-color: #c43625; }

.rw-icon-act {
  width: 28px; height: 28px; display: grid; place-items: center;
  border: 0; border-radius: 4px; background: transparent; color: var(--rw-text-muted); cursor: pointer;
}
.rw-icon-act:hover:not(:disabled) { background: var(--rw-hover); color: var(--rw-text); }

.rw-pager-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding: 10px 16px; border-top: 1px solid var(--rw-divider); font-size: 12.5px; margin-top: auto;
}
.rw-pager-nav { display: inline-flex; align-items: center; gap: 6px; }
.rw-pager-btn {
  display: inline-flex; align-items: center; gap: 3px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text); font-size: 12.5px; cursor: pointer;
}
.rw-pager-btn:hover:not(:disabled) { border-color: var(--rw-pine); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-pager-btn:disabled { opacity: 0.45; cursor: not-allowed; }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; flex: 1; }
.rw-sub-empty-col { flex-direction: column; gap: 8px; text-align: center; }
.rw-empty-lg { padding: 48px 18px; }
.rw-empty-ic { font-size: 30px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-unsupported-title { font-size: 13.5px; font-weight: 600; color: var(--rw-text); }
.rw-unsupported-hint { font-size: 12px; color: var(--rw-text-muted); max-width: 420px; line-height: 1.5; }
.rw-jump-regions { display: flex; align-items: center; justify-content: center; gap: 8px; flex-wrap: wrap; margin-top: 4px; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-dialog-form { display: flex; flex-direction: column; gap: 12px; }
.rw-dialog-context {
  display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border-radius: 4px;
  background: var(--rw-banner); border: 1px solid var(--rw-border); font-size: 13px;
}
.rw-dialog-hint { margin: 0; font-size: 13px; color: var(--rw-text-2); line-height: 1.6; }
.rw-dialog-warn { margin: 0; font-size: 12.5px; color: #b45309; }

@media (max-width: 1120px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-ai-split { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
