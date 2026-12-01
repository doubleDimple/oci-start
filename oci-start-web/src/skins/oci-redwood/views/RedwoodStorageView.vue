<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteLeave, onBeforeRouteUpdate, useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import StorageUploadDialog from '@/views/storage/components/StorageUploadDialog.vue'
import StoragePreviewDialog from '@/views/storage/components/StoragePreviewDialog.vue'
import { useStorageBrowser } from '@/views/storage/useStorageBrowser'
import {
  createStorageBucket,
  createStoragePar,
  createStoragePresignedUrl,
  deleteStorageBucket,
  deleteStorageObject,
  deleteStoragePar,
  getStorageBucketDetails,
  getStorageDownloadUrl,
  isStorageWriteUncertain,
  listStoragePars,
  storageError,
  updateStorageBucket,
  type StorageBucket,
  type StorageBucketContext,
  type StorageBucketDetails,
  type StorageBucketListingAction,
  type StorageCreateParResult,
  type StorageObject,
  type StorageObjectContext,
  type StorageParAccessType,
  type StorageParSummary,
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

// Right pane tabs: objects | pars | settings
const activeTab = ref<'objects' | 'pars' | 'settings'>('objects')

// Bucket real-time details & settings
const bucketDetail = ref<StorageBucketDetails | null>(null)
const bucketDetailLoading = ref(false)
const bucketDetailError = ref('')
const bucketSaving = ref(false)
const bucketForm = ref<{
  publicAccessType: AccessType
  versioning: 'Enabled' | 'Suspended' | ''
  autoTiering: 'Disabled' | 'InfrequentAccess'
}>({
  publicAccessType: 'NoPublicAccess',
  versioning: '',
  autoTiering: 'Disabled',
})

// Pre-Authenticated Requests (PAR)
const parItems = ref<StorageParSummary[]>([])
const parActiveCount = ref(0)
const parLoading = ref(false)
const parError = ref('')
const parRevokingId = ref('')
const parDrawerOpen = ref(false)
const parCreating = ref(false)
const parCreatedResult = ref<StorageCreateParResult | null>(null)
const parForm = ref<{
  name: string
  accessType: StorageParAccessType
  objectName: string
  bucketListingAction: StorageBucketListingAction
  ttlPreset: '3600' | '86400' | '604800' | '2592000' | '31536000' | 'custom'
  customExpires: string
}>({
  name: '',
  accessType: 'AnyObjectRead',
  objectName: '',
  bucketListingAction: 'Deny',
  ttlPreset: '86400',
  customExpires: '',
})

let bucketMetaSeq = 0
let parListSeq = 0

const isSingleObjectPar = computed(() =>
  parForm.value.accessType === 'ObjectRead'
  || parForm.value.accessType === 'ObjectWrite'
  || parForm.value.accessType === 'ObjectReadWrite',
)

const parAccessOptions: Array<{ value: StorageParAccessType; zh: string; en: string; descZh: string; descEn: string }> = [
  { value: 'AnyObjectRead', zh: '整桶 / 前缀只读', en: 'All Objects Read', descZh: '允许通过外链读取桶内任意（或指定前缀）对象', descEn: 'Read any object (or matching prefix) in bucket' },
  { value: 'AnyObjectWrite', zh: '整桶 / 前缀上传', en: 'All Objects Write', descZh: '适合脚本 / CI 定时 PUT 上传备份文件，不暴露已有文件', descEn: 'Upload backups via HTTP PUT without exposing existing files' },
  { value: 'AnyObjectReadWrite', zh: '整桶 / 前缀读写', en: 'All Objects Read & Write', descZh: '允许读写桶内任意（或指定前缀）对象', descEn: 'Read and write any object in bucket' },
  { value: 'ObjectRead', zh: '单对象下载', en: 'Single Object Read', descZh: '仅限下载指定的单个文件', descEn: 'Download a single specific object' },
  { value: 'ObjectWrite', zh: '单对象上传', en: 'Single Object Write', descZh: '仅限上传/覆盖指定的单个文件', descEn: 'Upload or overwrite a single specific object' },
  { value: 'ObjectReadWrite', zh: '单对象读写', en: 'Single Object Read & Write', descZh: '仅限读写指定的单个文件', descEn: 'Read and write a single specific object' },
]

const bucketUsagePercent = computed(() => {
  const size = bucketDetail.value?.approximateSize
  const limit = bucketDetail.value?.freeLimitBytes || 20 * 1024 * 1024 * 1024
  if (size == null || size <= 0 || limit <= 0) return 0
  return Math.min(100, Math.round((size / limit) * 1000) / 10)
})

const createdParCurlSnippet = computed(() => {
  const created = parCreatedResult.value
  if (!created?.fullUrl) return ''
  const url = created.fullUrl
  const type = String(created.accessType || '')
  if (type.includes('Write') && !type.includes('Read')) {
    const suffix = type.startsWith('AnyObject') ? 'backup.tar.gz' : ''
    return `curl -X PUT --data-binary '@./local-file' "${url}${suffix}"`
  }
  if (type.startsWith('AnyObject')) {
    return `curl -L -o output.file "${url}<object-name>"`
  }
  return `curl -L -o output.file "${url}"`
})

function parAccessLabel(type: string) {
  const found = parAccessOptions.find(item => item.value === type)
  return found ? (isEn.value ? found.en : found.zh) : type || '—'
}

async function loadBucketDetails() {
  const ctx = context.value
  if (!ctx) {
    bucketDetail.value = null
    return
  }
  const seq = ++bucketMetaSeq
  bucketDetailLoading.value = true
  bucketDetailError.value = ''
  try {
    const detail = await getStorageBucketDetails(ctx)
    if (disposed || seq !== bucketMetaSeq) return
    bucketDetail.value = detail
    const pub = accessTypes.includes(detail.publicAccessType as AccessType)
      ? (detail.publicAccessType as AccessType)
      : 'NoPublicAccess'
    bucketForm.value = {
      publicAccessType: pub,
      versioning: detail.versioning === 'Enabled' || detail.versioning === 'Suspended' ? detail.versioning : '',
      autoTiering: detail.autoTiering === 'InfrequentAccess' ? 'InfrequentAccess' : 'Disabled',
    }
  } catch (err) {
    if (disposed || seq !== bucketMetaSeq) return
    bucketDetailError.value = errorText(err)
  } finally {
    if (!disposed && seq === bucketMetaSeq) bucketDetailLoading.value = false
  }
}

async function saveBucketSettings() {
  const ctx = context.value
  if (!ctx || bucketSaving.value) return
  bucketSaving.value = true
  try {
    const updated = await updateStorageBucket({
      ...ctx,
      publicAccessType: bucketForm.value.publicAccessType,
      versioning: bucketForm.value.versioning || undefined,
      autoTiering: bucketForm.value.autoTiering,
    })
    if (disposed) return
    bucketDetail.value = updated
    if (selectedBucket.value) {
      selectedBucket.value.publicAccess = updated.publicAccessType
    }
    ElMessage.success(isEn.value ? 'Bucket settings updated' : '存储桶属性已更新')
  } catch (err) {
    ElMessage.error(errorText(err))
  } finally {
    if (!disposed) bucketSaving.value = false
  }
}

async function loadPars() {
  const ctx = context.value
  if (!ctx) {
    parItems.value = []
    parActiveCount.value = 0
    return
  }
  const seq = ++parListSeq
  parLoading.value = true
  parError.value = ''
  try {
    const res = await listStoragePars(ctx)
    if (disposed || seq !== parListSeq) return
    parItems.value = res.items
    parActiveCount.value = res.activeCount
  } catch (err) {
    if (disposed || seq !== parListSeq) return
    parError.value = errorText(err)
  } finally {
    if (!disposed && seq === parListSeq) parLoading.value = false
  }
}

function openCreateParDrawer(presetObjectName = '') {
  parCreatedResult.value = null
  const defaultExpiry = new Date(Date.now() + 7 * 86400 * 1000).toISOString().slice(0, 16)
  parForm.value = {
    name: '',
    accessType: presetObjectName ? 'ObjectRead' : 'AnyObjectRead',
    objectName: presetObjectName,
    bucketListingAction: 'Deny',
    ttlPreset: '86400',
    customExpires: defaultExpiry,
  }
  parDrawerOpen.value = true
}

async function submitCreatePar() {
  const ctx = context.value
  if (!ctx || parCreating.value) return
  if (isSingleObjectPar.value && !parForm.value.objectName.trim()) {
    ElMessage.warning(isEn.value ? 'Object name is required for single-object PAR' : '单对象模式必须填写对象名称')
    return
  }
  let validitySeconds: number | undefined
  let timeExpires: string | undefined
  if (parForm.value.ttlPreset === 'custom') {
    if (!parForm.value.customExpires) {
      ElMessage.warning(isEn.value ? 'Please select an expiration time' : '请选择自定义过期时间')
      return
    }
    const parsed = new Date(parForm.value.customExpires)
    if (Number.isNaN(parsed.getTime()) || parsed.getTime() <= Date.now() + 60_000) {
      ElMessage.warning(isEn.value ? 'Expiration must be at least 1 minute in the future' : '过期时间需晚于当前时间至少 1 分钟')
      return
    }
    timeExpires = parsed.toISOString()
  } else {
    validitySeconds = Number(parForm.value.ttlPreset)
  }
  parCreating.value = true
  try {
    const created = await createStoragePar({
      ...ctx,
      name: parForm.value.name.trim() || undefined,
      accessType: parForm.value.accessType,
      objectName: parForm.value.objectName.trim() || undefined,
      bucketListingAction: isSingleObjectPar.value ? undefined : parForm.value.bucketListingAction,
      validitySeconds,
      timeExpires,
    })
    if (disposed) return
    parCreatedResult.value = created
    ElMessage.success(isEn.value ? 'Pre-Authenticated Request created' : '预认证请求 (PAR) 已创建')
    void loadPars()
  } catch (err) {
    ElMessage.error(errorText(err))
  } finally {
    if (!disposed) parCreating.value = false
  }
}

async function revokePar(item: StorageParSummary) {
  const ctx = context.value
  if (!ctx || parRevokingId.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Revoke PAR "${item.name || item.id}" immediately? Any client using this URL will lose access.`
        : `确认立即吊销预认证请求「${item.name || item.id}」？吊销后持有该外链的客户端将立刻失效。`,
      isEn.value ? 'Revoke PAR' : '吊销预认证请求',
      { type: 'warning', confirmButtonText: isEn.value ? 'Revoke' : '确认吊销', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  parRevokingId.value = item.id
  try {
    await deleteStoragePar({ ...ctx, parId: item.id })
    ElMessage.success(isEn.value ? 'PAR revoked' : '已吊销预认证请求')
    void loadPars()
  } catch (err) {
    ElMessage.error(errorText(err))
  } finally {
    if (!disposed) parRevokingId.value = ''
  }
}

async function copyPlainText(textVal: string) {
  if (!textVal) return
  try {
    await navigator.clipboard.writeText(textVal)
    ElMessage.success(t('redwood.copied'))
  } catch {
    ElMessage.error(t('redwood.copyFailed'))
  }
}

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
  bucketDetail.value = null
  parItems.value = []
  parActiveCount.value = 0
  activeTab.value = 'objects'
})

watch(
  () => context.value,
  next => {
    bucketDetail.value = null
    parItems.value = []
    parActiveCount.value = 0
    if (next) {
      void loadBucketDetails()
      void loadPars()
    }
  },
  { immediate: true },
)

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

      <!-- Right: Objects / PAR / Bucket Settings Workspace -->
      <section class="rw-card rw-object-pane" :aria-busy="objects.loading || parLoading || bucketDetailLoading">
        <div class="rw-card-head rw-object-head">
          <div class="rw-object-title">
            <div class="rw-head-title-wrap">
              <h3>{{ selectedBucket?.name || t('storageManagement.objects') }}</h3>
              <span v-if="selectedBucket" class="rw-pill" :class="accessTone(bucketDetail?.publicAccessType || selectedBucket.publicAccess)">
                {{ accessLabel(bucketDetail?.publicAccessType || selectedBucket.publicAccess) }}
              </span>
              <span v-if="bucketDetail?.approximateSize != null" class="rw-pill rw-mono">
                {{ fileSize(bucketDetail.approximateSize) }}
              </span>
            </div>
            <div v-if="selectedBucket" class="rw-object-ns">
              <span class="rw-muted">{{ t('storageManagement.namespace') }}:</span>
              <RedwoodCopyValue :value="selectedBucket.namespace" />
            </div>
          </div>

          <div class="rw-object-tools">
            <template v-if="activeTab === 'objects'">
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
            </template>

            <template v-else-if="activeTab === 'pars'">
              <button
                type="button"
                class="rw-btn rw-btn-xs"
                :disabled="busy || !context || parLoading"
                @click="loadPars()"
              >
                <i class="i-mdi-refresh" :class="{ 'rw-spin': parLoading }" aria-hidden="true" />
                <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
              </button>
              <button
                type="button"
                class="rw-btn rw-btn-xs rw-btn-primary"
                :disabled="contextLocked || !context"
                @click="openCreateParDrawer()"
              >
                <i class="i-mdi-link-plus" aria-hidden="true" />
                <span>{{ isEn ? 'Create PAR' : '创建 PAR 外链' }}</span>
              </button>
            </template>

            <template v-else>
              <button
                type="button"
                class="rw-btn rw-btn-xs"
                :disabled="busy || !context || bucketDetailLoading"
                @click="loadBucketDetails()"
              >
                <i class="i-mdi-refresh" :class="{ 'rw-spin': bucketDetailLoading }" aria-hidden="true" />
                <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
              </button>
            </template>
          </div>
        </div>

        <!-- Underline Tabs for Bucket Sub-Resources -->
        <div v-if="selectedBucket" class="rw-sto-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            class="rw-sto-tab"
            :class="{ active: activeTab === 'objects' }"
            :aria-selected="activeTab === 'objects'"
            @click="activeTab = 'objects'"
          >
            <i class="i-mdi-file-multiple-outline" aria-hidden="true" />
            <span>{{ isEn ? 'Objects' : '对象列表' }}</span>
            <span class="rw-tab-cnt rw-mono">{{ objects.rows.length }}</span>
          </button>
          <button
            type="button"
            role="tab"
            class="rw-sto-tab"
            :class="{ active: activeTab === 'pars' }"
            :aria-selected="activeTab === 'pars'"
            @click="activeTab = 'pars'"
          >
            <i class="i-mdi-link-variant" aria-hidden="true" />
            <span>{{ isEn ? 'Pre-Authenticated Requests (PAR)' : '预认证外链 (PAR)' }}</span>
            <span class="rw-tab-cnt rw-mono">{{ parActiveCount }}</span>
          </button>
          <button
            type="button"
            role="tab"
            class="rw-sto-tab"
            :class="{ active: activeTab === 'settings' }"
            :aria-selected="activeTab === 'settings'"
            @click="activeTab = 'settings'"
          >
            <i class="i-mdi-tune-vertical" aria-hidden="true" />
            <span>{{ isEn ? 'Bucket Settings & Quota' : '存储桶属性与配额' }}</span>
          </button>
        </div>

        <div v-if="!selectedBucket" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
          <i class="i-mdi-folder-open-outline rw-empty-ic" aria-hidden="true" />
          <span>{{ t('storageManagement.chooseBucketHint') }}</span>
        </div>

        <!-- Tab 1: Objects -->
        <div v-else-if="activeTab === 'objects'" class="rw-tab-panel" v-loading="objects.loading">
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

          <div v-if="!objects.loading && !visibleObjects.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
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
                        @click="openCreateParDrawer(row.name)"
                      >
                        <i class="i-mdi-link-variant" aria-hidden="true" />
                        <span>{{ isEn ? 'PAR' : '外链' }}</span>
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

          <div class="rw-pager-bar">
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
        </div>

        <!-- Tab 2: Pre-Authenticated Requests (PAR) -->
        <div v-else-if="activeTab === 'pars'" class="rw-tab-panel" v-loading="parLoading">
          <div class="rw-par-info-bar">
            <i class="i-mdi-information-outline" aria-hidden="true" />
            <span>{{ isEn
              ? 'Pre-Authenticated Requests grant timed direct HTTP read/write access to objects or the entire bucket without exposing API keys.'
              : '预认证请求 (PAR) 可在不暴露 API 密钥的前提下，为单个文件或整个存储桶生成带过期时间的直连下载 / curl 上传外链，支持随时吊销。' }}</span>
          </div>

          <PageErrorNotice v-if="parError" class="rw-pane-err">
            <span>{{ parError }}</span>
            <GhostBtn :disabled="parLoading" @click="loadPars">{{ t('storageManagement.retry') }}</GhostBtn>
          </PageErrorNotice>

          <div v-if="!parLoading && !parItems.length" class="rw-sub-empty rw-sub-empty-col rw-empty-lg">
            <i class="i-mdi-link-variant-off rw-empty-ic" aria-hidden="true" />
            <span>{{ isEn ? 'No Pre-Authenticated Requests in this bucket yet.' : '当前存储桶暂无预认证请求 (PAR)' }}</span>
            <button type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="openCreateParDrawer()">
              <i class="i-mdi-link-plus" aria-hidden="true" />
              <span>{{ isEn ? 'Create PAR' : '创建 PAR 外链' }}</span>
            </button>
          </div>

          <div v-else class="rw-table-wrap">
            <table class="rw-data-table">
              <thead>
                <tr>
                  <th scope="col">{{ isEn ? 'Name / ID' : '名称 / ID' }}</th>
                  <th scope="col">{{ isEn ? 'Access Scope' : '权限模式' }}</th>
                  <th scope="col">{{ isEn ? 'Target / Prefix' : '作用对象 / 前缀' }}</th>
                  <th scope="col">{{ isEn ? 'Status / Expires' : '状态 / 过期时间' }}</th>
                  <th scope="col" class="act">{{ t('storageManagement.actions') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="par in parItems" :key="par.id">
                  <td>
                    <div class="rw-par-name-cell">
                      <span class="rw-par-name">{{ par.name || '—' }}</span>
                      <RedwoodCopyValue :value="par.id" compact :head-chars="10" :tail-chars="6" />
                    </div>
                  </td>
                  <td>
                    <div class="rw-par-scope-cell">
                      <span class="rw-pill">{{ parAccessLabel(par.accessType) }}</span>
                      <span v-if="par.bucketListingAction === 'ListObjects'" class="rw-pill ok">
                        {{ isEn ? 'ListObjects' : '允许列举' }}
                      </span>
                    </div>
                  </td>
                  <td class="rw-mono">
                    <span v-if="par.objectName" :title="par.objectName">{{ par.objectName }}</span>
                    <span v-else class="rw-muted">{{ isEn ? 'Entire Bucket' : '整个存储桶' }}</span>
                  </td>
                  <td>
                    <div class="rw-par-status-cell">
                      <span class="rw-pill" :class="par.expired ? 'neutral' : 'ok'">
                        {{ par.expired ? (isEn ? 'Expired' : '已过期') : (isEn ? 'Active' : '生效中') }}
                      </span>
                      <span class="rw-mono rw-muted">{{ formatDate(par.timeExpires) }}</span>
                    </div>
                  </td>
                  <td class="act">
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-danger-outline"
                      :disabled="parRevokingId === par.id"
                      @click="revokePar(par)"
                    >
                      <i class="i-mdi-link-off" aria-hidden="true" />
                      <span>{{ isEn ? 'Revoke' : '吊销' }}</span>
                    </button>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- Tab 3: Bucket Settings & Quota -->
        <div v-else class="rw-tab-panel rw-settings-panel" v-loading="bucketDetailLoading">
          <PageErrorNotice v-if="bucketDetailError" class="rw-pane-err">
            <span>{{ bucketDetailError }}</span>
            <GhostBtn :disabled="bucketDetailLoading" @click="loadBucketDetails">{{ t('storageManagement.retry') }}</GhostBtn>
          </PageErrorNotice>

          <div v-if="bucketDetail" class="rw-settings-grid">
            <div class="rw-settings-card">
              <div class="rw-settings-head">
                <h4>{{ isEn ? 'Storage Usage & Free Tier Reference' : '存储桶容量与免费额度参考' }}</h4>
                <span class="rw-pill ok">Always Free · 20 GiB</span>
              </div>
              <div class="rw-quota-bar-wrap">
                <div class="rw-quota-meta">
                  <span>{{ isEn ? 'Current Bucket Size' : '当前桶近似占用' }}</span>
                  <strong class="rw-mono">{{ fileSize(bucketDetail.approximateSize) }} / 20 GiB ({{ bucketUsagePercent }}%)</strong>
                </div>
                <div class="rw-quota-track">
                  <div class="rw-quota-fill" :style="{ width: `${bucketUsagePercent}%` }" />
                </div>
              </div>
              <dl class="rw-kv-list">
                <div>
                  <dt>{{ isEn ? 'Approximate Objects' : '近似对象总数' }}</dt>
                  <dd class="rw-mono">{{ bucketDetail.approximateCount ?? '—' }}</dd>
                </div>
                <div>
                  <dt>{{ isEn ? 'Storage Tier' : '存储层' }}</dt>
                  <dd class="rw-mono">{{ bucketDetail.storageTier }}</dd>
                </div>
                <div>
                  <dt>{{ isEn ? 'Created At' : '创建时间' }}</dt>
                  <dd class="rw-mono">{{ formatDate(bucketDetail.timeCreated) }}</dd>
                </div>
                <div v-if="bucketDetail.id">
                  <dt>Bucket OCID</dt>
                  <dd><RedwoodCopyValue :value="bucketDetail.id" compact /></dd>
                </div>
              </dl>
            </div>

            <div class="rw-settings-card">
              <div class="rw-settings-head">
                <h4>{{ isEn ? 'Visibility & Protection Policies' : '访问权限与存储策略' }}</h4>
              </div>
              <div class="rw-settings-form">
                <div class="rw-field">
                  <label>{{ isEn ? 'Public Visibility' : '公共访问权限 (Visibility)' }}</label>
                  <el-select v-model="bucketForm.publicAccessType" :disabled="bucketSaving" style="width: 100%">
                    <el-option v-for="value in accessTypes" :key="value" :value="value" :label="accessLabel(value)" />
                  </el-select>
                  <span class="rw-field-hint">{{ isEn ? 'Private buckets can still share individual files via timed PAR links.' : '私有桶同样可以通过上方 PAR 功能按需生成带有效期的直连外链。' }}</span>
                </div>

                <div class="rw-field">
                  <label>{{ isEn ? 'Object Versioning' : '对象版本控制 (Versioning)' }}</label>
                  <el-select v-model="bucketForm.versioning" :disabled="bucketSaving" clearable :placeholder="bucketDetail.versioning" style="width: 100%">
                    <el-option value="Enabled" :label="isEn ? 'Enabled (keep previous versions)' : '启用 (Enabled · 保留历史版本防误删)'" />
                    <el-option value="Suspended" :label="isEn ? 'Suspended (stop creating new versions)' : '暂停 (Suspended · 不再生成新版本)'" />
                  </el-select>
                </div>

                <div class="rw-field">
                  <label>{{ isEn ? 'Auto-Tiering' : '自动分层 (Auto-Tiering)' }}</label>
                  <el-select v-model="bucketForm.autoTiering" :disabled="bucketSaving" style="width: 100%">
                    <el-option value="Disabled" :label="isEn ? 'Disabled (Standard only)' : '关闭 (Disabled · 仅标准存储)'" />
                    <el-option value="InfrequentAccess" :label="isEn ? 'Infrequent Access (auto optimize cold objects)' : '自动转为低频访问 (InfrequentAccess)'" />
                  </el-select>
                </div>

                <div class="rw-settings-actions">
                  <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="bucketSaving" @click="saveBucketSettings">
                    <i class="i-mdi-content-save-outline" aria-hidden="true" />
                    <span>{{ bucketSaving ? (isEn ? 'Saving…' : '保存中…') : (isEn ? 'Save Changes' : '保存属性配置') }}</span>
                  </button>
                </div>
              </div>
            </div>
          </div>
        </div>
      </section>
    </div>

    <StorageUploadDialog v-model="uploadOpen" :context="context" @busy="uploadBusy = $event" @changed="afterUploadChanged" />
    <StoragePreviewDialog v-model="previewOpen" :target="previewTarget" :size="previewSize" />

    <!-- Right Slide-Over Drawer: Create Pre-Authenticated Request (PAR) -->
    <el-drawer
      v-model="parDrawerOpen"
      direction="rtl"
      size="520px"
      append-to-body
      :title="isEn ? 'Create Pre-Authenticated Request (PAR)' : '创建预认证请求 (PAR 外链)'"
      :close-on-click-modal="!parCreating"
    >
      <div class="rw-par-drawer">
        <div v-if="selectedBucket" class="rw-dialog-context rw-mono">
          <strong>{{ selectedBucket.name }}</strong>
          <span>{{ selectedBucket.namespace }}</span>
        </div>

        <!-- Created Result Panel -->
        <div v-if="parCreatedResult" class="rw-par-created-box">
          <div class="rw-par-created-warn">
            <i class="i-mdi-alert-circle-outline" aria-hidden="true" />
            <span>{{ isEn
              ? 'This full PAR URL is shown ONLY ONCE. Copy and save it now — it cannot be retrieved later.'
              : '该完整预认证外链仅在此处展示一次，关闭后云端无法再次查看，请立即复制保存。' }}</span>
          </div>

          <div class="rw-field">
            <label>{{ isEn ? 'Pre-Authenticated Request URL' : '预认证直连外链 (PAR URL)' }}</label>
            <el-input :model-value="parCreatedResult.fullUrl" type="textarea" :rows="3" readonly />
            <div class="rw-par-copy-row">
              <button type="button" class="rw-btn rw-btn-xs rw-btn-primary" @click="copyPlainText(parCreatedResult.fullUrl)">
                <i class="i-mdi-content-copy" aria-hidden="true" />
                <span>{{ isEn ? 'Copy URL' : '复制外链' }}</span>
              </button>
              <span class="rw-muted rw-mono">{{ isEn ? 'Expires:' : '到期：' }} {{ formatDate(parCreatedResult.timeExpires) }}</span>
            </div>
          </div>

          <div v-if="createdParCurlSnippet" class="rw-field">
            <label>{{ isEn ? 'Quick curl Command' : '快捷 curl 命令示例' }}</label>
            <pre class="rw-code-block rw-mono">{{ createdParCurlSnippet }}</pre>
            <div class="rw-par-copy-row">
              <button type="button" class="rw-btn rw-btn-xs" @click="copyPlainText(createdParCurlSnippet)">
                <i class="i-mdi-console" aria-hidden="true" />
                <span>{{ isEn ? 'Copy curl' : '复制 curl 命令' }}</span>
              </button>
            </div>
          </div>

          <div class="rw-drawer-foot">
            <button type="button" class="rw-btn rw-btn-sm" @click="parCreatedResult = null">
              {{ isEn ? 'Create Another' : '继续创建' }}
            </button>
            <button type="button" class="rw-btn rw-btn-sm rw-btn-primary" @click="parDrawerOpen = false">
              {{ isEn ? 'Done' : '完成' }}
            </button>
          </div>
        </div>

        <!-- Create Form -->
        <form v-else class="rw-settings-form" @submit.prevent="submitCreatePar">
          <div class="rw-field">
            <label>{{ isEn ? 'Name (optional)' : '名称（可选）' }}</label>
            <el-input
              v-model="parForm.name"
              :disabled="parCreating"
              :placeholder="isEn ? 'Auto-generated if left blank' : '留空则自动生成，如 PAR-AnyObjectRead-...'"
            />
          </div>

          <div class="rw-field">
            <label>{{ isEn ? 'Access Type' : '权限范围与模式' }}</label>
            <el-select v-model="parForm.accessType" :disabled="parCreating" style="width: 100%">
              <el-option
                v-for="opt in parAccessOptions"
                :key="opt.value"
                :value="opt.value"
                :label="isEn ? `${opt.en} (${opt.value})` : `${opt.zh} (${opt.value})`"
              />
            </el-select>
            <span class="rw-field-hint">
              {{ parAccessOptions.find(o => o.value === parForm.accessType)?.[isEn ? 'descEn' : 'descZh'] }}
            </span>
          </div>

          <div class="rw-field">
            <label>
              {{ isSingleObjectPar
                ? (isEn ? 'Target Object Name *' : '目标对象名称（必填）*')
                : (isEn ? 'Object Name Prefix (optional)' : '对象前缀过滤（可选，留空覆盖整桶）') }}
            </label>
            <el-input
              v-model="parForm.objectName"
              :disabled="parCreating"
              :placeholder="isSingleObjectPar ? 'path/to/file.zip' : 'backups/2026/'"
            />
          </div>

          <div v-if="!isSingleObjectPar" class="rw-field">
            <label>{{ isEn ? 'Bucket Listing Action' : '存储桶列举权限' }}</label>
            <el-radio-group v-model="parForm.bucketListingAction" :disabled="parCreating">
              <el-radio value="Deny">{{ isEn ? 'Deny listing (recommended)' : '禁止列举对象列表（推荐）' }}</el-radio>
              <el-radio value="ListObjects">{{ isEn ? 'Allow listing objects' : '允许列举对象列表' }}</el-radio>
            </el-radio-group>
          </div>

          <div class="rw-field">
            <label>{{ isEn ? 'Expiration' : '有效期' }}</label>
            <el-select v-model="parForm.ttlPreset" :disabled="parCreating" style="width: 100%">
              <el-option value="3600" :label="isEn ? '1 Hour' : '1 小时'" />
              <el-option value="86400" :label="isEn ? '24 Hours (1 Day)' : '24 小时（1 天）'" />
              <el-option value="604800" :label="isEn ? '7 Days' : '7 天'" />
              <el-option value="2592000" :label="isEn ? '30 Days' : '30 天'" />
              <el-option value="31536000" :label="isEn ? '1 Year' : '1 年'" />
              <el-option value="custom" :label="isEn ? 'Custom Date & Time' : '自定义过期时间'" />
            </el-select>
          </div>

          <div v-if="parForm.ttlPreset === 'custom'" class="rw-field">
            <label>{{ isEn ? 'Custom Expiration (Local Time)' : '自定义过期时间' }}</label>
            <input v-model="parForm.customExpires" type="datetime-local" class="rw-datetime-input" :disabled="parCreating" />
          </div>

          <div class="rw-drawer-foot">
            <button type="button" class="rw-btn rw-btn-sm" :disabled="parCreating" @click="parDrawerOpen = false">
              {{ t('storageManagement.cancel') }}
            </button>
            <button type="submit" class="rw-btn rw-btn-sm rw-btn-primary" :disabled="parCreating">
              <i class="i-mdi-link-plus" aria-hidden="true" />
              <span>{{ parCreating ? (isEn ? 'Creating…' : '创建中…') : (isEn ? 'Create PAR' : '立即生成外链') }}</span>
            </button>
          </div>
        </form>
      </div>
    </el-drawer>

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

.rw-sto-tabs {
  display: flex; align-items: center; gap: 4px; padding: 0 16px;
  border-bottom: 1px solid var(--rw-border); background: var(--rw-surface); overflow-x: auto;
}
.rw-sto-tab {
  display: inline-flex; align-items: center; gap: 6px; padding: 10px 12px;
  border: 0; border-bottom: 2px solid transparent; background: transparent;
  color: var(--rw-text-2); font: inherit; font-size: 13px; font-weight: 600; cursor: pointer; white-space: nowrap;
  transition: color 140ms ease, border-color 140ms ease;
}
.rw-sto-tab:hover { color: var(--rw-text); }
.rw-sto-tab.active { color: var(--rw-pine); border-bottom-color: var(--rw-pine); }
.rw-tab-cnt {
  padding: 0 6px; border-radius: 999px; font-size: 11px; line-height: 18px;
  background: var(--rw-banner); color: var(--rw-text-2); border: 1px solid var(--rw-border);
}
.rw-sto-tab.active .rw-tab-cnt { background: var(--rw-pine-bg); color: var(--rw-pine); border-color: var(--rw-pine-border); }

.rw-tab-panel { display: flex; flex-direction: column; flex: 1; min-height: 320px; position: relative; }
.rw-par-info-bar {
  display: flex; align-items: flex-start; gap: 8px; padding: 10px 16px;
  border-bottom: 1px solid var(--rw-divider); background: var(--rw-banner); font-size: 12.5px; color: var(--rw-text-2); line-height: 1.5;
}
.rw-par-info-bar > i { font-size: 16px; color: var(--rw-pine); margin-top: 1px; flex: none; }
.rw-par-name-cell { display: flex; flex-direction: column; gap: 3px; }
.rw-par-name { font-weight: 600; color: var(--rw-text); font-size: 13px; }
.rw-par-scope-cell { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.rw-par-status-cell { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; font-size: 12px; }

.rw-settings-panel { padding: 16px; }
.rw-settings-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.rw-settings-card {
  border: 1px solid var(--rw-border); border-radius: 6px; background: var(--rw-surface);
  padding: 16px; display: flex; flex-direction: column; gap: 14px;
}
.rw-settings-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.rw-settings-head h4 { margin: 0; font-size: 14px; font-weight: 600; color: var(--rw-text); }
.rw-quota-bar-wrap { display: flex; flex-direction: column; gap: 6px; }
.rw-quota-meta { display: flex; align-items: center; justify-content: space-between; gap: 8px; font-size: 12.5px; color: var(--rw-text-2); }
.rw-quota-track { height: 8px; border-radius: 4px; background: var(--rw-banner); border: 1px solid var(--rw-border); overflow: hidden; }
.rw-quota-fill { height: 100%; background: var(--rw-pine); transition: width 240ms ease; }
.rw-kv-list { margin: 0; display: flex; flex-direction: column; gap: 10px; }
.rw-kv-list > div { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding-top: 8px; border-top: 1px solid var(--rw-divider); }
.rw-kv-list dt { font-size: 12.5px; color: var(--rw-text-muted); }
.rw-kv-list dd { margin: 0; font-size: 13px; color: var(--rw-text); text-align: right; }

.rw-settings-form { display: flex; flex-direction: column; gap: 14px; }
.rw-field { display: flex; flex-direction: column; gap: 6px; }
.rw-field label { font-size: 12.5px; font-weight: 600; color: var(--rw-text); }
.rw-field-hint { font-size: 12px; color: var(--rw-text-muted); line-height: 1.5; }
.rw-settings-actions { display: flex; justify-content: flex-end; padding-top: 4px; }

.rw-par-drawer { display: flex; flex-direction: column; gap: 16px; }
.rw-par-created-box { display: flex; flex-direction: column; gap: 14px; }
.rw-par-created-warn {
  display: flex; align-items: flex-start; gap: 8px; padding: 10px 12px; border-radius: 4px;
  border: 1px solid rgba(180, 83, 9, 0.35); background: rgba(180, 83, 9, 0.08); color: #b45309; font-size: 12.5px; line-height: 1.5;
}
.rw-par-created-warn > i { font-size: 17px; flex: none; margin-top: 1px; }
.rw-par-copy-row { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; font-size: 12px; }
.rw-code-block {
  margin: 0; padding: 10px 12px; border-radius: 4px; border: 1px solid var(--rw-border);
  background: var(--rw-banner); color: var(--rw-text); font-size: 12px; overflow-x: auto; white-space: pre-wrap; word-break: break-all;
}
.rw-datetime-input {
  height: 32px; padding: 0 10px; border: 1px solid var(--rw-border); border-radius: 4px;
  background: var(--rw-surface); color: var(--rw-text); font: inherit; font-size: 13px;
}
.rw-drawer-foot { display: flex; align-items: center; justify-content: flex-end; gap: 8px; padding-top: 8px; border-top: 1px solid var(--rw-divider); }

@media (max-width: 1100px) {
  .rw-kpi-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .rw-storage-split { grid-template-columns: 1fr; }
  .rw-settings-grid { grid-template-columns: 1fr; }
}
@media (max-width: 640px) {
  .rw-kpi-grid { grid-template-columns: 1fr; }
}
</style>
