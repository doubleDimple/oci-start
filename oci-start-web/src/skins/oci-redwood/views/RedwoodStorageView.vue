<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import StorageUploadDialog from '@/views/storage/components/StorageUploadDialog.vue'
import StoragePreviewDialog from '@/views/storage/components/StoragePreviewDialog.vue'
import { useStorageBrowser } from '@/views/storage/useStorageBrowser'
import {
  createStorageBucket,
  createStoragePresignedUrl,
  deleteStorageBucket,
  deleteStorageObject,
  getStorageDownloadUrl,
  isStorageWriteUncertain,
  storageError,
  type StorageBucket,
  type StorageBucketContext,
  type StorageObject,
  type StorageObjectContext,
  type StorageTenant,
} from '@/api/objectStorage'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type AccessType = 'NoPublicAccess' | 'ObjectRead' | 'ObjectReadWithoutList'
type Action =
  | { kind: 'create'; tenantId: string; tenantLabel: string }
  | { kind: 'deleteBucket'; target: StorageBucketContext }
  | { kind: 'deleteObject' | 'share'; target: StorageObjectContext }

const { t, locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const {
  tenantId,
  selectedBucket,
  context,
  tenants,
  buckets,
  objects,
  resumable,
  loadTenants,
  loadBuckets,
  selectBucket,
  loadObjects,
  loadResumable,
  retryBuckets,
  retryObjects,
  afterObjectDelete,
  afterBucketDelete,
} = useStorageBrowser({ preserveExternalTenant: true })

const keyword = ref('')
const objectKeyword = ref('')
const uploadOpen = ref(false)
const uploadBusy = ref(false)
const previewOpen = ref(false)
const previewTarget = shallowRef<StorageObjectContext | null>(null)
const previewSize = ref<number | null>(null)
const action = shallowRef<Action | null>(null)
const actionState = ref<'idle' | 'pending' | 'uncertain' | 'done'>('idle')
const actionProblem = ref<ReturnType<typeof storageError> | null>(null)
const validation = ref('')
const bucketName = ref('')
const accessType = ref<AccessType>('NoPublicAccess')
const accessTypes: AccessType[] = ['NoPublicAccess', 'ObjectRead', 'ObjectReadWithoutList']
const shareUrl = ref('')
const copyFailed = ref(false)
let disposed = false
let actionSequence = 0

const topbarPreferredId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  const q = typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
  return q
})

const hasTopbarScope = computed(() => Boolean(topbarPreferredId.value))

const sortedTenants = computed(() =>
  [...tenants.rows].sort((a, b) => tenantLabel(a).localeCompare(tenantLabel(b), locale.value)),
)

const activeTenantRow = computed(() =>
  tenants.rows.find(row => row.id === tenantId.value) || null,
)

const activeTenantTitle = computed(() => {
  if (activeTenantRow.value) return tenantLabel(activeTenantRow.value)
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return tenantId.value ? `#${tenantId.value}` : ''
})

const activeTenantRegion = computed(() => {
  if (scope.activeRegion?.region) return scope.activeRegion.region
  if (activeTenantRow.value?.region) return activeTenantRow.value.region
  return scope.activeAccount?.region || ''
})

const visibleBuckets = computed(() => {
  const q = keyword.value.trim().toLowerCase()
  return buckets.rows.filter(row => !q || row.name.toLowerCase().includes(q) || row.namespace.toLowerCase().includes(q))
})

const visibleObjects = computed(() => {
  const q = objectKeyword.value.trim().toLowerCase()
  return objects.rows.filter(row => !q || row.name.toLowerCase().includes(q))
})

const publicBucketCount = computed(() =>
  buckets.rows.filter(row => row.publicAccess && row.publicAccess !== 'NoPublicAccess').length,
)

const busy = computed(() => uploadBusy.value || actionState.value === 'pending')
const contextLocked = computed(() => busy.value || tenants.loading)

const actionTitle = computed(() =>
  actionState.value === 'done'
    ? t('storageManagement.linkReady')
    : action.value
      ? t(`storageManagement.${action.value.kind}Title`)
      : '',
)

const actionHint = computed(() => {
  const current = action.value
  if (!current || current.kind === 'create') return ''
  if (current.kind === 'deleteBucket') return t('storageManagement.deleteBucketHint', { name: current.target.bucketName })
  if (current.kind === 'deleteObject') return t('storageManagement.deleteObjectHint', { name: current.target.objectName })
  return t(actionState.value === 'done' ? 'storageManagement.linkHint' : 'storageManagement.shareHint')
})

function tenantLabel(row: StorageTenant) {
  const name = row.userName || row.tenancyName || t('storageManagement.tenantId', { id: row.id })
  return row.region ? `${name} (${row.region})` : name
}

function errorText(cause: unknown) {
  const err = storageError(cause)
  return err.detail || t(`storageManagement.errors.${err.key}`)
}

function accessLabel(value: string) {
  return accessTypes.includes(value as AccessType)
    ? t(`storageManagement.accessTypes.${value}`)
    : value || t('storageManagement.unknown')
}

function accessTone(value: string): 'ok' | 'warn' | 'neutral' {
  if (!value || value === 'NoPublicAccess') return 'neutral'
  return 'warn'
}

function fileSize(value: number | null) {
  if (value == null || !Number.isFinite(value) || value < 0) return '—'
  const unit = value === 0 ? 0 : Math.min(4, Math.floor(Math.log(value) / Math.log(1024)))
  return `${new Intl.NumberFormat(locale.value, { maximumFractionDigits: unit === 0 ? 0 : 1 }).format(value / 1024 ** unit)} ${['B', 'KiB', 'MiB', 'GiB', 'TiB'][unit]}`
}

function formatDate(value: string | null) {
  if (!value) return '—'
  const parsed = new Date(value)
  return Number.isNaN(parsed.getTime())
    ? value
    : new Intl.DateTimeFormat(locale.value, {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
        hour: '2-digit',
        minute: '2-digit',
      }).format(parsed)
}

function fileIcon(name: string): string {
  if (name.endsWith('/')) return 'i-mdi-folder-outline'
  const ext = name.split('.').pop()?.toLowerCase() || ''
  if (['png', 'jpg', 'jpeg', 'gif', 'webp', 'svg'].includes(ext)) return 'i-mdi-file-image-outline'
  if (ext === 'pdf') return 'i-mdi-file-pdf-box'
  if (['zip', 'tar', 'gz', 'tgz', '7z', 'rar'].includes(ext)) return 'i-mdi-folder-zip-outline'
  if (['json', 'xml', 'yaml', 'yml', 'md', 'txt', 'log', 'html'].includes(ext)) return 'i-mdi-file-document-outline'
  return 'i-mdi-file-outline'
}

function bucketContext(row: StorageBucket): StorageBucketContext {
  return { tenantId: tenantId.value, namespace: row.namespace, bucketName: row.name }
}

function objectContext(row: StorageObject): StorageObjectContext | null {
  return context.value ? { ...context.value, objectName: row.name } : null
}

function isSelected(row: StorageBucket) {
  return selectedBucket.value?.name === row.name && selectedBucket.value.namespace === row.namespace
}

function chooseBucket(row: StorageBucket) {
  if (contextLocked.value || isSelected(row)) return
  uploadOpen.value = false
  previewOpen.value = false
  objectKeyword.value = ''
  selectBucket(row)
}

function isPreviewable(name: string) {
  return /\.(png|jpe?g|gif|webp|svg|pdf|txt|log|md|json|xml|html?)$/i.test(name)
}

function preview(row: StorageObject) {
  if (contextLocked.value) return
  previewTarget.value = objectContext(row)
  previewSize.value = row.size
  previewOpen.value = Boolean(previewTarget.value)
}

function downloadUrl(row: StorageObject) {
  const target = objectContext(row)
  return target ? getStorageDownloadUrl(target) : undefined
}

function openAction(value: Action) {
  if (contextLocked.value) return
  actionSequence++
  action.value = value
  actionState.value = 'idle'
  actionProblem.value = null
  validation.value = shareUrl.value = ''
  copyFailed.value = false
  bucketName.value = ''
  accessType.value = 'NoPublicAccess'
}

function openCreate() {
  if (!tenantId.value) return
  openAction({ kind: 'create', tenantId: tenantId.value, tenantLabel: activeTenantTitle.value || `#${tenantId.value}` })
}

function openObjectAction(kind: 'share' | 'deleteObject', row: StorageObject) {
  const target = objectContext(row)
  if (target) openAction({ kind, target })
}

function closeAction() {
  if (actionState.value === 'pending') return
  actionSequence++
  action.value = null
  shareUrl.value = ''
}

function inspectLatest() {
  const target = action.value
  closeAction()
  if (target?.kind === 'create' || target?.kind === 'deleteBucket') void loadBuckets()
  else if (target) void loadObjects()
}

function afterUploadChanged() {
  void loadObjects(1, true)
  void loadResumable()
}

async function submitAction() {
  const target = action.value
  if (!target || busy.value || actionState.value !== 'idle') return
  validation.value = ''
  const name = bucketName.value.trim()
  if (target.kind === 'create' && !name) {
    validation.value = 'required'
    return
  }
  const sequence = ++actionSequence
  actionState.value = 'pending'
  actionProblem.value = null
  try {
    if (target.kind === 'create') {
      await createStorageBucket({ tenantId: target.tenantId, bucketName: name, publicAccessType: accessType.value })
    } else if (target.kind === 'deleteBucket') {
      await deleteStorageBucket(target.target)
    } else if (target.kind === 'deleteObject') {
      await deleteStorageObject(target.target)
    } else {
      const url = await createStoragePresignedUrl(target.target, 3600)
      if (disposed || sequence !== actionSequence) return
      shareUrl.value = url
      actionState.value = 'done'
      return
    }
    if (disposed || sequence !== actionSequence) return
    actionState.value = 'idle'
    closeAction()
    ElMessage.success(t(target.kind === 'create' ? 'storageManagement.createdSuccess' : 'storageManagement.deletedSuccess'))
    if (target.kind === 'create') void loadBuckets()
    else if (target.kind === 'deleteBucket') afterBucketDelete(target.target)
    else await afterObjectDelete(target.target)
  } catch (cause) {
    if (disposed || sequence !== actionSequence) return
    actionProblem.value = storageError(cause)
    actionState.value = isStorageWriteUncertain(cause) || target.kind === 'share' ? 'uncertain' : 'idle'
  } finally {
    if (!disposed && sequence === actionSequence && actionState.value === 'pending') actionState.value = 'idle'
  }
}

async function copyLink() {
  const url = shareUrl.value
  if (!url) return
  try {
    await navigator.clipboard.writeText(url)
    if (!disposed && shareUrl.value === url) {
      copyFailed.value = false
      ElMessage.success(t('storageManagement.copied'))
    }
  } catch {
    if (!disposed && shareUrl.value === url) copyFailed.value = true
  }
}

function syncTenantFromTopbar() {
  const preferred = topbarPreferredId.value
  if (!preferred) return
  // Always honor the exact selected tenant/region ID (including subscribed child regions).
  if (tenantId.value !== preferred) tenantId.value = preferred
}

function guardLeaving() {
  if (!busy.value) return true
  ElMessage.warning(t('storageManagement.busyLeave'))
  return false
}

function beforeUnload(event: BeforeUnloadEvent) {
  if (busy.value) {
    event.preventDefault()
    event.returnValue = ''
  }
}

watch(topbarPreferredId, (next, prev) => {
  if (next) syncTenantFromTopbar()
  else if (prev) tenantId.value = ''
}, { immediate: true })

watch(tenantId, () => {
  keyword.value = ''
  objectKeyword.value = ''
  uploadOpen.value = false
  previewOpen.value = false
})

// Auto-select first bucket once buckets load if none selected
watch(
  () => buckets.rows,
  rows => {
    if (!selectedBucket.value && rows.length > 0 && !buckets.loading) {
      selectBucket(rows[0]!)
    }
  },
)

onBeforeRouteLeave(guardLeaving)
onBeforeRouteUpdate(guardLeaving)

onMounted(async () => {
  window.addEventListener('beforeunload', beforeUnload)
  await loadTenants()
  if (!disposed) syncTenantFromTopbar()
})

onBeforeUnmount(() => {
  disposed = true
  window.removeEventListener('beforeunload', beforeUnload)
})
</script>

<template>
  <div class="rw-sto-wrap">
    <!-- Resource Banner -->
    <header class="rw-sto-banner">
      <div class="rw-sto-title-group">
        <div class="rw-res-tile" aria-hidden="true">
          <i class="i-mdi-database-outline" />
        </div>
        <div>
          <h1>{{ t('redwood.nav.storageBuckets') }}</h1>
          <p class="rw-sto-sub">
            <span>{{ isEn ? 'Cloud object buckets, file browser, resumable multipart uploads, and pre-authenticated links.' : '管理当前租户的对象存储桶、在线预览、分片断点续传与临时外链分享。' }}</span>
            <span v-if="activeTenantTitle" class="rw-meta-chip rw-mono">
              <i class="i-mdi-link-variant" aria-hidden="true" />
              {{ activeTenantTitle }}<template v-if="activeTenantRegion"> · {{ activeTenantRegion }}</template>
            </span>
          </p>
        </div>
      </div>

      <div class="rw-sto-actions" data-page-error-anchor>
        <el-select
          v-if="!hasTopbarScope"
          v-model="tenantId"
          class="rw-sto-tenant-select"
          size="default"
          filterable
          clearable
          :loading="tenants.loading"
          :disabled="busy || tenants.loading"
          :placeholder="t('storageManagement.chooseTenant')"
          :no-data-text="t('storageManagement.noTenants')"
        >
          <el-option v-for="row in sortedTenants" :key="row.id" :value="row.id" :label="tenantLabel(row)" />
        </el-select>
        <button
          type="button"
          class="rw-btn rw-btn-sm"
          :disabled="busy"
          @click="tenantId ? loadBuckets() : loadTenants()"
        >
          <i class="i-mdi-refresh" :class="{ 'rw-spin': buckets.loading || tenants.loading }" aria-hidden="true" />
          <span>{{ t(tenantId ? 'storageManagement.refreshBuckets' : 'storageManagement.reloadTenants') }}</span>
        </button>
        <button
          type="button"
          class="rw-btn rw-btn-sm rw-btn-primary"
          :disabled="contextLocked || !tenantId"
          @click="openCreate"
        >
          <i class="i-mdi-plus" aria-hidden="true" />
          <span>{{ t('storageManagement.create') }}</span>
        </button>
      </div>
    </header>

    <PageErrorNotice v-if="tenants.problem">
      <span>{{ errorText(tenants.problem) }}</span>
      <GhostBtn :disabled="busy" :loading="tenants.loading" @click="loadTenants">{{ t('storageManagement.reloadTenants') }}</GhostBtn>
    </PageErrorNotice>

    <!-- KPI Strip -->
    <section class="rw-kpi-grid" aria-label="Object storage summary">
      <article class="rw-kpi-card rw-kpi-pine">
        <div class="rw-kpi-label">{{ isEn ? 'Loaded Buckets' : '已加载存储桶' }}</div>
        <div class="rw-kpi-value rw-mono">{{ tenantId ? buckets.rows.length : '—' }}</div>
        <div class="rw-kpi-sub">{{ buckets.nextPage ? (isEn ? 'More pages available' : '存在更多存储桶可加载') : (isEn ? 'Synced with selected tenant' : '已与顶部选中租户联动') }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-warn">
        <div class="rw-kpi-label">{{ isEn ? 'Public Buckets' : '公开访问桶' }}</div>
        <div class="rw-kpi-value rw-mono">{{ tenantId ? publicBucketCount : '—' }}</div>
        <div class="rw-kpi-sub">{{ isEn ? 'ObjectRead / Public access' : '允许匿名读取或列表的桶' }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-ok">
        <div class="rw-kpi-label">{{ isEn ? 'Current Page Objects' : '当前页对象数' }}</div>
        <div class="rw-kpi-value rw-mono">{{ selectedBucket ? objects.rows.length : '—' }}</div>
        <div class="rw-kpi-sub">{{ selectedBucket ? selectedBucket.name : (isEn ? 'Select a bucket to browse' : '请选择左侧存储桶查看对象') }}</div>
      </article>
      <article class="rw-kpi-card rw-kpi-neutral">
        <div class="rw-kpi-label">{{ isEn ? 'Resumable Uploads' : '断点续传任务' }}</div>
        <div class="rw-kpi-value rw-mono">{{ selectedBucket ? (resumable.count ?? 0) : '—' }}</div>
        <div class="rw-kpi-sub">{{ isEn ? 'In-progress multipart uploads' : '当前桶未完成的分片上传' }}</div>
      </article>
    </section>

    <!-- Empty tenant hint when in fleet mode and nothing chosen -->
    <div v-if="!tenantId" class="rw-card rw-empty-card">
      <i class="i-mdi-database-search-outline rw-empty-ic" aria-hidden="true" />
      <strong>{{ isEn ? 'Select a Cloud Account to browse Object Storage' : '请在顶栏或上方下拉框选择目标租户' }}</strong>
      <p>{{ isEn ? 'Switching the account or region in the top bar will automatically load its Object Storage buckets.' : '在顶部导航栏切换租户或订阅区域后，此处将自动联动加载该区域的对象存储桶。' }}</p>
    </div>

    <!-- Split Storage Workspace -->
    <div v-else class="rw-storage-split">
      <!-- Left: Buckets Rail -->
      <aside class="rw-card rw-bucket-pane" :aria-busy="buckets.loading" v-loading="buckets.loading" :element-loading-text="t('storageManagement.loading')">
        <div class="rw-card-head">
          <div class="rw-head-title-wrap">
            <h3>{{ t('storageManagement.buckets') }}</h3>
            <span class="rw-count-badge rw-mono">{{ visibleBuckets.length }}</span>
          </div>
          <button
            type="button"
            class="rw-icon-act"
            :disabled="busy || buckets.loading"
            :title="t('storageManagement.refreshBuckets')"
            @click="loadBuckets()"
          >
            <i class="i-mdi-refresh" :class="{ 'rw-spin': buckets.loading }" aria-hidden="true" />
          </button>
        </div>

        <div class="rw-bucket-search">
          <i class="i-mdi-magnify" aria-hidden="true" />
          <input
            v-model="keyword"
            type="search"
            :placeholder="t('storageManagement.searchBuckets')"
          />
        </div>

        <PageErrorNotice v-if="buckets.problem" class="rw-pane-err">
          <span>{{ errorText(buckets.problem) }}</span>
          <GhostBtn :disabled="busy" :loading="buckets.loading" @click="retryBuckets">{{ t('storageManagement.retry') }}</GhostBtn>
        </PageErrorNotice>

        <div class="rw-bucket-list">
          <div v-if="buckets.loading && !buckets.rows.length" class="rw-sub-empty">
            {{ t('storageManagement.loading') }}
          </div>
          <div v-else-if="!visibleBuckets.length" class="rw-sub-empty rw-sub-empty-col">
            <i class="i-mdi-bucket-outline rw-empty-ic" aria-hidden="true" />
            <span>{{ keyword.trim() ? t('storageManagement.noMatchingBuckets') : t('storageManagement.emptyBuckets') }}</span>
          </div>
          <div
            v-for="row in visibleBuckets"
            :key="`${row.namespace}:${row.name}`"
            class="rw-bucket-item"
            :class="{ active: isSelected(row) }"
          >
            <button
              type="button"
              class="rw-bucket-main"
              :disabled="contextLocked"
              :aria-pressed="isSelected(row)"
              @click="chooseBucket(row)"
            >
              <div class="rw-bucket-top">
                <span class="rw-bucket-name" :title="row.name">{{ row.name }}</span>
                <span class="rw-pill" :class="accessTone(row.publicAccess)">{{ accessLabel(row.publicAccess) }}</span>
              </div>
              <div class="rw-bucket-meta rw-mono">
                <span :title="row.namespace">{{ row.namespace }}</span>
                <span>{{ formatDate(row.timeCreated) }}</span>
              </div>
            </button>
            <button
              type="button"
              class="rw-icon-act rw-danger-act"
              :disabled="contextLocked"
              :title="t('storageManagement.deleteBucketTitle')"
              @click="openAction({ kind: 'deleteBucket', target: bucketContext(row) })"
            >
              <i class="i-mdi-trash-can-outline" aria-hidden="true" />
            </button>
          </div>
        </div>

        <div v-if="buckets.nextPage || buckets.rows.length" class="rw-bucket-foot">
          <span class="rw-muted">{{ t('storageManagement.loadedBuckets', { count: buckets.rows.length }) }}</span>
          <button
            v-if="buckets.nextPage"
            type="button"
            class="rw-btn rw-btn-xs rw-btn-pine-outline"
            :disabled="busy || buckets.loading"
            @click="loadBuckets(true)"
          >
            {{ t('storageManagement.loadMore') }}
          </button>
        </div>
      </aside>

      <!-- Right: Objects Browser -->
      <section class="rw-card rw-object-pane" :aria-busy="objects.loading">
        <div class="rw-card-head rw-object-head">
          <div class="rw-object-title">
            <div class="rw-head-title-wrap">
              <h3>{{ selectedBucket?.name || t('storageManagement.objects') }}</h3>
              <span v-if="selectedBucket" class="rw-pill" :class="accessTone(selectedBucket.publicAccess)">
                {{ accessLabel(selectedBucket.publicAccess) }}
              </span>
            </div>
            <div v-if="selectedBucket" class="rw-object-ns">
              <span class="rw-muted">{{ t('storageManagement.namespace') }}:</span>
              <RedwoodCopyValue :value="selectedBucket.namespace" />
            </div>
          </div>

          <div class="rw-object-tools">
            <div v-if="selectedBucket" class="rw-search-box">
              <i class="i-mdi-magnify" aria-hidden="true" />
              <input
                v-model="objectKeyword"
                type="search"
                :placeholder="isEn ? 'Filter current page objects…' : '筛选当前页对象名…'"
              />
            </div>
            <button
              type="button"
              class="rw-btn rw-btn-xs"
              :disabled="busy || !context"
              @click="loadObjects()"
            >
              <i class="i-mdi-refresh" :class="{ 'rw-spin': objects.loading }" aria-hidden="true" />
              <span>{{ t('storageManagement.refreshObjects') }}</span>
            </button>
            <button
              type="button"
              class="rw-btn rw-btn-xs rw-btn-primary"
              :disabled="contextLocked || !context"
              @click="uploadOpen = true"
            >
              <i class="i-mdi-upload" aria-hidden="true" />
              <span>{{ t('storageManagement.upload') }}</span>
            </button>
          </div>
        </div>

        <PageErrorNotice v-if="objects.problem" class="rw-pane-err">
          <span>{{ errorText(objects.problem) }}</span>
          <GhostBtn :disabled="busy" :loading="objects.loading" @click="retryObjects">{{ t('storageManagement.retry') }}</GhostBtn>
        </PageErrorNotice>

        <div v-if="resumable.count && !resumable.loading" class="rw-resume-banner" role="status">
          <i class="i-mdi-cloud-upload-outline" aria-hidden="true" />
          <span>{{ t('storageManagement.resumableCount', { count: resumable.count }) }}</span>
          <button type="button" class="rw-btn rw-btn-xs rw-btn-pine-outline" :disabled="contextLocked" @click="uploadOpen = true">
            {{ t('storageManagement.viewResumable') }}
          </button>
        </div>

        <div v-if="!selectedBucket" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-folder-open-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('storageManagement.chooseBucketHint') }}</span>
        </div>

        <div v-else-if="objects.loading && !objects.rows.length" class="rw-sub-empty rw-empty-lg">
          {{ t('storageManagement.loading') }}
        </div>

        <div v-else-if="!visibleObjects.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-file-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('storageManagement.emptyObjects') }}</span>
          <button type="button" class="rw-btn rw-btn-xs rw-btn-primary" :disabled="contextLocked" @click="uploadOpen = true">
            <i class="i-mdi-upload" aria-hidden="true" />
            <span>{{ t('storageManagement.upload') }}</span>
          </button>
        </div>

        <div v-else class="rw-table-wrap">
          <table class="rw-data-table">
            <thead>
              <tr>
                <th scope="col">{{ t('storageManagement.name') }}</th>
                <th scope="col" class="num">{{ t('storageManagement.size') }}</th>
                <th scope="col">{{ t('storageManagement.modified') }}</th>
                <th scope="col" class="act">{{ t('storageManagement.actions') }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in visibleObjects" :key="row.name">
                <td>
                  <div class="rw-obj-name">
                    <i :class="fileIcon(row.name)" aria-hidden="true" />
                    <span class="rw-mono" :title="row.name">{{ row.name }}</span>
                  </div>
                </td>
                <td class="rw-mono num">{{ fileSize(row.size) }}</td>
                <td class="rw-mono">{{ formatDate(row.timeModified) }}</td>
                <td class="act">
                  <div class="rw-row-acts">
                    <button
                      v-if="isPreviewable(row.name)"
                      type="button"
                      class="rw-btn rw-btn-xs"
                      :disabled="contextLocked"
                      @click="preview(row)"
                    >
                      <i class="i-mdi-eye-outline" aria-hidden="true" />
                      <span>{{ t('storageManagement.preview') }}</span>
                    </button>
                    <a
                      class="rw-btn rw-btn-xs"
                      :href="busy ? undefined : downloadUrl(row)"
                      :download="row.name.split('/').pop() || row.name"
                      @click="busy && $event.preventDefault()"
                    >
                      <i class="i-mdi-download" aria-hidden="true" />
                      <span>{{ t('storageManagement.download') }}</span>
                    </a>
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-pine-outline"
                      :disabled="contextLocked"
                      @click="openObjectAction('share', row)"
                    >
                      <i class="i-mdi-link-variant" aria-hidden="true" />
                      <span>{{ t('storageManagement.share') }}</span>
                    </button>
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-danger-outline"
                      :disabled="contextLocked"
                      @click="openObjectAction('deleteObject', row)"
                    >
                      <i class="i-mdi-trash-can-outline" aria-hidden="true" />
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="selectedBucket" class="rw-pager-bar">
          <span class="rw-muted">{{ t('storageManagement.pageHint') }} · {{ isEn ? `Page ${objects.page}` : `第 ${objects.page} 页` }}</span>
          <div class="rw-pager-nav">
            <button
              type="button"
              class="rw-pager-btn"
              :disabled="busy || objects.loading || objects.page <= 1"
              @click="loadObjects(objects.page - 1)"
            >
              <i class="i-mdi-chevron-left" aria-hidden="true" />
              <span>{{ t('redwood.prevPage') }}</span>
            </button>
            <span class="rw-pager-page rw-mono">{{ objects.page }}</span>
            <button
              type="button"
              class="rw-pager-btn"
              :disabled="busy || objects.loading || !objects.next"
              @click="loadObjects(objects.page + 1)"
            >
              <span>{{ t('redwood.nextPage') }}</span>
              <i class="i-mdi-chevron-right" aria-hidden="true" />
            </button>
          </div>
        </div>
      </section>
    </div>

    <StorageUploadDialog v-model="uploadOpen" :context="context" @busy="uploadBusy = $event" @changed="afterUploadChanged" />
    <StoragePreviewDialog v-model="previewOpen" :target="previewTarget" :size="previewSize" />

    <el-dialog
      :model-value="!!action"
      :title="actionTitle"
      width="520px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="actionState !== 'pending'"
      :show-close="actionState !== 'pending'"
      @update:model-value="!$event && closeAction()"
    >
      <form v-if="action" id="rw-storage-action-form" class="rw-dialog-form" @submit.prevent="submitAction">
        <div class="rw-dialog-context rw-mono">
          <strong>{{ action.kind === 'create' ? action.tenantLabel : action.target.bucketName }}</strong>
          <span v-if="action.kind === 'share' || action.kind === 'deleteObject'">{{ action.target.objectName }}</span>
        </div>
        <p v-if="actionHint" class="rw-dialog-hint">{{ actionHint }}</p>
        <div v-if="action.kind === 'create'" class="rw-dialog-fields">
          <label for="rw-storage-bucket-name">{{ t('storageManagement.bucketName') }}</label>
          <el-input id="rw-storage-bucket-name" v-model="bucketName" :disabled="actionState !== 'idle'" autocomplete="off" />
          <label for="rw-storage-access-type">{{ t('storageManagement.accessType') }}</label>
          <el-select id="rw-storage-access-type" v-model="accessType" :disabled="actionState !== 'idle'">
            <el-option v-for="value in accessTypes" :key="value" :value="value" :label="accessLabel(value)" />
          </el-select>
          <p v-if="accessType !== 'NoPublicAccess'" class="rw-dialog-warn">{{ t('storageManagement.publicHint') }}</p>
        </div>
        <div v-if="shareUrl" class="rw-dialog-fields">
          <label for="rw-storage-share-url">{{ t('storageManagement.share') }}</label>
          <el-input id="rw-storage-share-url" :model-value="shareUrl" type="textarea" :rows="4" readonly />
          <PageErrorNotice v-if="copyFailed">{{ t('storageManagement.copyFailed') }}</PageErrorNotice>
        </div>
        <p v-if="validation" class="rw-dialog-err" role="alert">{{ t(`storageManagement.${validation}`) }}</p>
        <PageErrorNotice v-else-if="actionProblem">{{ errorText(actionProblem) }}</PageErrorNotice>
        <p v-if="actionState === 'uncertain'" class="rw-dialog-warn" role="status">
          {{ t(action.kind === 'share' ? 'storageManagement.shareUncertain' : 'storageManagement.uncertain') }}
        </p>
      </form>
      <template #footer>
        <GhostBtn :disabled="actionState === 'pending'" @click="closeAction">
          {{ t(actionState === 'done' || actionState === 'uncertain' ? 'storageManagement.close' : 'storageManagement.cancel') }}
        </GhostBtn>
        <PrimaryBtn v-if="actionState === 'done'" @click="copyLink">{{ t('storageManagement.copy') }}</PrimaryBtn>
        <GhostBtn v-else-if="actionState === 'uncertain'" @click="inspectLatest">{{ t('storageManagement.inspect') }}</GhostBtn>
        <PrimaryBtn v-else type="submit" form="rw-storage-action-form" :loading="actionState === 'pending'">
          {{ t(action?.kind === 'create' ? 'storageManagement.create' : action?.kind === 'share' ? 'storageManagement.generateLink' : 'storageManagement.confirmDelete') }}
        </PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.rw-sto-wrap { display: flex; flex-direction: column; gap: 16px; min-width: 0; }
.rw-sto-banner {
  display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap;
  padding: 16px 20px; border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-sto-title-group { display: flex; align-items: center; gap: 14px; min-width: 0; }
.rw-res-tile {
  width: 40px; height: 40px; border-radius: 4px; background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine); display: grid; place-items: center; flex: none;
}
.rw-res-tile > i { font-size: 21px; }
.rw-sto-banner h1 { margin: 0; font-size: 18px; font-weight: 600; color: var(--rw-text); line-height: 1.3; }
.rw-sto-sub { margin: 4px 0 0; font-size: 12.5px; color: var(--rw-text-muted); display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-meta-chip {
  display: inline-flex; align-items: center; gap: 4px; padding: 2px 8px; border-radius: 3px;
  background: var(--rw-pine-bg); border: 1px solid var(--rw-pine-border); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}
.rw-sto-actions { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-sto-tenant-select { width: 240px; }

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
.rw-empty-card { align-items: center; justify-content: center; text-align: center; padding: 48px 24px; gap: 8px; }
.rw-empty-card strong { font-size: 15px; color: var(--rw-text); }
.rw-empty-card p { margin: 0; font-size: 13px; color: var(--rw-text-muted); max-width: 520px; }

.rw-storage-split { display: grid; grid-template-columns: 320px minmax(0, 1fr); gap: 16px; align-items: stretch; min-height: 480px; }
.rw-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 12px 16px; border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner);
}
.rw-head-title-wrap { display: inline-flex; align-items: center; gap: 8px; min-width: 0; }
.rw-card-head h3 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-count-badge {
  padding: 1px 7px; border-radius: 999px; background: var(--rw-pine-bg); color: var(--rw-pine); font-size: 11.5px; font-weight: 600;
}

.rw-bucket-search {
  display: flex; align-items: center; gap: 8px; padding: 8px 12px; border-bottom: 1px solid var(--rw-divider);
}
.rw-bucket-search i { color: var(--rw-text-muted); font-size: 16px; flex: none; }
.rw-bucket-search input {
  flex: 1; min-width: 0; border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 13px; outline: none;
}
.rw-bucket-list { flex: 1; overflow-y: auto; max-height: 520px; }
.rw-bucket-item {
  display: flex; align-items: center; border-bottom: 1px solid var(--rw-divider); border-left: 3px solid transparent;
  transition: background-color 140ms ease;
}
.rw-bucket-item:hover { background: var(--rw-hover); }
.rw-bucket-item.active { background: var(--rw-pine-bg); border-left-color: var(--rw-pine); }
.rw-bucket-main {
  flex: 1; min-width: 0; padding: 11px 12px; border: 0; background: transparent; text-align: left; cursor: pointer;
  display: flex; flex-direction: column; gap: 5px;
}
.rw-bucket-top { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-bucket-name { font-size: 13.5px; font-weight: 600; color: var(--rw-text); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-bucket-meta { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 11.5px; color: var(--rw-text-muted); }
.rw-bucket-meta > span:first-child { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-bucket-foot {
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  padding: 10px 14px; border-top: 1px solid var(--rw-divider); font-size: 12px;
}

.rw-object-head { gap: 12px; }
.rw-object-title { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.rw-object-ns { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; }
.rw-object-tools { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.rw-search-box {
  display: inline-flex; align-items: center; gap: 6px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface);
}
.rw-search-box i { color: var(--rw-text-muted); font-size: 15px; }
.rw-search-box input { border: 0; background: transparent; color: var(--rw-text); font: inherit; font-size: 12.5px; width: 170px; outline: none; }

.rw-resume-banner {
  display: flex; align-items: center; gap: 10px; padding: 10px 16px;
  border-bottom: 1px solid var(--rw-divider); background: var(--rw-pine-bg); color: var(--rw-text); font-size: 12.5px;
}
.rw-resume-banner > i { color: var(--rw-pine); font-size: 18px; }
.rw-resume-banner > span { flex: 1; }
.rw-pane-err { margin: 10px 14px; }

.rw-table-wrap { flex: 1; overflow-x: auto; }
.rw-data-table { width: 100%; border-collapse: collapse; font-size: 13px; }
.rw-data-table th {
  text-align: left; padding: 10px 14px; font-size: 12px; font-weight: 600; color: var(--rw-text-2);
  border-bottom: 1px solid var(--rw-border); background: var(--rw-banner); white-space: nowrap;
}
.rw-data-table td {
  padding: 10px 14px; border-bottom: 1px solid var(--rw-divider); color: var(--rw-text); vertical-align: middle;
}
.rw-data-table tbody tr:hover { background: var(--rw-hover); }
.rw-data-table .num { text-align: right; white-space: nowrap; }
.rw-data-table .act { text-align: right; white-space: nowrap; }
.rw-obj-name { display: inline-flex; align-items: center; gap: 8px; max-width: 420px; }
.rw-obj-name > i { font-size: 17px; color: var(--rw-pine); flex: none; }
.rw-obj-name > span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.rw-row-acts { display: inline-flex; align-items: center; gap: 6px; }

.rw-pill {
  display: inline-flex; align-items: center; padding: 1px 7px; border-radius: 3px; font-size: 11px; font-weight: 600; white-space: nowrap;
  border: 1px solid var(--rw-border); background: var(--rw-surface); color: var(--rw-text-2);
}
.rw-pill.warn { border-color: rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.1); color: #b45309; }
.rw-pill.ok { border-color: rgba(26, 127, 55, 0.35); background: rgba(26, 127, 55, 0.1); color: #1a7f37; }

.rw-btn {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text);
  font: inherit; font-weight: 600; cursor: pointer; text-decoration: none; white-space: nowrap;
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
  width: 28px; height: 28px; display: grid; place-items: center; margin-right: 6px;
  border: 0; border-radius: 4px; background: transparent; color: var(--rw-text-muted); cursor: pointer;
}
.rw-icon-act:hover:not(:disabled) { background: var(--rw-hover); color: var(--rw-text); }
.rw-danger-act:hover:not(:disabled) { color: #c43625; background: rgba(196, 54, 37, 0.08); }

.rw-pager-bar {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 10px 16px; border-top: 1px solid var(--rw-divider); font-size: 12.5px;
}
.rw-pager-nav { display: inline-flex; align-items: center; gap: 6px; }
.rw-pager-btn {
  display: inline-flex; align-items: center; gap: 3px; height: 28px; padding: 0 9px;
  border: 1px solid var(--rw-border); border-radius: 4px; background: var(--rw-surface); color: var(--rw-text);
  font-size: 12.5px; cursor: pointer;
}
.rw-pager-btn:hover:not(:disabled) { border-color: var(--rw-pine); color: var(--rw-pine); background: var(--rw-pine-bg); }
.rw-pager-btn:disabled { opacity: 0.45; cursor: not-allowed; }
.rw-pager-page { padding: 0 8px; font-weight: 600; color: var(--rw-text); }

.rw-sub-empty { display: flex; align-items: center; justify-content: center; padding: 28px 16px; color: var(--rw-text-muted); font-size: 13px; flex: 1; }
.rw-sub-empty-col { flex-direction: column; gap: 8px; text-align: center; }
.rw-empty-lg { padding: 48px 18px; }
.rw-empty-ic { font-size: 30px; color: var(--rw-text-muted); opacity: 0.7; }
.rw-mono { font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace; }
.rw-muted { color: var(--rw-text-muted); }
.rw-spin { animation: rw-spin-rot 0.9s linear infinite; }
@keyframes rw-spin-rot { from { transform: rotate(0deg); } to { transform: rotate(360deg); } }

.rw-dialog-form { display: flex; flex-direction: column; gap: 12px; }
.rw-dialog-context {
  display: flex; flex-direction: column; gap: 4px; padding: 10px 12px; border-radius: 4px;
  background: var(--rw-banner); border: 1px solid var(--rw-border); font-size: 13px;
}
.rw-dialog-fields { display: flex; flex-direction: column; gap: 8px; }
.rw-dialog-fields label { font-size: 13px; font-weight: 600; color: var(--rw-text); }
.rw-dialog-hint { margin: 0; font-size: 13px; color: var(--rw-text-2); line-height: 1.6; }
.rw-dialog-warn { margin: 0; font-size: 12.5px; color: #b45309; line-height: 1.5; }
.rw-dialog-err { margin: 0; font-size: 12.5px; color: #c43625; }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-storage-split { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
