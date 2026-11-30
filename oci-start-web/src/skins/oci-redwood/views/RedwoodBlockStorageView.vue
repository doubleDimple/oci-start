<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { isCancel } from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import {
  attachOciBlockVolume,
  copyOciBootVolumeBackup,
  copyOciVolumeBackup,
  createOciBlockVolume,
  createOciBootVolumeBackup,
  createOciVolumeBackup,
  deleteOciBlockVolume,
  deleteOciBootVolume,
  deleteOciBootVolumeBackup,
  deleteOciVolumeBackup,
  detachOciBlockVolume,
  getOciBlockStorageOverview,
  updateOciBlockVolume,
  updateOciBootVolume,
  type OciBlockStorageOverview,
  type OciBlockVolumeItem,
  type OciBootVolumeBackupItem,
  type OciBootVolumeItem,
  type OciVolumeBackupItem,
} from '@/api/ociBlockStorage'
import { tenantError } from '@/api/tenant'
import RedwoodCopyValue from '../components/RedwoodCopyValue.vue'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

type ActiveTab = 'blockVolumes' | 'bootVolumes' | 'bootBackups' | 'volumeBackups'

const { locale } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value.startsWith('en'))

const tenantId = computed(() => {
  if (scope.effectiveTenantId) return scope.effectiveTenantId
  return typeof route.query.tenantId === 'string' ? route.query.tenantId.trim() : ''
})

const activeTenantTitle = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  return overview.value?.tenantName || (tenantId.value ? `#${tenantId.value}` : '')
})

const activeRegionLabel = computed(
  () => scope.activeRegion?.region || overview.value?.regionLabel || overview.value?.region || scope.activeAccount?.region || '',
)

const activeTab = ref<ActiveTab>('blockVolumes')
const overview = ref<OciBlockStorageOverview | null>(null)
const loading = ref(false)
const error = ref('')
const submitting = ref(false)
const search = ref('')
const attachFilter = ref<'ALL' | 'ATTACHED' | 'DETACHED'>('ALL')

let controller: AbortController | undefined
let reqSeq = 0
let disposed = false

const canManage = computed(() => Boolean(overview.value?.canManage))
const canDeleteBootVolume = computed(() => Boolean(overview.value?.canDeleteBootVolume))

const summary = computed(() => overview.value?.summary || {
  blockVolumeCount: 0,
  attachedBlockVolumeCount: 0,
  blockVolumeTotalGb: 0,
  bootVolumeCount: 0,
  unattachedBootVolumeCount: 0,
  bootVolumeTotalGb: 0,
  totalStorageGb: 0,
  freeStorageLimitGb: 200,
  bootBackupCount: 0,
  volumeBackupCount: 0,
  totalBackupCount: 0,
  freeBackupLimit: 5,
  totalBackupUniqueGb: 0,
})

const storageUsagePct = computed(() => {
  const limit = Math.max(1, summary.value.freeStorageLimitGb || 200)
  return Math.min(100, Math.round((summary.value.totalStorageGb / limit) * 100))
})

const backupUsagePct = computed(() => {
  const limit = Math.max(1, summary.value.freeBackupLimit || 5)
  return Math.min(100, Math.round((summary.value.totalBackupCount / limit) * 100))
})

const filteredBlockVolumes = computed(() => {
  const q = search.value.trim().toLowerCase()
  return (overview.value?.blockVolumes || []).filter(item => {
    if (attachFilter.value === 'ATTACHED' && !item.attached) return false
    if (attachFilter.value === 'DETACHED' && item.attached) return false
    if (!q) return true
    return `${item.displayName} ${item.id} ${item.availabilityDomain} ${item.attachedInstanceName}`.toLowerCase().includes(q)
  })
})

const filteredBootVolumes = computed(() => {
  const q = search.value.trim().toLowerCase()
  return (overview.value?.bootVolumes || []).filter(item => {
    if (attachFilter.value === 'ATTACHED' && !item.attached) return false
    if (attachFilter.value === 'DETACHED' && item.attached) return false
    if (!q) return true
    return `${item.displayName} ${item.id} ${item.availabilityDomain} ${item.attachedInstanceName}`.toLowerCase().includes(q)
  })
})

const filteredBootBackups = computed(() => {
  const q = search.value.trim().toLowerCase()
  return (overview.value?.bootVolumeBackups || []).filter(item => {
    if (!q) return true
    return `${item.displayName} ${item.id} ${item.bootVolumeName} ${item.bootVolumeId} ${item.type}`.toLowerCase().includes(q)
  })
})

const filteredVolumeBackups = computed(() => {
  const q = search.value.trim().toLowerCase()
  return (overview.value?.volumeBackups || []).filter(item => {
    if (!q) return true
    return `${item.displayName} ${item.id} ${item.volumeName} ${item.volumeId} ${item.type}`.toLowerCase().includes(q)
  })
})

const otherSubscribedRegions = computed(() => {
  const current = (overview.value?.region || '').toLowerCase()
  return (overview.value?.subscribedRegions || []).filter(
    r => r.regionName.toLowerCase() !== current,
  )
})

const vpusOptions = computed(() => [
  { value: 0, label: isEn.value ? '0 VPUs/GB (Lower Cost)' : '0 VPUs/GB（低成本）' },
  { value: 10, label: isEn.value ? '10 VPUs/GB (Balanced · Free Tier Default)' : '10 VPUs/GB（均衡 · 永久免费默认）' },
  { value: 20, label: isEn.value ? '20 VPUs/GB (Higher Performance)' : '20 VPUs/GB（高性能）' },
  { value: 30, label: isEn.value ? '30 VPUs/GB (Ultra High)' : '30 VPUs/GB（超高性能）' },
  { value: 50, label: isEn.value ? '50 VPUs/GB (Ultra High)' : '50 VPUs/GB（超高性能）' },
])

function stateTone(state: string): 'ok' | 'warn' | 'neutral' {
  const s = (state || '').toUpperCase()
  if (s === 'AVAILABLE' || s === 'ATTACHED' || s === 'RUNNING') return 'ok'
  if (s === 'PROVISIONING' || s === 'CREATING' || s === 'ATTACHING' || s === 'DETACHING' || s === 'REQUEST_RECEIVED') return 'warn'
  return 'neutral'
}

function shortAd(ad: string): string {
  if (!ad) return '—'
  const idx = ad.indexOf(':')
  return idx > -1 ? ad.slice(idx + 1) : ad
}

async function loadOverview() {
  const id = tenantId.value
  if (!id) {
    overview.value = null
    error.value = ''
    return
  }
  controller?.abort()
  const active = new AbortController()
  controller = active
  const seq = ++reqSeq
  loading.value = true
  error.value = ''
  try {
    const data = await getOciBlockStorageOverview(id, active.signal)
    if (disposed || seq !== reqSeq) return
    overview.value = data
  } catch (err) {
    if (disposed || seq !== reqSeq || isCancel(err)) return
    error.value = tenantError(err, isEn.value ? 'Failed to load block storage & snapshots' : '加载块存储与快照失败')
  } finally {
    if (!disposed && seq === reqSeq) loading.value = false
  }
}

watch(tenantId, () => {
  search.value = ''
  attachFilter.value = 'ALL'
  void loadOverview()
}, { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
})

// ── Drawer 1: Create / Restore Block Volume ──
const createVolumeOpen = ref(false)
const createVolumeForm = reactive({
  displayName: '',
  availabilityDomain: '',
  sizeInGBs: 50,
  vpusPerGB: 10,
  volumeBackupId: '',
  sourceBackupName: '',
  minSizeGb: 50,
})

function openCreateVolume(fromBackup?: OciVolumeBackupItem) {
  const ads = overview.value?.availabilityDomains || []
  createVolumeForm.availabilityDomain = ads[0] || ''
  createVolumeForm.vpusPerGB = 10
  if (fromBackup) {
    const minGb = Math.max(50, Number(fromBackup.sizeInGBs || 50))
    createVolumeForm.displayName = `${fromBackup.displayName || 'restored'}-vol`
    createVolumeForm.sizeInGBs = minGb
    createVolumeForm.minSizeGb = minGb
    createVolumeForm.volumeBackupId = fromBackup.id
    createVolumeForm.sourceBackupName = fromBackup.displayName || fromBackup.id
  } else {
    createVolumeForm.displayName = `data-vol-${new Date().toISOString().slice(5, 10).replace('-', '')}`
    createVolumeForm.sizeInGBs = 50
    createVolumeForm.minSizeGb = 50
    createVolumeForm.volumeBackupId = ''
    createVolumeForm.sourceBackupName = ''
  }
  createVolumeOpen.value = true
}

async function submitCreateVolume() {
  if (!tenantId.value) return
  if (!createVolumeForm.availabilityDomain) {
    ElMessage.warning(isEn.value ? 'Select an availability domain' : '请选择可用性域')
    return
  }
  if (createVolumeForm.sizeInGBs < createVolumeForm.minSizeGb) {
    ElMessage.warning(
      isEn.value
        ? `Size must be at least ${createVolumeForm.minSizeGb} GB`
        : `容量不能小于 ${createVolumeForm.minSizeGb} GB`,
    )
    return
  }
  submitting.value = true
  try {
    await createOciBlockVolume({
      tenantId: tenantId.value,
      availabilityDomain: createVolumeForm.availabilityDomain,
      displayName: createVolumeForm.displayName.trim(),
      sizeInGBs: Number(createVolumeForm.sizeInGBs),
      vpusPerGB: Number(createVolumeForm.vpusPerGB),
      volumeBackupId: createVolumeForm.volumeBackupId || undefined,
    })
    ElMessage.success(isEn.value ? 'Block volume creation submitted' : '已提交创建数据盘请求')
    createVolumeOpen.value = false
    activeTab.value = 'blockVolumes'
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Failed to create volume' : '创建数据盘失败'))
  } finally {
    submitting.value = false
  }
}

// ── Drawer 2: Attach Block Volume to Instance ──
const attachOpen = ref(false)
const attachTarget = ref<OciBlockVolumeItem | null>(null)
const attachForm = reactive({
  instanceId: '',
  displayName: '',
  isReadOnly: false,
  isShareable: false,
})

const matchingAdInstances = computed(() => {
  const ad = attachTarget.value?.availabilityDomain || ''
  return (overview.value?.instances || []).filter(i => !ad || i.availabilityDomain === ad)
})

function openAttachDrawer(vol: OciBlockVolumeItem) {
  attachTarget.value = vol
  const candidates = (overview.value?.instances || []).filter(
    i => !vol.availabilityDomain || i.availabilityDomain === vol.availabilityDomain,
  )
  attachForm.instanceId = candidates[0]?.id || ''
  attachForm.displayName = `${vol.displayName || 'vol'}-attach`
  attachForm.isReadOnly = false
  attachForm.isShareable = false
  attachOpen.value = true
}

async function submitAttach() {
  if (!tenantId.value || !attachTarget.value) return
  if (!attachForm.instanceId) {
    ElMessage.warning(isEn.value ? 'Select a target instance in the same AD' : '请选择同一可用性域下的目标实例')
    return
  }
  submitting.value = true
  try {
    await attachOciBlockVolume({
      tenantId: tenantId.value,
      volumeId: attachTarget.value.id,
      instanceId: attachForm.instanceId,
      displayName: attachForm.displayName.trim() || undefined,
      isReadOnly: attachForm.isReadOnly,
      isShareable: attachForm.isShareable,
    })
    ElMessage.success(isEn.value ? 'Paravirtualized attach submitted' : '已提交半虚拟化挂载请求')
    attachOpen.value = false
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Failed to attach volume' : '挂载数据盘失败'))
  } finally {
    submitting.value = false
  }
}

async function handleDetach(vol: OciBlockVolumeItem) {
  if (!tenantId.value || !vol.attachmentId) return
  try {
    await ElMessageBox.confirm(
      isEn.value
        ? `Detach "${vol.displayName}" from "${vol.attachedInstanceName}"? Make sure you have run umount inside the OS first.`
        : `确认将「${vol.displayName}」从实例「${vol.attachedInstanceName}」卸载？建议先在系统内执行 umount 避免文件系统损坏。`,
      isEn.value ? 'Detach Block Volume' : '卸载数据盘',
      { type: 'warning', confirmButtonText: isEn.value ? 'Detach' : '确认卸载', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await detachOciBlockVolume({ tenantId: tenantId.value, attachmentId: vol.attachmentId })
    ElMessage.success(isEn.value ? 'Detach submitted' : '已提交卸载请求')
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Detach failed' : '卸载失败'))
  } finally {
    submitting.value = false
  }
}

// ── Drawer 3: Edit / Expand Volume (Block or Boot) ──
const editOpen = ref(false)
const editKind = ref<'block' | 'boot'>('block')
const editForm = reactive({
  id: '',
  displayName: '',
  sizeInGBs: 50,
  originalSizeGb: 50,
  vpusPerGB: 10,
})

function openEditVolume(kind: 'block' | 'boot', item: OciBlockVolumeItem | OciBootVolumeItem) {
  editKind.value = kind
  editForm.id = item.id
  editForm.displayName = item.displayName || ''
  editForm.sizeInGBs = Number(item.sizeInGBs || 50)
  editForm.originalSizeGb = Number(item.sizeInGBs || 50)
  editForm.vpusPerGB = Number(item.vpusPerGB ?? 10)
  editOpen.value = true
}

async function submitEditVolume() {
  if (!tenantId.value || !editForm.id) return
  if (editForm.sizeInGBs < editForm.originalSizeGb) {
    ElMessage.warning(
      isEn.value
        ? `Volume cannot be shrunk below ${editForm.originalSizeGb} GB`
        : `云端块存储仅支持扩容，不能小于当前容量 ${editForm.originalSizeGb} GB`,
    )
    return
  }
  submitting.value = true
  try {
    const payload = {
      tenantId: tenantId.value,
      displayName: editForm.displayName.trim() || undefined,
      sizeInGBs: editForm.sizeInGBs > editForm.originalSizeGb ? Number(editForm.sizeInGBs) : undefined,
      vpusPerGB: Number(editForm.vpusPerGB),
    }
    if (editKind.value === 'block') {
      await updateOciBlockVolume({ ...payload, volumeId: editForm.id })
    } else {
      await updateOciBootVolume({ ...payload, bootVolumeId: editForm.id })
    }
    ElMessage.success(isEn.value ? 'Volume updated' : '卷配置已更新')
    editOpen.value = false
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Update failed' : '更新卷配置失败'))
  } finally {
    submitting.value = false
  }
}

// ── Drawer 4: Create Backup / Snapshot (Boot or Block) ──
const backupOpen = ref(false)
const backupKind = ref<'boot' | 'block'>('boot')
const backupForm = reactive({
  sourceId: '',
  sourceName: '',
  displayName: '',
  type: 'INCREMENTAL' as 'INCREMENTAL' | 'FULL',
})

function openCreateBackup(kind: 'boot' | 'block', item: OciBootVolumeItem | OciBlockVolumeItem) {
  backupKind.value = kind
  backupForm.sourceId = item.id
  backupForm.sourceName = item.displayName || item.id
  const stamp = new Date().toISOString().slice(0, 10)
  backupForm.displayName = `${(item.displayName || 'vol').slice(0, 28)}-snap-${stamp}`
  backupForm.type = 'INCREMENTAL'
  backupOpen.value = true
}

async function submitCreateBackup() {
  if (!tenantId.value || !backupForm.sourceId) return
  submitting.value = true
  try {
    if (backupKind.value === 'boot') {
      await createOciBootVolumeBackup({
        tenantId: tenantId.value,
        bootVolumeId: backupForm.sourceId,
        displayName: backupForm.displayName.trim(),
        type: backupForm.type,
      })
      activeTab.value = 'bootBackups'
    } else {
      await createOciVolumeBackup({
        tenantId: tenantId.value,
        volumeId: backupForm.sourceId,
        displayName: backupForm.displayName.trim(),
        type: backupForm.type,
      })
      activeTab.value = 'volumeBackups'
    }
    ElMessage.success(isEn.value ? 'Snapshot creation submitted' : '已提交创建快照任务')
    backupOpen.value = false
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Failed to create snapshot' : '创建快照失败'))
  } finally {
    submitting.value = false
  }
}

// ── Drawer 5: Cross-Region Backup Copy ──
const copyOpen = ref(false)
const copyKind = ref<'boot' | 'block'>('boot')
const copyForm = reactive({
  backupId: '',
  sourceName: '',
  destinationRegion: '',
  displayName: '',
})

function openCopyBackup(kind: 'boot' | 'block', item: OciBootVolumeBackupItem | OciVolumeBackupItem) {
  copyKind.value = kind
  copyForm.backupId = item.id
  copyForm.sourceName = item.displayName || item.id
  copyForm.destinationRegion = otherSubscribedRegions.value[0]?.regionName || ''
  copyForm.displayName = `${item.displayName || 'backup'}-copy`
  copyOpen.value = true
}

async function submitCopyBackup() {
  if (!tenantId.value || !copyForm.backupId) return
  if (!copyForm.destinationRegion) {
    ElMessage.warning(isEn.value ? 'Select a destination region' : '请选择目标区域')
    return
  }
  submitting.value = true
  try {
    if (copyKind.value === 'boot') {
      await copyOciBootVolumeBackup({
        tenantId: tenantId.value,
        backupId: copyForm.backupId,
        destinationRegion: copyForm.destinationRegion,
        displayName: copyForm.displayName.trim() || undefined,
      })
    } else {
      await copyOciVolumeBackup({
        tenantId: tenantId.value,
        backupId: copyForm.backupId,
        destinationRegion: copyForm.destinationRegion,
        displayName: copyForm.displayName.trim() || undefined,
      })
    }
    ElMessage.success(isEn.value ? 'Cross-region copy started' : '已发起跨区复制任务')
    copyOpen.value = false
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Cross-region copy failed' : '跨区复制失败'))
  } finally {
    submitting.value = false
  }
}

// ── Delete handlers ──
async function handleDeleteBlockVolume(vol: OciBlockVolumeItem) {
  if (!tenantId.value) return
  if (vol.attached) {
    ElMessage.warning(isEn.value ? 'Detach the volume before deleting it' : '请先卸载该数据盘再删除')
    return
  }
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Permanently delete block volume "${vol.displayName}" (${vol.sizeInGBs} GB)?` : `确认永久删除数据盘「${vol.displayName}」（${vol.sizeInGBs} GB）？删除后不可恢复。`,
      isEn.value ? 'Delete Block Volume' : '删除数据盘',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciBlockVolume({ tenantId: tenantId.value, volumeId: vol.id })
    ElMessage.success(isEn.value ? 'Block volume deletion submitted' : '已提交删除数据盘请求')
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Delete failed' : '删除数据盘失败'))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteBootVolume(bv: OciBootVolumeItem) {
  if (!tenantId.value) return
  if (bv.attached) {
    ElMessage.warning(isEn.value ? 'Attached boot volumes cannot be deleted directly' : '已挂载到实例的引导卷不能直接删除')
    return
  }
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Permanently delete unattached boot volume "${bv.displayName}" (${bv.sizeInGBs} GB)?` : `确认永久删除未挂载引导卷「${bv.displayName}」（${bv.sizeInGBs} GB）？`,
      isEn.value ? 'Delete Boot Volume' : '删除引导卷',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    await deleteOciBootVolume({ tenantId: tenantId.value, bootVolumeId: bv.id })
    ElMessage.success(isEn.value ? 'Boot volume deletion submitted' : '已提交删除引导卷请求')
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Delete failed' : '删除引导卷失败'))
  } finally {
    submitting.value = false
  }
}

async function handleDeleteBackup(kind: 'boot' | 'block', id: string, name: string) {
  if (!tenantId.value) return
  try {
    await ElMessageBox.confirm(
      isEn.value ? `Delete snapshot "${name}"?` : `确认删除快照「${name}」？删除后将释放免费快照配额。`,
      isEn.value ? 'Delete Snapshot' : '删除快照',
      { type: 'warning', confirmButtonText: isEn.value ? 'Delete' : '确认删除', cancelButtonText: isEn.value ? 'Cancel' : '取消' },
    )
  } catch {
    return
  }
  submitting.value = true
  try {
    if (kind === 'boot') {
      await deleteOciBootVolumeBackup({ tenantId: tenantId.value, backupId: id })
    } else {
      await deleteOciVolumeBackup({ tenantId: tenantId.value, backupId: id })
    }
    ElMessage.success(isEn.value ? 'Snapshot deleted' : '快照已删除')
    await loadOverview()
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Delete failed' : '删除快照失败'))
  } finally {
    submitting.value = false
  }
}

function handleBlockVolCmd(vol: OciBlockVolumeItem, cmd: string) {
  if (cmd === 'backup') openCreateBackup('block', vol)
  else if (cmd === 'edit') openEditVolume('block', vol)
  else if (cmd === 'delete') void handleDeleteBlockVolume(vol)
}

function handleBootVolCmd(bv: OciBootVolumeItem, cmd: string) {
  if (cmd === 'edit') openEditVolume('boot', bv)
  else if (cmd === 'delete') void handleDeleteBootVolume(bv)
}

function handleVolBackupCmd(b: OciVolumeBackupItem, cmd: string) {
  if (cmd === 'copy') openCopyBackup('block', b)
  else if (cmd === 'delete') void handleDeleteBackup('block', b.id, b.displayName || b.id)
}

function handleBootBackupCmd(b: OciBootVolumeBackupItem, cmd: string) {
  if (cmd === 'copy') openCopyBackup('boot', b)
  else if (cmd === 'delete') void handleDeleteBackup('boot', b.id, b.displayName || b.id)
}
</script>

<template>
  <div class="rw-bs-page" v-loading="loading" :element-loading-text="isEn ? 'Loading block storage & snapshots…' : '正在加载块存储与快照…'">
    <!-- Empty scope state -->
    <section v-if="!tenantId" class="rw-surface-panel rw-empty-scope">
      <i class="i-mdi-harddisk rw-empty-ic" aria-hidden="true" />
      <h3>{{ isEn ? 'Select an account & region first' : '请先在顶栏选择一个账号与区域' }}</h3>
      <p>{{ isEn ? 'Block volumes, boot volumes, and snapshots are scoped per region.' : '块存储卷、引导卷与快照均按区域隔离展示与操作。' }}</p>
    </section>

    <template v-else>
      <!-- Header -->
      <header class="rw-bs-header">
        <div class="rw-bs-title-col">
          <div class="rw-bs-kicker">
            <span>{{ isEn ? 'Block Storage Console' : '块存储控制台' }}</span>
            <span v-if="activeTenantTitle" class="rw-scope-pill">
              <i class="i-mdi-earth" aria-hidden="true" />
              <span>{{ activeTenantTitle }}</span>
              <template v-if="activeRegionLabel">
                <span class="rw-scope-sep">·</span>
                <span>{{ activeRegionLabel }}</span>
              </template>
            </span>
          </div>
          <h1 class="rw-bs-h1">{{ isEn ? 'Block Volumes & Snapshots' : '块存储与快照' }}</h1>
          <p class="rw-bs-sub">
            {{
              isEn
                ? 'Always Free includes up to 200 GB total boot + block storage and 5 manual volume backups per tenancy.'
                : '永久免费包含每租户总计 200 GB 块存储（引导卷 + 独立数据盘）及 5 份手动快照备份。'
            }}
          </p>
        </div>

        <div class="rw-bs-head-actions">
          <button
            v-if="canManage"
            type="button"
            class="rw-btn rw-btn-primary"
            :disabled="loading || submitting"
            @click="openCreateVolume()"
          >
            <i class="i-mdi-plus" aria-hidden="true" />
            <span>{{ isEn ? 'Create Block Volume' : '创建数据盘' }}</span>
          </button>
          <button type="button" class="rw-btn" :disabled="loading" @click="loadOverview">
            <i class="i-mdi-refresh" :class="{ 'is-spinning': loading }" aria-hidden="true" />
            <span>{{ isEn ? 'Refresh' : '刷新' }}</span>
          </button>
        </div>
      </header>

      <div v-if="error" class="rw-error-box">
        <PageErrorNotice>
          <p>{{ error }}</p>
          <GhostBtn :disabled="loading" @click="loadOverview">{{ isEn ? 'Retry' : '重试' }}</GhostBtn>
        </PageErrorNotice>
      </div>

      <!-- Compact Always Free Quota Summary Strip -->
      <section class="rw-quota-strip" :aria-label="isEn ? 'Storage quota summary' : '块存储免费额度概览'">
        <div class="rw-quota-cell rw-quota-meter-cell">
          <div class="rw-quota-top">
            <span class="rw-quota-k">{{ isEn ? 'Regional Storage (Boot + Block)' : '当前区域块存储总量' }}</span>
            <strong class="rw-quota-v rw-mono" :class="{ 'is-warn': summary.totalStorageGb > summary.freeStorageLimitGb }">
              {{ summary.totalStorageGb }} / {{ summary.freeStorageLimitGb }} GB
            </strong>
          </div>
          <div class="rw-meter-track" role="progressbar" :aria-valuenow="storageUsagePct" aria-valuemin="0" aria-valuemax="100">
            <div class="rw-meter-fill" :class="{ 'is-warn': summary.totalStorageGb > summary.freeStorageLimitGb }" :style="{ width: `${storageUsagePct}%` }" />
          </div>
          <div class="rw-quota-sub rw-mono">
            {{ isEn ? `Boot ${summary.bootVolumeTotalGb} GB · Block ${summary.blockVolumeTotalGb} GB` : `引导卷 ${summary.bootVolumeTotalGb} GB · 数据盘 ${summary.blockVolumeTotalGb} GB` }}
          </div>
        </div>

        <span class="rw-quota-div" aria-hidden="true" />

        <div class="rw-quota-cell rw-quota-meter-cell">
          <div class="rw-quota-top">
            <span class="rw-quota-k">{{ isEn ? 'Manual Snapshots (Free Tier)' : '快照备份数（免费基准 5 份）' }}</span>
            <strong class="rw-quota-v rw-mono" :class="{ 'is-warn': summary.totalBackupCount > summary.freeBackupLimit }">
              {{ summary.totalBackupCount }} / {{ summary.freeBackupLimit }}
            </strong>
          </div>
          <div class="rw-meter-track" role="progressbar" :aria-valuenow="backupUsagePct" aria-valuemin="0" aria-valuemax="100">
            <div class="rw-meter-fill" :class="{ 'is-warn': summary.totalBackupCount > summary.freeBackupLimit }" :style="{ width: `${backupUsagePct}%` }" />
          </div>
          <div class="rw-quota-sub rw-mono">
            {{ isEn ? `Boot ${summary.bootBackupCount} · Block ${summary.volumeBackupCount} · Unique ${summary.totalBackupUniqueGb} GB` : `引导卷 ${summary.bootBackupCount} · 数据盘 ${summary.volumeBackupCount} · 实占 ${summary.totalBackupUniqueGb} GB` }}
          </div>
        </div>

        <span class="rw-quota-div" aria-hidden="true" />

        <div class="rw-quota-cell">
          <span class="rw-quota-k">{{ isEn ? 'Block Volumes' : '独立数据盘' }}</span>
          <strong class="rw-quota-big rw-mono">{{ summary.blockVolumeCount }}</strong>
          <span class="rw-quota-sub">{{ isEn ? `${summary.attachedBlockVolumeCount} attached` : `${summary.attachedBlockVolumeCount} 块已挂载` }}</span>
        </div>

        <span class="rw-quota-div" aria-hidden="true" />

        <div class="rw-quota-cell">
          <span class="rw-quota-k">{{ isEn ? 'Boot Volumes' : '引导卷' }}</span>
          <strong class="rw-quota-big rw-mono">{{ summary.bootVolumeCount }}</strong>
          <span class="rw-quota-sub">
            {{
              summary.unattachedBootVolumeCount > 0
                ? (isEn ? `${summary.unattachedBootVolumeCount} unattached` : `${summary.unattachedBootVolumeCount} 块游离未挂载`)
                : (isEn ? 'All attached' : '全部已挂载')
            }}
          </span>
        </div>
      </section>

      <!-- Underline Tabs -->
      <div class="rw-tabs-bar" role="tablist" :aria-label="isEn ? 'Block storage sections' : '块存储分类标签'">
        <button
          type="button"
          role="tab"
          class="rw-tab"
          :class="{ active: activeTab === 'blockVolumes' }"
          :aria-selected="activeTab === 'blockVolumes'"
          @click="activeTab = 'blockVolumes'"
        >
          <span>{{ isEn ? 'Block Volumes' : '独立数据盘' }}</span>
          <span class="rw-tab-count rw-mono">{{ overview?.blockVolumes.length ?? 0 }}</span>
        </button>
        <button
          type="button"
          role="tab"
          class="rw-tab"
          :class="{ active: activeTab === 'bootVolumes' }"
          :aria-selected="activeTab === 'bootVolumes'"
          @click="activeTab = 'bootVolumes'"
        >
          <span>{{ isEn ? 'Boot Volumes' : '引导卷' }}</span>
          <span class="rw-tab-count rw-mono">{{ overview?.bootVolumes.length ?? 0 }}</span>
        </button>
        <button
          type="button"
          role="tab"
          class="rw-tab"
          :class="{ active: activeTab === 'bootBackups' }"
          :aria-selected="activeTab === 'bootBackups'"
          @click="activeTab = 'bootBackups'"
        >
          <span>{{ isEn ? 'Boot Volume Backups' : '引导卷快照' }}</span>
          <span class="rw-tab-count rw-mono">{{ overview?.bootVolumeBackups.length ?? 0 }}</span>
        </button>
        <button
          type="button"
          role="tab"
          class="rw-tab"
          :class="{ active: activeTab === 'volumeBackups' }"
          :aria-selected="activeTab === 'volumeBackups'"
          @click="activeTab = 'volumeBackups'"
        >
          <span>{{ isEn ? 'Block Volume Backups' : '数据盘备份' }}</span>
          <span class="rw-tab-count rw-mono">{{ overview?.volumeBackups.length ?? 0 }}</span>
        </button>
      </div>

      <!-- Main Table Card -->
      <section class="rw-surface-panel">
        <div class="rw-toolbar-row">
          <div class="rw-search-box">
            <i class="i-mdi-magnify rw-search-ic" aria-hidden="true" />
            <input
              v-model="search"
              type="search"
              class="rw-input"
              :placeholder="isEn ? 'Search name, OCID, AD, or instance…' : '搜索名称、OCID、可用性域或实例名…'"
            />
          </div>

          <div v-if="activeTab === 'blockVolumes' || activeTab === 'bootVolumes'" class="rw-chip-group" role="group">
            <button type="button" class="rw-chip" :class="{ active: attachFilter === 'ALL' }" @click="attachFilter = 'ALL'">
              {{ isEn ? 'All' : '全部' }}
            </button>
            <button type="button" class="rw-chip" :class="{ active: attachFilter === 'ATTACHED' }" @click="attachFilter = 'ATTACHED'">
              {{ isEn ? 'Attached' : '已挂载' }}
            </button>
            <button type="button" class="rw-chip" :class="{ active: attachFilter === 'DETACHED' }" @click="attachFilter = 'DETACHED'">
              {{ isEn ? 'Unattached' : '未挂载' }}
            </button>
          </div>
        </div>

        <!-- TAB 1: Block Volumes -->
        <div v-if="activeTab === 'blockVolumes'" class="rw-table-wrap" tabindex="0">
          <table class="rw-table">
            <thead>
              <tr>
                <th>{{ isEn ? 'Name' : '数据盘名称' }}</th>
                <th>OCID</th>
                <th>{{ isEn ? 'Size / Perf' : '容量 / 性能' }}</th>
                <th>{{ isEn ? 'Availability Domain' : '可用性域' }}</th>
                <th>{{ isEn ? 'Attachment' : '挂载状态' }}</th>
                <th>{{ isEn ? 'State' : '状态' }}</th>
                <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="vol in filteredBlockVolumes" :key="vol.id">
                <td class="rw-cell-name">{{ vol.displayName || '—' }}</td>
                <td><RedwoodCopyValue :value="vol.id" compact /></td>
                <td class="rw-mono rw-nowrap">
                  <strong>{{ vol.sizeInGBs }} GB</strong>
                  <div class="rw-sub">{{ vol.vpusLabel }}</div>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ shortAd(vol.availabilityDomain) }}</td>
                <td>
                  <template v-if="vol.attached">
                    <div class="rw-attach-inst">{{ vol.attachedInstanceName }}</div>
                    <div class="rw-sub rw-mono">
                      {{ vol.device || (isEn ? 'Paravirtualized' : '半虚拟化') }}
                      <span v-if="vol.isReadOnly"> · RO</span>
                    </div>
                  </template>
                  <span v-else class="rw-muted">{{ isEn ? 'Unattached' : '未挂载' }}</span>
                </td>
                <td>
                  <span class="rw-status-tag" :class="stateTone(vol.lifecycleState)">
                    <span class="rw-dot" aria-hidden="true" />
                    {{ vol.lifecycleState || '—' }}
                  </span>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ vol.timeCreated || '—' }}</td>
                <td v-if="canManage" class="rw-col-act">
                  <div class="rw-row-acts">
                    <button
                      v-if="!vol.attached"
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-pine-soft"
                      :disabled="submitting"
                      @click="openAttachDrawer(vol)"
                    >
                      {{ isEn ? 'Attach' : '挂载' }}
                    </button>
                    <button
                      v-else
                      type="button"
                      class="rw-btn rw-btn-xs"
                      :disabled="submitting"
                      @click="handleDetach(vol)"
                    >
                      {{ isEn ? 'Detach' : '卸载' }}
                    </button>
                    <el-dropdown trigger="click" placement="bottom-end" @command="cmd => handleBlockVolCmd(vol, String(cmd))">
                      <button type="button" class="rw-btn rw-btn-xs rw-more-btn">
                        <span>{{ isEn ? 'More' : '更多' }}</span>
                        <i class="i-mdi-chevron-down" aria-hidden="true" />
                      </button>
                      <template #dropdown>
                        <el-dropdown-menu>
                          <el-dropdown-item command="backup">
                            <i class="i-mdi-content-save-outline rw-dd-ic" aria-hidden="true" />
                            <span>{{ isEn ? 'Create Backup' : '创建备份' }}</span>
                          </el-dropdown-item>
                          <el-dropdown-item command="edit">
                            <i class="i-mdi-tune-variant rw-dd-ic" aria-hidden="true" />
                            <span>{{ isEn ? 'Edit / Resize' : '编辑 / 扩容' }}</span>
                          </el-dropdown-item>
                          <el-dropdown-item divided command="delete" :disabled="vol.attached">
                            <i class="i-mdi-trash-can-outline rw-dd-ic rw-danger-ic" aria-hidden="true" />
                            <span class="rw-danger-text">{{ isEn ? 'Delete Volume' : '删除数据盘' }}</span>
                          </el-dropdown-item>
                        </el-dropdown-menu>
                      </template>
                    </el-dropdown>
                  </div>
                </td>
              </tr>
              <tr v-if="!filteredBlockVolumes.length">
                <td :colspan="canManage ? 8 : 7" class="rw-empty-cell">
                  {{ isEn ? 'No block volumes in this region. Click "Create Block Volume" to add one.' : '当前区域暂无独立数据盘，可点击右上角「创建数据盘」按需创建。' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- TAB 2: Boot Volumes -->
        <div v-else-if="activeTab === 'bootVolumes'" class="rw-table-wrap" tabindex="0">
          <table class="rw-table">
            <thead>
              <tr>
                <th>{{ isEn ? 'Boot Volume Name' : '引导卷名称' }}</th>
                <th>OCID</th>
                <th>{{ isEn ? 'Size / Perf' : '容量 / 性能' }}</th>
                <th>{{ isEn ? 'Availability Domain' : '可用性域' }}</th>
                <th>{{ isEn ? 'Attached Instance' : '关联实例' }}</th>
                <th>{{ isEn ? 'State' : '状态' }}</th>
                <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                <th v-if="canManage || canDeleteBootVolume" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="bv in filteredBootVolumes" :key="bv.id">
                <td class="rw-cell-name">{{ bv.displayName || '—' }}</td>
                <td><RedwoodCopyValue :value="bv.id" compact /></td>
                <td class="rw-mono rw-nowrap">
                  <strong>{{ bv.sizeInGBs }} GB</strong>
                  <div class="rw-sub">{{ bv.vpusLabel }}</div>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ shortAd(bv.availabilityDomain) }}</td>
                <td>
                  <span v-if="bv.attached" class="rw-attach-inst">{{ bv.attachedInstanceName }}</span>
                  <span v-else class="rw-status-tag warn">
                    <span class="rw-dot" aria-hidden="true" />
                    {{ isEn ? 'Unattached' : '游离未挂载' }}
                  </span>
                </td>
                <td>
                  <span class="rw-status-tag" :class="stateTone(bv.lifecycleState)">
                    <span class="rw-dot" aria-hidden="true" />
                    {{ bv.lifecycleState || '—' }}
                  </span>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ bv.timeCreated || '—' }}</td>
                <td v-if="canManage || canDeleteBootVolume" class="rw-col-act">
                  <div class="rw-row-acts">
                    <button
                      v-if="canManage"
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-pine-soft"
                      :disabled="submitting"
                      @click="openCreateBackup('boot', bv)"
                    >
                      {{ isEn ? 'Snapshot' : '创建快照' }}
                    </button>
                    <el-dropdown trigger="click" placement="bottom-end" @command="cmd => handleBootVolCmd(bv, String(cmd))">
                      <button type="button" class="rw-btn rw-btn-xs rw-more-btn">
                        <span>{{ isEn ? 'More' : '更多' }}</span>
                        <i class="i-mdi-chevron-down" aria-hidden="true" />
                      </button>
                      <template #dropdown>
                        <el-dropdown-menu>
                          <el-dropdown-item v-if="canManage" command="edit">
                            <i class="i-mdi-tune-variant rw-dd-ic" aria-hidden="true" />
                            <span>{{ isEn ? 'Edit / Resize' : '编辑 / 扩容' }}</span>
                          </el-dropdown-item>
                          <el-dropdown-item v-if="canDeleteBootVolume" divided command="delete" :disabled="bv.attached">
                            <i class="i-mdi-trash-can-outline rw-dd-ic rw-danger-ic" aria-hidden="true" />
                            <span class="rw-danger-text">{{ isEn ? 'Delete Boot Volume' : '删除游离引导卷' }}</span>
                          </el-dropdown-item>
                        </el-dropdown-menu>
                      </template>
                    </el-dropdown>
                  </div>
                </td>
              </tr>
              <tr v-if="!filteredBootVolumes.length">
                <td :colspan="canManage || canDeleteBootVolume ? 8 : 7" class="rw-empty-cell">
                  {{ isEn ? 'No boot volumes found in this region.' : '当前区域暂无引导卷记录。' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- TAB 3: Boot Volume Backups -->
        <div v-else-if="activeTab === 'bootBackups'" class="rw-table-wrap" tabindex="0">
          <table class="rw-table">
            <thead>
              <tr>
                <th>{{ isEn ? 'Snapshot Name' : '快照名称' }}</th>
                <th>OCID</th>
                <th>{{ isEn ? 'Source Boot Volume' : '来源引导卷' }}</th>
                <th>{{ isEn ? 'Size / Unique' : '容量 / 实占' }}</th>
                <th>{{ isEn ? 'Type' : '类型' }}</th>
                <th>{{ isEn ? 'State' : '状态' }}</th>
                <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="b in filteredBootBackups" :key="b.id">
                <td class="rw-cell-name">{{ b.displayName || '—' }}</td>
                <td><RedwoodCopyValue :value="b.id" compact /></td>
                <td>
                  <div v-if="b.bootVolumeName" class="rw-attach-inst">{{ b.bootVolumeName }}</div>
                  <RedwoodCopyValue v-if="b.bootVolumeId" :value="b.bootVolumeId" compact />
                  <span v-else class="rw-muted">—</span>
                </td>
                <td class="rw-mono rw-nowrap">
                  <strong>{{ b.sizeInGBs }} GB</strong>
                  <div class="rw-sub">{{ isEn ? `Unique ${b.uniqueSizeInGBs} GB` : `实占 ${b.uniqueSizeInGBs} GB` }}</div>
                </td>
                <td><span class="rw-pill">{{ b.type || '—' }}</span></td>
                <td>
                  <span class="rw-status-tag" :class="stateTone(b.lifecycleState)">
                    <span class="rw-dot" aria-hidden="true" />
                    {{ b.lifecycleState || '—' }}
                  </span>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ b.timeCreated || '—' }}</td>
                <td v-if="canManage" class="rw-col-act">
                  <div class="rw-row-acts">
                    <el-dropdown trigger="click" placement="bottom-end" @command="cmd => handleBootBackupCmd(b, String(cmd))">
                      <button type="button" class="rw-btn rw-btn-xs rw-more-btn">
                        <span>{{ isEn ? 'Actions' : '操作' }}</span>
                        <i class="i-mdi-chevron-down" aria-hidden="true" />
                      </button>
                      <template #dropdown>
                        <el-dropdown-menu>
                          <el-dropdown-item command="copy" :disabled="!otherSubscribedRegions.length">
                            <i class="i-mdi-earth-arrow-right rw-dd-ic" aria-hidden="true" />
                            <span>{{ isEn ? 'Copy to Another Region' : '跨区复制快照' }}</span>
                          </el-dropdown-item>
                          <el-dropdown-item divided command="delete">
                            <i class="i-mdi-trash-can-outline rw-dd-ic rw-danger-ic" aria-hidden="true" />
                            <span class="rw-danger-text">{{ isEn ? 'Delete Snapshot' : '删除快照' }}</span>
                          </el-dropdown-item>
                        </el-dropdown-menu>
                      </template>
                    </el-dropdown>
                  </div>
                </td>
              </tr>
              <tr v-if="!filteredBootBackups.length">
                <td :colspan="canManage ? 8 : 7" class="rw-empty-cell">
                  {{ isEn ? 'No boot volume snapshots yet. Create one from the Boot Volumes tab.' : '暂无引导卷快照，可在「引导卷」页签中一键为系统盘创建快照。' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <!-- TAB 4: Block Volume Backups -->
        <div v-else class="rw-table-wrap" tabindex="0">
          <table class="rw-table">
            <thead>
              <tr>
                <th>{{ isEn ? 'Backup Name' : '备份名称' }}</th>
                <th>OCID</th>
                <th>{{ isEn ? 'Source Volume' : '来源数据盘' }}</th>
                <th>{{ isEn ? 'Size / Unique' : '容量 / 实占' }}</th>
                <th>{{ isEn ? 'Type' : '类型' }}</th>
                <th>{{ isEn ? 'State' : '状态' }}</th>
                <th>{{ isEn ? 'Created' : '创建时间' }}</th>
                <th v-if="canManage" class="rw-col-act">{{ isEn ? 'Actions' : '操作' }}</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="b in filteredVolumeBackups" :key="b.id">
                <td class="rw-cell-name">{{ b.displayName || '—' }}</td>
                <td><RedwoodCopyValue :value="b.id" compact /></td>
                <td>
                  <div v-if="b.volumeName" class="rw-attach-inst">{{ b.volumeName }}</div>
                  <RedwoodCopyValue v-if="b.volumeId" :value="b.volumeId" compact />
                  <span v-else class="rw-muted">—</span>
                </td>
                <td class="rw-mono rw-nowrap">
                  <strong>{{ b.sizeInGBs }} GB</strong>
                  <div class="rw-sub">{{ isEn ? `Unique ${b.uniqueSizeInGBs} GB` : `实占 ${b.uniqueSizeInGBs} GB` }}</div>
                </td>
                <td><span class="rw-pill">{{ b.type || '—' }}</span></td>
                <td>
                  <span class="rw-status-tag" :class="stateTone(b.lifecycleState)">
                    <span class="rw-dot" aria-hidden="true" />
                    {{ b.lifecycleState || '—' }}
                  </span>
                </td>
                <td class="rw-mono rw-muted rw-nowrap">{{ b.timeCreated || '—' }}</td>
                <td v-if="canManage" class="rw-col-act">
                  <div class="rw-row-acts">
                    <button
                      type="button"
                      class="rw-btn rw-btn-xs rw-btn-pine-soft"
                      :disabled="submitting"
                      @click="openCreateVolume(b)"
                    >
                      {{ isEn ? 'Restore' : '恢复为新盘' }}
                    </button>
                    <el-dropdown trigger="click" placement="bottom-end" @command="cmd => handleVolBackupCmd(b, String(cmd))">
                      <button type="button" class="rw-btn rw-btn-xs rw-more-btn">
                        <span>{{ isEn ? 'More' : '更多' }}</span>
                        <i class="i-mdi-chevron-down" aria-hidden="true" />
                      </button>
                      <template #dropdown>
                        <el-dropdown-menu>
                          <el-dropdown-item command="copy" :disabled="!otherSubscribedRegions.length">
                            <i class="i-mdi-earth-arrow-right rw-dd-ic" aria-hidden="true" />
                            <span>{{ isEn ? 'Copy to Another Region' : '跨区复制备份' }}</span>
                          </el-dropdown-item>
                          <el-dropdown-item divided command="delete">
                            <i class="i-mdi-trash-can-outline rw-dd-ic rw-danger-ic" aria-hidden="true" />
                            <span class="rw-danger-text">{{ isEn ? 'Delete Backup' : '删除备份' }}</span>
                          </el-dropdown-item>
                        </el-dropdown-menu>
                      </template>
                    </el-dropdown>
                  </div>
                </td>
              </tr>
              <tr v-if="!filteredVolumeBackups.length">
                <td :colspan="canManage ? 8 : 7" class="rw-empty-cell">
                  {{ isEn ? 'No block volume backups found in this region.' : '当前区域暂无数据盘备份。' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>
    </template>

    <!-- Drawer 1: Create / Restore Block Volume -->
    <el-drawer
      v-model="createVolumeOpen"
      direction="rtl"
      size="460px"
      :title="createVolumeForm.volumeBackupId ? (isEn ? 'Restore Volume from Backup' : '从备份恢复为新数据盘') : (isEn ? 'Create Block Volume' : '创建独立数据盘')"
      destroy-on-close
    >
      <div class="rw-drawer-body">
        <div v-if="createVolumeForm.volumeBackupId" class="rw-drawer-note">
          <span>{{ isEn ? 'Source Backup:' : '来源备份：' }}</span>
          <strong>{{ createVolumeForm.sourceBackupName }}</strong>
        </div>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Display Name' : '数据盘名称' }}</span>
          <input v-model="createVolumeForm.displayName" type="text" class="rw-field-input" />
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Availability Domain' : '可用性域 (Availability Domain)' }}</span>
          <select v-model="createVolumeForm.availabilityDomain" class="rw-field-input">
            <option v-for="ad in overview?.availabilityDomains || []" :key="ad" :value="ad">{{ ad }}</option>
          </select>
          <span class="rw-field-hint">{{ isEn ? 'Must match the target instance AD to attach later.' : '需与待挂载实例处于同一可用性域。' }}</span>
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Size (GB)' : '容量 (GB)' }}</span>
          <input
            v-model.number="createVolumeForm.sizeInGBs"
            type="number"
            :min="createVolumeForm.minSizeGb"
            max="32768"
            step="10"
            class="rw-field-input rw-mono"
          />
          <span class="rw-field-hint">
            {{
              isEn
                ? `Minimum ${createVolumeForm.minSizeGb} GB. Current region used ${summary.totalStorageGb} GB / ${summary.freeStorageLimitGb} GB Free Tier.`
                : `最小 ${createVolumeForm.minSizeGb} GB。当前区域已用 ${summary.totalStorageGb} GB / 永久免费基准 ${summary.freeStorageLimitGb} GB。`
            }}
          </span>
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Volume Performance (VPUs/GB)' : '性能等级 (VPUs/GB)' }}</span>
          <select v-model.number="createVolumeForm.vpusPerGB" class="rw-field-input">
            <option v-for="opt in vpusOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
          </select>
        </label>
      </div>
      <template #footer>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn" :disabled="submitting" @click="createVolumeOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="button" class="rw-btn rw-btn-primary" :disabled="submitting" @click="submitCreateVolume">
            {{ submitting ? (isEn ? 'Submitting…' : '提交中…') : (isEn ? 'Create' : '确认创建') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Drawer 2: Attach Block Volume -->
    <el-drawer
      v-model="attachOpen"
      direction="rtl"
      size="460px"
      :title="isEn ? 'Attach Block Volume (Paravirtualized)' : '挂载数据盘到实例（半虚拟化）'"
      destroy-on-close
    >
      <div class="rw-drawer-body">
        <div v-if="attachTarget" class="rw-drawer-note">
          <span>{{ isEn ? 'Volume:' : '目标数据盘：' }}</span>
          <strong>{{ attachTarget.displayName }}</strong>
          <span class="rw-mono">({{ attachTarget.sizeInGBs }} GB · {{ shortAd(attachTarget.availabilityDomain) }})</span>
        </div>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Target Instance (Same AD)' : '目标实例（同可用性域）' }}</span>
          <select v-model="attachForm.instanceId" class="rw-field-input">
            <option v-for="inst in matchingAdInstances" :key="inst.id" :value="inst.id">
              {{ inst.displayName }} ({{ inst.lifecycleState }} · {{ inst.shape }})
            </option>
          </select>
          <span v-if="!matchingAdInstances.length" class="rw-field-hint is-warn">
            {{ isEn ? 'No instances found in this Availability Domain.' : '该可用性域下暂无可挂载实例。' }}
          </span>
          <span v-else class="rw-field-hint">
            {{ isEn ? 'Paravirtualized attachment requires zero iSCSI setup; run lsblk inside Linux after attaching.' : '采用半虚拟化挂载，无需手动配置 iSCSI，挂载完成后在系统内执行 lsblk 即可发现新盘。' }}
          </span>
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Attachment Name (Optional)' : '挂载标识名称（可选）' }}</span>
          <input v-model="attachForm.displayName" type="text" class="rw-field-input" />
        </label>

        <div class="rw-check-row">
          <label class="rw-check-item">
            <input v-model="attachForm.isReadOnly" type="checkbox" />
            <span>{{ isEn ? 'Read-only mount' : '只读模式挂载' }}</span>
          </label>
          <label class="rw-check-item">
            <input v-model="attachForm.isShareable" type="checkbox" />
            <span>{{ isEn ? 'Shareable across instances' : '允许跨实例共享挂载' }}</span>
          </label>
        </div>
      </div>
      <template #footer>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn" :disabled="submitting" @click="attachOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="button" class="rw-btn rw-btn-primary" :disabled="submitting || !attachForm.instanceId" @click="submitAttach">
            {{ submitting ? (isEn ? 'Attaching…' : '挂载中…') : (isEn ? 'Attach' : '确认挂载') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Drawer 3: Edit / Resize Volume -->
    <el-drawer
      v-model="editOpen"
      direction="rtl"
      size="440px"
      :title="editKind === 'block' ? (isEn ? 'Edit / Resize Block Volume' : '编辑 / 扩容数据盘') : (isEn ? 'Edit / Resize Boot Volume' : '编辑 / 扩容引导卷')"
      destroy-on-close
    >
      <div class="rw-drawer-body">
        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Display Name' : '显示名称' }}</span>
          <input v-model="editForm.displayName" type="text" class="rw-field-input" />
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Size (GB)' : '容量 (GB)' }}</span>
          <input
            v-model.number="editForm.sizeInGBs"
            type="number"
            :min="editForm.originalSizeGb"
            max="32768"
            step="10"
            class="rw-field-input rw-mono"
          />
          <span class="rw-field-hint">
            {{ isEn ? `Current size ${editForm.originalSizeGb} GB. Online expansion only.` : `当前容量 ${editForm.originalSizeGb} GB，仅支持在线扩容（不可缩容）。` }}
          </span>
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Performance (VPUs/GB)' : '性能等级 (VPUs/GB)' }}</span>
          <select v-model.number="editForm.vpusPerGB" class="rw-field-input">
            <option v-for="opt in vpusOptions" :key="opt.value" :value="opt.value">{{ opt.label }}</option>
          </select>
        </label>
      </div>
      <template #footer>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn" :disabled="submitting" @click="editOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="button" class="rw-btn rw-btn-primary" :disabled="submitting" @click="submitEditVolume">
            {{ submitting ? (isEn ? 'Saving…' : '保存中…') : (isEn ? 'Save Changes' : '保存修改') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Drawer 4: Create Snapshot / Backup -->
    <el-drawer
      v-model="backupOpen"
      direction="rtl"
      size="440px"
      :title="backupKind === 'boot' ? (isEn ? 'Create Boot Volume Snapshot' : '创建引导卷快照') : (isEn ? 'Create Block Volume Backup' : '创建数据盘备份')"
      destroy-on-close
    >
      <div class="rw-drawer-body">
        <div class="rw-drawer-note">
          <span>{{ isEn ? 'Source Volume:' : '源卷：' }}</span>
          <strong>{{ backupForm.sourceName }}</strong>
        </div>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Snapshot Name' : '快照名称' }}</span>
          <input v-model="backupForm.displayName" type="text" class="rw-field-input" />
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Backup Type' : '备份类型' }}</span>
          <select v-model="backupForm.type" class="rw-field-input">
            <option value="INCREMENTAL">{{ isEn ? 'Incremental (Recommended, faster & smaller)' : '增量备份 INCREMENTAL（推荐，速度快且省空间）' }}</option>
            <option value="FULL">{{ isEn ? 'Full Backup' : '全量备份 FULL' }}</option>
          </select>
          <span class="rw-field-hint">
            {{
              isEn
                ? `Current region has ${summary.totalBackupCount} / ${summary.freeBackupLimit} Free Tier manual backups.`
                : `当前区域已有 ${summary.totalBackupCount} 份快照（永久免费基准 5 份）。`
            }}
          </span>
        </label>
      </div>
      <template #footer>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn" :disabled="submitting" @click="backupOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="button" class="rw-btn rw-btn-primary" :disabled="submitting" @click="submitCreateBackup">
            {{ submitting ? (isEn ? 'Creating…' : '创建中…') : (isEn ? 'Create Snapshot' : '确认创建') }}
          </button>
        </div>
      </template>
    </el-drawer>

    <!-- Drawer 5: Cross-Region Copy -->
    <el-drawer
      v-model="copyOpen"
      direction="rtl"
      size="440px"
      :title="isEn ? 'Copy Snapshot to Another Region' : '跨区域复制快照'"
      destroy-on-close
    >
      <div class="rw-drawer-body">
        <div class="rw-drawer-note">
          <span>{{ isEn ? 'Source:' : '源快照：' }}</span>
          <strong>{{ copyForm.sourceName }}</strong>
        </div>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Destination Region' : '目标订阅区域' }}</span>
          <select v-model="copyForm.destinationRegion" class="rw-field-input">
            <option v-for="r in otherSubscribedRegions" :key="r.regionName" :value="r.regionName">
              {{ r.regionLabel }} ({{ r.regionName }})
            </option>
          </select>
        </label>

        <label class="rw-field">
          <span class="rw-label">{{ isEn ? 'Copy Display Name' : '目标区域副本名称' }}</span>
          <input v-model="copyForm.displayName" type="text" class="rw-field-input" />
        </label>
      </div>
      <template #footer>
        <div class="rw-drawer-foot">
          <button type="button" class="rw-btn" :disabled="submitting" @click="copyOpen = false">{{ isEn ? 'Cancel' : '取消' }}</button>
          <button type="button" class="rw-btn rw-btn-primary" :disabled="submitting || !copyForm.destinationRegion" @click="submitCopyBackup">
            {{ submitting ? (isEn ? 'Copying…' : '复制中…') : (isEn ? 'Start Copy' : '开始跨区复制') }}
          </button>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped lang="scss">
.rw-bs-page {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 280px;
}

.rw-bs-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.rw-bs-title-col {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.rw-bs-kicker {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--rw-muted);
}

.rw-scope-pill {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 2px 8px;
  border-radius: 999px;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 11.5px;
  font-weight: 500;
}

.rw-scope-sep {
  opacity: 0.45;
}

.rw-bs-h1 {
  margin: 0;
  font-size: 20px;
  font-weight: 600;
  color: var(--rw-ink);
  letter-spacing: -0.01em;
}

.rw-bs-sub {
  margin: 0;
  font-size: 12.5px;
  color: var(--rw-muted);
}

.rw-bs-head-actions {
  display: flex;
  align-items: center;
  gap: 8px;
}

.rw-quota-strip {
  display: flex;
  align-items: stretch;
  gap: 16px;
  padding: 12px 16px;
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  flex-wrap: wrap;
}

.rw-quota-cell {
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 4px;
  min-width: 110px;
}

.rw-quota-meter-cell {
  flex: 1 1 220px;
  max-width: 320px;
}

.rw-quota-top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.rw-quota-k {
  font-size: 11.5px;
  color: var(--rw-muted);
}

.rw-quota-v {
  font-size: 13px;
  color: var(--rw-ink);
  &.is-warn {
    color: var(--rw-warn-ink, #9a6700);
  }
}

.rw-quota-big {
  font-size: 18px;
  line-height: 1.2;
  color: var(--rw-ink);
}

.rw-quota-sub {
  font-size: 11.5px;
  color: var(--rw-muted);
}

.rw-meter-track {
  height: 5px;
  border-radius: 999px;
  background: var(--rw-border);
  overflow: hidden;
}

.rw-meter-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--rw-pine);
  transition: width 0.25s ease;
  &.is-warn {
    background: var(--rw-warn-ink, #b5651d);
  }
}

.rw-quota-div {
  width: 1px;
  background: var(--rw-border);
  align-self: stretch;
}

.rw-tabs-bar {
  display: flex;
  align-items: center;
  gap: 4px;
  border-bottom: 1px solid var(--rw-border);
  overflow-x: auto;
}

.rw-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 9px 14px;
  border: none;
  background: transparent;
  color: var(--rw-muted);
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;

  &:hover {
    color: var(--rw-ink);
  }

  &.active {
    color: var(--rw-ink);
    font-weight: 600;
    border-bottom-color: var(--rw-pine);
  }
}

.rw-tab-count {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--rw-banner);
  font-size: 11px;
  color: var(--rw-muted);
}

.rw-surface-panel {
  background: var(--rw-surface);
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  overflow: hidden;
}

.rw-empty-scope {
  padding: 48px 24px;
  text-align: center;
  color: var(--rw-muted);
  .rw-empty-ic {
    font-size: 36px;
    opacity: 0.55;
  }
  h3 {
    margin: 10px 0 6px;
    font-size: 15px;
    color: var(--rw-ink);
  }
  p {
    margin: 0;
    font-size: 12.5px;
  }
}

.rw-toolbar-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 10px 14px;
  border-bottom: 1px solid var(--rw-border);
  flex-wrap: wrap;
}

.rw-search-box {
  position: relative;
  flex: 1 1 240px;
  max-width: 340px;
}

.rw-search-ic {
  position: absolute;
  left: 9px;
  top: 50%;
  transform: translateY(-50%);
  color: var(--rw-muted);
  font-size: 15px;
  pointer-events: none;
}

.rw-input {
  width: 100%;
  height: 30px;
  padding: 0 10px 0 30px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 12.5px;
  &:focus {
    outline: none;
    border-color: var(--rw-pine);
  }
}

.rw-chip-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.rw-chip {
  height: 28px;
  padding: 0 10px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-muted);
  font-size: 12px;
  cursor: pointer;
  &:hover {
    color: var(--rw-ink);
  }
  &.active {
    background: var(--rw-pine-tint, rgba(44, 89, 103, 0.1));
    border-color: var(--rw-pine);
    color: var(--rw-pine);
    font-weight: 600;
  }
}

.rw-table-wrap {
  width: 100%;
  overflow-x: auto;
}

.rw-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;

  th,
  td {
    padding: 10px 12px;
    text-align: left;
    border-bottom: 1px solid var(--rw-border);
    vertical-align: middle;
  }

  thead th {
    background: var(--rw-banner);
    color: var(--rw-muted);
    font-weight: 600;
    font-size: 11.5px;
    white-space: nowrap;
  }

  tbody tr:last-child td {
    border-bottom: none;
  }

  tbody tr:hover {
    background: var(--rw-row-hover, rgba(0, 0, 0, 0.015));
  }
}

.rw-cell-name {
  font-weight: 600;
  color: var(--rw-ink);
  max-width: 240px;
  word-break: break-word;
}

.rw-attach-inst {
  font-weight: 500;
  color: var(--rw-ink);
}

.rw-sub {
  font-size: 11.5px;
  color: var(--rw-muted);
  margin-top: 2px;
}

.rw-mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.rw-muted {
  color: var(--rw-muted);
}

.rw-nowrap {
  white-space: nowrap;
}

.rw-col-act {
  text-align: right;
  white-space: nowrap;
}

.rw-row-acts {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 6px;
}

.rw-status-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 500;
  background: var(--rw-banner);
  color: var(--rw-muted);
  white-space: nowrap;

  .rw-dot {
    width: 6px;
    height: 6px;
    border-radius: 50%;
    background: currentColor;
  }

  &.ok {
    color: #1f6f43;
    background: rgba(31, 111, 67, 0.1);
  }
  &.warn {
    color: #9a6700;
    background: rgba(154, 103, 0, 0.1);
  }
}

.rw-pill {
  display: inline-block;
  padding: 2px 7px;
  border-radius: 3px;
  background: var(--rw-banner);
  color: var(--rw-ink);
  font-size: 11px;
  font-weight: 500;
  white-space: nowrap;
}

.rw-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 32px;
  padding: 0 12px;
  border-radius: 4px;
  border: 1px solid var(--rw-border);
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;

  &:hover:not(:disabled) {
    background: var(--rw-banner);
  }
  &:disabled {
    opacity: 0.5;
    cursor: not-allowed;
  }
}

.rw-btn-xs {
  height: 26px;
  padding: 0 9px;
  font-size: 12px;
}

.rw-btn-primary {
  background: var(--rw-pine);
  border-color: var(--rw-pine);
  color: #fff;
  &:hover:not(:disabled) {
    opacity: 0.92;
    background: var(--rw-pine);
  }
}

.rw-btn-pine-soft {
  background: var(--rw-pine-tint, rgba(44, 89, 103, 0.1));
  border-color: transparent;
  color: var(--rw-pine);
  &:hover:not(:disabled) {
    background: rgba(44, 89, 103, 0.18);
  }
}

.rw-more-btn {
  gap: 3px;
}

.rw-dd-ic {
  margin-right: 6px;
  font-size: 14px;
}

.rw-danger-ic,
.rw-danger-text {
  color: #b42318;
}

.rw-empty-cell {
  padding: 36px 16px !important;
  text-align: center !important;
  color: var(--rw-muted);
}

.rw-error-box {
  margin-bottom: 4px;
}

.rw-drawer-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.rw-drawer-note {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  padding: 10px 12px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  font-size: 12.5px;
  color: var(--rw-ink);
}

.rw-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.rw-label {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--rw-ink);
}

.rw-field-input {
  width: 100%;
  height: 34px;
  padding: 0 10px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-ink);
  font-size: 13px;
  &:focus {
    outline: none;
    border-color: var(--rw-pine);
  }
}

.rw-field-hint {
  font-size: 11.5px;
  color: var(--rw-muted);
  &.is-warn {
    color: #9a6700;
  }
}

.rw-check-row {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 4px;
}

.rw-check-item {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--rw-ink);
  cursor: pointer;
}

.rw-drawer-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.is-spinning {
  animation: rw-spin 0.9s linear infinite;
}

@keyframes rw-spin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}
</style>
