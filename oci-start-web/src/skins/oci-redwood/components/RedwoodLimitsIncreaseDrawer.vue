<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { isCancel } from 'axios'
import {
  cancelOciLimitsIncreaseRequest,
  createOciLimitsIncreaseRequest,
  getOciLimitsIncreaseDetail,
  getOciLimitsIncreaseOverview,
  getOciLimitsIncreaseQuestions,
  type OciLimitsIncreaseDetail,
  type OciLimitsIncreaseOverview,
  type OciLimitsIncreaseQuestion,
  type OciLimitsIncreaseSummaryItem,
} from '@/api/ociLimitsIncrease'
import RedwoodCopyValue from './RedwoodCopyValue.vue'

interface LimitPreset {
  id: string
  serviceName: string
  limitName: string
  defaultValue: number
  isGlobal?: boolean
  zh: string
  en: string
  titleEn: string
}

const PRESETS: LimitPreset[] = [
  {
    id: 'regions',
    serviceName: 'regions',
    limitName: 'subscribed-region-count',
    defaultValue: 5,
    isGlobal: true,
    zh: '申请扩区（订阅区域上限）',
    en: 'Subscribed Region Count',
    titleEn: 'Subscribed Region Limit Increase',
  },
  {
    id: 'arm-a1',
    serviceName: 'compute',
    limitName: 'standard-a1-core-count',
    defaultValue: 8,
    zh: 'ARM A1 核心数',
    en: 'ARM A1 Cores',
    titleEn: 'ARM A1 Core Limit Increase',
  },
  {
    id: 'amd-e4',
    serviceName: 'compute',
    limitName: 'standard-e4-core-count',
    defaultValue: 8,
    zh: 'AMD E4 核心数',
    en: 'AMD E4 Cores',
    titleEn: 'AMD E4 Core Limit Increase',
  },
  {
    id: 'block-gb',
    serviceName: 'block-storage',
    limitName: 'total-storage-gb',
    defaultValue: 500,
    zh: '块存储总量 (GB)',
    en: 'Block Storage (GB)',
    titleEn: 'Block Storage Capacity Increase',
  },
  {
    id: 'reserved-ip',
    serviceName: 'vcn',
    limitName: 'reserved-public-ip-count',
    defaultValue: 5,
    zh: '保留公网 IP 数量',
    en: 'Reserved Public IPs',
    titleEn: 'Reserved Public IP Limit Increase',
  },
  {
    id: 'custom',
    serviceName: '',
    limitName: '',
    defaultValue: 5,
    zh: '自定义服务限额',
    en: 'Custom Limit',
    titleEn: 'Service Limit Increase Request',
  },
]

const REASON_TEMPLATES = [
  {
    id: 'dr',
    zh: '跨区容灾与高可用',
    en: 'Multi-region DR',
    text: 'We need additional subscribed regions to deploy multi-region disaster recovery and reduce latency for global production users.',
  },
  {
    id: 'expand',
    zh: '业务扩张就近接入',
    en: 'Geographic expansion',
    text: 'Our production workload is expanding geographically and requires additional cloud regions to serve customers locally with low latency.',
  },
  {
    id: 'env',
    zh: '生产与测试环境隔离',
    en: 'Prod/Staging isolation',
    text: 'We require higher service limits to separate staging and production infrastructure cleanly and ensure reliable capacity.',
  },
]

const props = withDefaults(defineProps<{
  modelValue: boolean
  tenantId: string
  tenantName?: string
  initialTab?: 'create' | 'history'
  initialPreset?: string
}>(), {
  tenantName: '',
  initialTab: 'create',
  initialPreset: 'regions',
})

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
  (e: 'submitted'): void
}>()

const { locale } = useI18n()
const isEn = computed(() => locale.value === 'en')

const visible = computed({
  get: () => props.modelValue,
  set: (v: boolean) => emit('update:modelValue', v),
})

const activeTab = ref<'create' | 'history'>('create')
const loading = ref(false)
const errorMsg = ref('')
const overview = ref<OciLimitsIncreaseOverview | null>(null)

const selectedPresetId = ref('regions')
const form = reactive({
  displayName: 'Subscribed Region Limit Increase',
  serviceName: 'regions',
  limitName: 'subscribed-region-count',
  region: '',
  scope: '',
  value: 5,
  justification: REASON_TEMPLATES[0]!.text,
})

const questionsLoading = ref(false)
const questions = ref<OciLimitsIncreaseQuestion[]>([])
const questionAnswers = reactive<Record<string, string>>({})

const submitting = ref(false)
const cancelingId = ref('')
const expandedDetailId = ref('')
const detailLoading = ref(false)
const detailCache = ref<Record<string, OciLimitsIncreaseDetail>>({})

let overviewController: AbortController | undefined
let overviewSeq = 0

const currentPreset = computed(() => PRESETS.find(p => p.id === selectedPresetId.value) || PRESETS[0]!)
const isGlobalRegionPreset = computed(
  () => form.serviceName.trim() === 'regions' && form.limitName.trim() === 'subscribed-region-count',
)

function applyPreset(presetId: string) {
  const preset = PRESETS.find(p => p.id === presetId) || PRESETS[0]!
  selectedPresetId.value = preset.id
  if (preset.id !== 'custom') {
    form.serviceName = preset.serviceName
    form.limitName = preset.limitName
    form.displayName = preset.titleEn
    if (preset.id === 'regions') {
      const currentLim = overview.value?.summary.currentRegionLimit
      const subCnt = overview.value?.summary.subscribedRegionCount || 1
      form.value = Math.max((currentLim ?? subCnt) + 2, 3)
      form.scope = ''
    } else {
      form.value = preset.defaultValue
    }
    void loadQuestions()
  } else {
    form.displayName = preset.titleEn
    questions.value = []
  }
}

async function loadOverview() {
  if (!props.tenantId) return
  overviewController?.abort()
  const ctrl = new AbortController()
  overviewController = ctrl
  const seq = ++overviewSeq
  loading.value = true
  errorMsg.value = ''
  try {
    const data = await getOciLimitsIncreaseOverview(props.tenantId, ctrl.signal)
    if (seq !== overviewSeq) return
    overview.value = data
    if (!form.region && data.homeRegion) {
      form.region = data.homeRegion
    }
    if (selectedPresetId.value === 'regions') {
      const base = data.summary.currentRegionLimit ?? data.summary.subscribedRegionCount ?? 1
      if (form.value <= base) {
        form.value = Math.max(base + 2, 3)
      }
    }
  } catch (err: unknown) {
    if (seq !== overviewSeq || isCancel(err)) return
    errorMsg.value = err instanceof Error ? err.message : (isEn.value ? 'Failed to load limits increase data' : '加载配额提额信息失败')
  } finally {
    if (seq === overviewSeq) loading.value = false
  }
}

async function loadQuestions() {
  if (!props.tenantId || !form.serviceName.trim()) {
    questions.value = []
    return
  }
  questionsLoading.value = true
  try {
    const res = await getOciLimitsIncreaseQuestions(
      props.tenantId,
      form.serviceName.trim(),
      form.limitName.trim() || undefined,
    )
    questions.value = res.questions || []
    for (const q of questions.value) {
      if (!(q.id in questionAnswers)) {
        questionAnswers[q.id] = ''
      }
    }
  } catch {
    questions.value = []
  } finally {
    questionsLoading.value = false
  }
}

async function submitRequest() {
  if (!props.tenantId || submitting.value) return
  if (!form.serviceName.trim() || !form.limitName.trim()) {
    ElMessage.warning(isEn.value ? 'Service name and limit name are required' : '请填写服务名称与限额名称')
    return
  }
  if (!form.value || form.value <= 0) {
    ElMessage.warning(isEn.value ? 'Target value must be greater than 0' : '申请的目标限额必须大于 0')
    return
  }
  if (!form.justification.trim()) {
    ElMessage.warning(isEn.value ? 'Please enter a justification' : '请填写申请理由（建议使用英文）')
    return
  }
  for (const q of questions.value) {
    if (q.isRequired && !(questionAnswers[q.id] || '').trim()) {
      ElMessage.warning(isEn.value ? `Please answer: ${q.questionText}` : `请填写必填问卷：${q.questionText}`)
      return
    }
  }

  const answers = questions.value
    .map(q => ({ id: q.id, answer: (questionAnswers[q.id] || '').trim() }))
    .filter(item => item.answer.length > 0)

  submitting.value = true
  try {
    await createOciLimitsIncreaseRequest({
      tenantId: props.tenantId,
      displayName: form.displayName.trim() || undefined,
      serviceName: form.serviceName.trim(),
      limitName: form.limitName.trim(),
      region: isGlobalRegionPreset.value ? (overview.value?.homeRegion || form.region || undefined) : (form.region || undefined),
      scope: form.scope.trim() || undefined,
      value: Number(form.value),
      justification: form.justification.trim(),
      questionnaireResponses: answers.length ? answers : undefined,
    })
    ElMessage.success(isEn.value ? 'Limit increase request submitted' : '扩区 / 提额申请已提交到云端审批队列')
    activeTab.value = 'history'
    emit('submitted')
    await loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Submission failed' : '提交申请失败'))
  } finally {
    submitting.value = false
  }
}

async function toggleDetail(item: OciLimitsIncreaseSummaryItem) {
  if (expandedDetailId.value === item.id) {
    expandedDetailId.value = ''
    return
  }
  expandedDetailId.value = item.id
  if (detailCache.value[item.id] || !props.tenantId) return
  detailLoading.value = true
  try {
    const detail = await getOciLimitsIncreaseDetail(props.tenantId, item.id)
    detailCache.value = { ...detailCache.value, [item.id]: detail }
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Failed to load detail' : '加载申请详情失败'))
  } finally {
    detailLoading.value = false
  }
}

async function handleCancelRequest(item: OciLimitsIncreaseSummaryItem) {
  if (!props.tenantId || cancelingId.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Cancel limit increase request "${item.displayName}"?` : `确认撤销申请「${item.displayName || item.id}」？`,
      isEn.value ? 'Cancel Request' : '撤销提额申请',
      { type: 'warning', confirmButtonText: isEn.value ? 'Confirm Cancel' : '确认撤销', cancelButtonText: isEn.value ? 'Keep' : '保留' },
    )
  } catch {
    return
  }
  cancelingId.value = item.id
  try {
    await cancelOciLimitsIncreaseRequest({ tenantId: props.tenantId, requestId: item.id })
    ElMessage.success(isEn.value ? 'Request canceled' : '已撤销该申请')
    delete detailCache.value[item.id]
    await loadOverview()
  } catch (err: unknown) {
    ElMessage.error(err instanceof Error ? err.message : (isEn.value ? 'Cancel failed' : '撤销失败'))
  } finally {
    cancelingId.value = ''
  }
}

function stateTone(state: string | null | undefined): 'ok' | 'warn' | 'danger' | 'neutral' {
  const s = (state || '').toUpperCase()
  if (s === 'SUCCEEDED' || s === 'PARTIALLY_SUCCEEDED') return 'ok'
  if (s === 'ACCEPTED' || s === 'IN_PROGRESS') return 'warn'
  if (s === 'FAILED') return 'danger'
  return 'neutral'
}

function stateLabel(state: string | null | undefined): string {
  const s = (state || '').toUpperCase()
  if (isEn.value) return s || '—'
  if (s === 'ACCEPTED') return '已受理'
  if (s === 'IN_PROGRESS') return '审批中'
  if (s === 'SUCCEEDED') return '已通过'
  if (s === 'PARTIALLY_SUCCEEDED') return '部分通过'
  if (s === 'FAILED') return '已拒绝/失败'
  if (s === 'CANCELED') return '已取消'
  return s || '—'
}

function canCancel(state: string | null | undefined): boolean {
  const s = (state || '').toUpperCase()
  return s === 'ACCEPTED' || s === 'IN_PROGRESS'
}

function formatTime(raw: string | null | undefined): string {
  if (!raw) return '—'
  const d = new Date(raw)
  if (Number.isNaN(d.getTime())) return raw
  return new Intl.DateTimeFormat(locale.value, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(d)
}

watch(() => props.modelValue, open => {
  if (open) {
    activeTab.value = props.initialTab
    applyPreset(props.initialPreset)
    expandedDetailId.value = ''
    void loadOverview()
  } else {
    overviewController?.abort()
  }
})
</script>

<template>
  <el-drawer
    v-model="visible"
    direction="rtl"
    size="min(700px, 95vw)"
    append-to-body
    destroy-on-close
    class="rw-li-drawer"
  >
    <template #header>
      <div class="rw-li-head">
        <div class="rw-li-icon" aria-hidden="true">
          <i class="i-mdi-trending-up" />
        </div>
        <div class="rw-li-title-wrap">
          <h3>{{ isEn ? 'Service Limit & Region Increase' : '申请扩区与服务配额提额' }}</h3>
          <p class="rw-li-sub">
            <span>{{ tenantName || (tenantId ? `#${tenantId}` : '') }}</span>
            <span v-if="overview?.homeRegion" class="rw-li-chip rw-mono">
              {{ isEn ? 'Home:' : '主区:' }} {{ overview.homeRegionLabel }} ({{ overview.homeRegion }})
            </span>
          </p>
        </div>
        <button type="button" class="rw-li-refresh" :disabled="loading" @click="loadOverview">
          <i class="i-mdi-refresh" :class="{ 'rw-spin': loading }" aria-hidden="true" />
          <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
        </button>
      </div>
    </template>

    <div class="rw-li-body" v-loading="loading">
      <!-- KPI Strip -->
      <div class="rw-li-kpis">
        <div class="rw-li-kpi">
          <span class="rw-li-kpi-label">{{ isEn ? 'Subscribed / Region Limit' : '已订阅区域 / 当前上限' }}</span>
          <strong class="rw-li-kpi-val rw-mono">
            {{ overview ? `${overview.summary.subscribedRegionCount} / ${overview.summary.currentRegionLimit ?? '—'}` : '—' }}
          </strong>
        </div>
        <div class="rw-li-kpi">
          <span class="rw-li-kpi-label">{{ isEn ? 'In Progress' : '审批中' }}</span>
          <strong class="rw-li-kpi-val rw-mono" :class="{ 'is-warn': (overview?.summary.inProgressCount || 0) > 0 }">
            {{ overview ? overview.summary.inProgressCount : '—' }}
          </strong>
        </div>
        <div class="rw-li-kpi">
          <span class="rw-li-kpi-label">{{ isEn ? 'Approved' : '已通过' }}</span>
          <strong class="rw-li-kpi-val rw-mono is-ok">
            {{ overview ? overview.summary.succeededCount : '—' }}
          </strong>
        </div>
      </div>

      <div v-if="errorMsg" class="rw-li-alert is-err" role="alert">
        <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
        <span>{{ errorMsg }}</span>
      </div>
      <div v-else-if="overview?.warning" class="rw-li-alert" role="note">
        <i class="i-mdi-information-outline" aria-hidden="true" />
        <span>{{ overview.warning }}</span>
      </div>

      <!-- Tabs -->
      <div class="rw-li-tabs" role="tablist">
        <button
          type="button"
          class="rw-li-tab"
          :class="{ active: activeTab === 'create' }"
          @click="activeTab = 'create'"
        >
          <i class="i-mdi-plus-box-outline" aria-hidden="true" />
          <span>{{ isEn ? 'New Request' : '提交扩区 / 提额申请' }}</span>
        </button>
        <button
          type="button"
          class="rw-li-tab"
          :class="{ active: activeTab === 'history' }"
          @click="activeTab = 'history'"
        >
          <i class="i-mdi-history" aria-hidden="true" />
          <span>{{ isEn ? 'Request History' : '申请进度与记录' }}</span>
          <span class="rw-li-tab-cnt rw-mono">{{ overview?.requests.length || 0 }}</span>
        </button>
      </div>

      <!-- Tab 1: Create Request -->
      <div v-if="activeTab === 'create'" class="rw-li-pane">
        <div class="rw-li-section-label">{{ isEn ? 'Quick Presets' : '常用申请类型' }}</div>
        <div class="rw-li-presets">
          <button
            v-for="p in PRESETS"
            :key="p.id"
            type="button"
            class="rw-li-preset"
            :class="{ active: selectedPresetId === p.id }"
            @click="applyPreset(p.id)"
          >
            {{ isEn ? p.en : p.zh }}
          </button>
        </div>

        <el-form label-position="top" class="rw-li-form" @submit.prevent="submitRequest">
          <div class="rw-li-grid-2">
            <el-form-item :label="isEn ? 'Service Name' : '服务名称 (serviceName)'" required>
              <el-input v-model="form.serviceName" :disabled="selectedPresetId !== 'custom'" placeholder="regions" @blur="loadQuestions" />
            </el-form-item>
            <el-form-item :label="isEn ? 'Limit Name' : '限额标识 (limitName)'" required>
              <el-input v-model="form.limitName" :disabled="selectedPresetId !== 'custom'" placeholder="subscribed-region-count" @blur="loadQuestions" />
            </el-form-item>
          </div>

          <div class="rw-li-grid-2">
            <el-form-item :label="isEn ? 'Requested New Limit Value' : '申请的目标限额总数'" required>
              <el-input-number v-model="form.value" :min="1" :max="100000" style="width: 100%" />
            </el-form-item>
            <el-form-item :label="isEn ? 'Target Region' : '目标区域'">
              <el-select
                v-model="form.region"
                filterable
                allow-create
                :disabled="isGlobalRegionPreset"
                style="width: 100%"
                :placeholder="overview?.homeRegion || 'us-sanjose-1'"
              >
                <el-option
                  v-for="r in (overview?.subscribedRegions || [])"
                  :key="r.regionName"
                  :value="r.regionName"
                  :label="`${r.regionLabel} (${r.regionName})${r.isHomeRegion ? (isEn ? ' · Home' : ' · 主区') : ''}`"
                />
              </el-select>
            </el-form-item>
          </div>

          <div v-if="!isGlobalRegionPreset" class="rw-li-grid-2">
            <el-form-item :label="isEn ? 'Request Display Name' : '申请标题'">
              <el-input v-model="form.displayName" maxlength="120" />
            </el-form-item>
            <el-form-item :label="isEn ? 'Scope / Availability Domain (Optional)' : '作用范围 / 可用性域（可选）'">
              <el-input v-model="form.scope" :placeholder="isEn ? 'Leave empty for region-wide' : '区域级限额留空即可'" />
            </el-form-item>
          </div>
          <el-form-item v-else :label="isEn ? 'Request Display Name' : '申请标题'">
            <el-input v-model="form.displayName" maxlength="120" />
          </el-form-item>

          <!-- Dynamic Official Questions if any -->
          <div v-if="questionsLoading || questions.length" class="rw-li-questions" v-loading="questionsLoading">
            <div class="rw-li-section-label">{{ isEn ? 'Cloud Review Questionnaire' : '云端附加问卷' }}</div>
            <el-form-item
              v-for="q in questions"
              :key="q.id"
              :label="q.questionText"
              :required="q.isRequired"
            >
              <el-select
                v-if="q.options && Object.keys(q.options).length"
                v-model="questionAnswers[q.id]"
                style="width: 100%"
              >
                <el-option v-for="(val, key) in q.options" :key="key" :value="key" :label="val || key" />
              </el-select>
              <el-input v-else v-model="questionAnswers[q.id]" :placeholder="isEn ? 'Enter response' : '请输入说明'" />
            </el-form-item>
          </div>

          <el-form-item :label="isEn ? 'Justification (English recommended)' : '申请理由（建议使用英文说明业务场景）'" required>
            <div class="rw-li-tpl-row">
              <span class="rw-li-tpl-hint">{{ isEn ? 'Templates:' : '快捷模板：' }}</span>
              <button
                v-for="tpl in REASON_TEMPLATES"
                :key="tpl.id"
                type="button"
                class="rw-li-tpl-btn"
                @click="form.justification = tpl.text"
              >
                {{ isEn ? tpl.en : tpl.zh }}
              </button>
            </div>
            <el-input
              v-model="form.justification"
              type="textarea"
              :rows="3"
              maxlength="1000"
              show-word-limit
              :placeholder="isEn ? 'Explain why you need higher limits...' : '说明需要扩区或提高服务配额的业务原因…'"
            />
          </el-form-item>
        </el-form>

        <div class="rw-li-note">
          <i class="i-mdi-information-outline" aria-hidden="true" />
          <div>
            <p v-if="isEn">
              Limit increase requests are submitted to your tenancy Home Region via the official Limits Increase API. PAYG / Universal Credits accounts are eligible; Free Tier accounts are typically restricted by cloud policy.
            </p>
            <p v-else>
              申请将通过云端原生 Limits Increase API 提交至主区域（Home Region）审批队列。该功能主要适用于已升级按量付费（PAYG）或企业合约账号，纯免费账号提交扩区通常会被云端策略拒绝；审批通过后请在「区域订阅管理」中订阅新区域。
            </p>
          </div>
        </div>
      </div>

      <!-- Tab 2: Request History -->
      <div v-else class="rw-li-pane">
        <div v-if="!loading && !(overview?.requests.length)" class="rw-li-empty">
          <i class="i-mdi-clipboard-text-clock-outline" aria-hidden="true" />
          <strong>{{ isEn ? 'No limit increase requests yet' : '暂无配额提额或扩区申请记录' }}</strong>
          <p>{{ isEn ? 'Submit your first region or quota increase request in the New Request tab.' : '可切换到「提交扩区 / 提额申请」发起新的云端配额提升工单。' }}</p>
        </div>

        <div v-else class="rw-li-list">
          <article v-for="item in (overview?.requests || [])" :key="item.id" class="rw-li-card">
            <div class="rw-li-card-top">
              <div class="rw-li-card-main">
                <span class="rw-li-pill" :class="stateTone(item.lifecycleState)">
                  {{ stateLabel(item.lifecycleState) }}
                </span>
                <strong class="rw-li-card-title">{{ item.displayName || (isEn ? 'Limit Increase Request' : '配额提额申请') }}</strong>
              </div>
              <div class="rw-li-card-actions">
                <button type="button" class="rw-li-mini-btn" @click="toggleDetail(item)">
                  {{ expandedDetailId === item.id ? (isEn ? 'Hide' : '收起') : (isEn ? 'Details' : '详情') }}
                </button>
                <button
                  v-if="canCancel(item.lifecycleState) && overview?.canManage"
                  type="button"
                  class="rw-li-mini-btn is-danger"
                  :disabled="cancelingId === item.id"
                  @click="handleCancelRequest(item)"
                >
                  {{ isEn ? 'Cancel' : '撤销' }}
                </button>
              </div>
            </div>

            <div class="rw-li-card-meta">
              <span>{{ isEn ? 'Created:' : '提交时间：' }}{{ formatTime(item.timeCreated) }}</span>
              <span v-if="item.itemsInRequest != null">{{ isEn ? `${item.itemsInRequest} item(s)` : `${item.itemsInRequest} 项申请` }}</span>
            </div>
            <p v-if="item.justification" class="rw-li-card-just">{{ item.justification }}</p>

            <!-- Expanded detail -->
            <div v-if="expandedDetailId === item.id" class="rw-li-detail" v-loading="detailLoading && !detailCache[item.id]">
              <div class="rw-li-detail-id">
                <span>OCID:</span>
                <RedwoodCopyValue compact :value="item.id" :head-chars="16" :tail-chars="8" />
              </div>
              <template v-if="detailCache[item.id]">
                <div v-if="detailCache[item.id]!.items.length" class="rw-li-detail-items">
                  <div v-for="sub in detailCache[item.id]!.items" :key="sub.id" class="rw-li-detail-item">
                    <div class="rw-li-di-left">
                      <span class="rw-mono rw-li-di-name">{{ sub.serviceName }} / {{ sub.limitName }}</span>
                      <span class="rw-li-di-meta">{{ sub.region }}{{ sub.scope ? ` · ${sub.scope}` : '' }}</span>
                    </div>
                    <div class="rw-li-di-right">
                      <span class="rw-mono">{{ sub.currentValue ?? '—' }} → <strong>{{ sub.value ?? '—' }}</strong></span>
                      <span class="rw-li-pill" :class="stateTone(sub.lifecycleState)">{{ stateLabel(sub.lifecycleState) }}</span>
                    </div>
                  </div>
                </div>
                <div v-if="detailCache[item.id]!.comments.length" class="rw-li-comments">
                  <div class="rw-li-section-label">{{ isEn ? 'Review Comments' : '审批回复记录' }}</div>
                  <div v-for="(c, idx) in detailCache[item.id]!.comments" :key="idx" class="rw-li-comment">
                    <div class="rw-li-comment-head">
                      <strong>{{ c.senderType || 'SYSTEM' }}</strong>
                      <span>{{ formatTime(c.timeCreated) }}</span>
                    </div>
                    <p>{{ c.message }}</p>
                  </div>
                </div>
              </template>
            </div>
          </article>
        </div>
      </div>
    </div>

    <template #footer>
      <div class="rw-li-footer">
        <button type="button" class="rw-li-btn" :disabled="submitting" @click="visible = false">
          {{ isEn ? 'Close' : '关闭' }}
        </button>
        <button
          v-if="activeTab === 'create'"
          type="button"
          class="rw-li-btn is-primary"
          :disabled="submitting || loading || (overview !== null && !overview.canManage)"
          @click="submitRequest"
        >
          <i v-if="submitting" class="i-mdi-loading rw-spin" aria-hidden="true" />
          <i v-else class="i-mdi-send-outline" aria-hidden="true" />
          <span>{{ submitting ? (isEn ? 'Submitting...' : '提交中…') : (isEn ? 'Submit Limit Request' : '提交云端审批') }}</span>
        </button>
      </div>
    </template>
  </el-drawer>
</template>

<style scoped>
.rw-li-head {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 100%;
  padding-right: 8px;
}
.rw-li-icon {
  width: 36px;
  height: 36px;
  border-radius: 6px;
  background: var(--rw-pine-bg);
  border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-size: 19px;
  flex-shrink: 0;
}
.rw-li-title-wrap {
  flex: 1;
  min-width: 0;
}
.rw-li-title-wrap h3 {
  margin: 0;
  font-size: 15.5px;
  font-weight: 700;
  color: var(--rw-text);
  line-height: 1.3;
}
.rw-li-sub {
  margin: 3px 0 0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
  font-size: 12px;
  color: var(--rw-text-2);
}
.rw-li-chip {
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  color: var(--rw-text-2);
  font-size: 11px;
}
.rw-li-refresh {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 28px;
  padding: 0 10px;
  border-radius: 4px;
  border: 1px solid var(--rw-border-strong);
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.rw-li-refresh:hover:not(:disabled) {
  background: var(--rw-surface-hover);
}
.rw-li-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.rw-li-kpis {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}
.rw-li-kpi {
  padding: 10px 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.rw-li-kpi-label {
  font-size: 11.5px;
  color: var(--rw-text-2);
}
.rw-li-kpi-val {
  font-size: 18px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-li-kpi-val.is-warn {
  color: var(--rw-warn);
}
.rw-li-kpi-val.is-ok {
  color: var(--rw-ok);
}
.rw-li-alert {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 9px 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  color: var(--rw-text-2);
  font-size: 12.5px;
  line-height: 1.5;
}
.rw-li-alert.is-err {
  border-color: rgba(180, 35, 24, 0.32);
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
}
.rw-li-tabs {
  display: flex;
  gap: 4px;
  border-bottom: 1px solid var(--rw-border);
}
.rw-li-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 36px;
  padding: 0 12px;
  border: 0;
  background: transparent;
  color: var(--rw-text-2);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.rw-li-tab.active {
  color: var(--rw-pine);
}
.rw-li-tab.active::after {
  content: '';
  position: absolute;
  left: 0;
  right: 0;
  bottom: -1px;
  height: 2px;
  background: var(--rw-pine);
}
.rw-li-tab-cnt {
  padding: 0 6px;
  border-radius: 10px;
  background: var(--rw-surface-subtle);
  font-size: 11px;
  color: var(--rw-text-2);
}
.rw-li-pane {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.rw-li-section-label {
  font-size: 12px;
  font-weight: 700;
  color: var(--rw-text-2);
  margin-bottom: 4px;
}
.rw-li-presets {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}
.rw-li-preset {
  height: 28px;
  padding: 0 10px;
  border-radius: 4px;
  border: 1px solid var(--rw-border-strong);
  background: var(--rw-surface);
  color: var(--rw-text-2);
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}
.rw-li-preset.active {
  border-color: var(--rw-pine);
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-weight: 600;
}
.rw-li-form :deep(.el-form-item) {
  margin-bottom: 12px;
}
.rw-li-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0 12px;
}
.rw-li-questions {
  padding: 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  margin-bottom: 12px;
}
.rw-li-tpl-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-bottom: 6px;
}
.rw-li-tpl-hint {
  font-size: 11.5px;
  color: var(--rw-text-muted);
}
.rw-li-tpl-btn {
  height: 22px;
  padding: 0 8px;
  border-radius: 3px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  color: var(--rw-pine);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
}
.rw-li-tpl-btn:hover {
  background: var(--rw-pine-bg);
  border-color: var(--rw-pine-border);
}
.rw-li-note {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 10px 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-banner);
  color: var(--rw-text-2);
  font-size: 12px;
  line-height: 1.55;
}
.rw-li-note p {
  margin: 0;
}
.rw-li-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  gap: 6px;
  padding: 36px 16px;
  border: 1px dashed var(--rw-border);
  border-radius: 4px;
  color: var(--rw-text-2);
}
.rw-li-empty i {
  font-size: 28px;
  color: var(--rw-text-muted);
}
.rw-li-empty p {
  margin: 0;
  font-size: 12.5px;
  color: var(--rw-text-muted);
}
.rw-li-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.rw-li-card {
  padding: 12px 14px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface);
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rw-li-card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}
.rw-li-card-main {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.rw-li-card-title {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--rw-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-li-card-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
.rw-li-mini-btn {
  height: 24px;
  padding: 0 9px;
  border-radius: 3px;
  border: 1px solid var(--rw-border-strong);
  background: var(--rw-surface);
  color: var(--rw-text-2);
  font-size: 11.5px;
  font-weight: 500;
  cursor: pointer;
}
.rw-li-mini-btn:hover {
  background: var(--rw-surface-hover);
  color: var(--rw-text);
}
.rw-li-mini-btn.is-danger {
  color: var(--rw-danger);
}
.rw-li-card-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 16px;
  font-size: 11.5px;
  color: var(--rw-text-muted);
}
.rw-li-card-just {
  margin: 0;
  font-size: 12.5px;
  color: var(--rw-text-2);
  line-height: 1.5;
}
.rw-li-pill {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: 3px;
  font-size: 11px;
  font-weight: 600;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-2);
}
.rw-li-pill.ok {
  background: var(--rw-ok-bg);
  color: var(--rw-ok);
}
.rw-li-pill.warn {
  background: var(--rw-warn-bg);
  color: var(--rw-warn);
}
.rw-li-pill.danger {
  background: var(--rw-danger-bg);
  color: var(--rw-danger);
}
.rw-li-detail {
  margin-top: 6px;
  padding-top: 10px;
  border-top: 1px solid var(--rw-divider);
  display: flex;
  flex-direction: column;
  gap: 8px;
}
.rw-li-detail-id {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11.5px;
  color: var(--rw-text-muted);
}
.rw-li-detail-items {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rw-li-detail-item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
}
.rw-li-di-left {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}
.rw-li-di-name {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-text);
}
.rw-li-di-meta {
  font-size: 11.5px;
  color: var(--rw-text-muted);
}
.rw-li-di-right {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  flex-shrink: 0;
}
.rw-li-comments {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.rw-li-comment {
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  font-size: 12px;
}
.rw-li-comment-head {
  display: flex;
  justify-content: space-between;
  color: var(--rw-text-muted);
  font-size: 11px;
  margin-bottom: 4px;
}
.rw-li-comment p {
  margin: 0;
  color: var(--rw-text);
  line-height: 1.5;
}
.rw-li-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
}
.rw-li-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 14px;
  border-radius: 4px;
  border: 1px solid var(--rw-border-strong);
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}
.rw-li-btn:hover:not(:disabled) {
  background: var(--rw-surface-hover);
}
.rw-li-btn.is-primary {
  border-color: var(--rw-pine);
  background: var(--rw-pine);
  color: #ffffff;
}
.rw-li-btn.is-primary:hover:not(:disabled) {
  background: var(--rw-pine-hover);
  border-color: var(--rw-pine-hover);
}
.rw-li-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}
.rw-mono {
  font-family: var(--mono);
}
.rw-spin {
  animation: rw-li-spin 1s linear infinite;
}
@keyframes rw-li-spin {
  to { transform: rotate(360deg); }
}
@media (max-width: 640px) {
  .rw-li-kpis,
  .rw-li-grid-2 {
    grid-template-columns: 1fr;
  }
}
</style>
