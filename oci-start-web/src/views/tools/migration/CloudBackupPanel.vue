<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import BackupWorkspace from './BackupWorkspace.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import {
  CLOUD_PROVIDER_PRESETS,
  CloudBackupApiError,
  deleteCloudObject,
  deleteCloudProfile,
  downloadCloudObject,
  listCloudObjects,
  listCloudProfiles,
  restoreCloudObject,
  saveCloudProfile,
  testCloudProfile,
  uploadCloudBackupNow,
  type CloudProviderId,
  type CloudStorageProfile,
  type CloudStorageProfileInput,
  type RemoteBackupObject,
} from '@/api/cloudBackup'

const emit = defineEmits<{ 'busy-change': [busy: boolean] }>()
const { t, locale, tm } = useI18n()
const route = useRoute()
const router = useRouter()
const compact = useCompactViewport()

const profiles = ref<CloudStorageProfile[]>([])
const loadingProfiles = ref(false)
const profileError = ref('')
const objectsError = ref('')
const selectedProfileId = ref('')
const objects = ref<RemoteBackupObject[]>([])
const loadingObjects = ref(false)
const uploading = ref(false)
const uploadPercent = ref(0)
const testing = ref(false)
const savingProfile = ref(false)
const restoring = ref(false)
const restorePercent = ref(0)
const downloadingKey = ref('')

const editorOpen = ref(false)
const editingId = ref<string | undefined>(undefined)
const editingSecretSet = ref(false)
const editingPassphraseSet = ref(false)

const form = reactive<CloudStorageProfileInput>({
  name: '',
  provider: 'r2',
  protocol: 's3',
  endpoint: '',
  region: 'auto',
  bucket: '',
  prefix: 'oci-start',
  accessKey: '',
  secretKey: '',
  pathStyle: true,
  allowPrivateNetwork: false,
  backupPassphrase: '',
  autoBackupEnabled: false,
  scheduleType: 'daily',
  scheduleHour: 3,
  scheduleDayOfWeek: 1,
  maxRetain: 10,
})

const restoreDialogOpen = ref(false)
const restoreTarget = ref<RemoteBackupObject | null>(null)
const restorePassphrase = ref('')
const restoreChecked = ref(false)

const uploadPassDialogOpen = ref(false)
const uploadPassphrase = ref('')

let progressTimer: number | undefined

const selectedProfile = computed(() => profiles.value.find(p => p.id === selectedProfileId.value) || null)
const currentPreset = computed(() => CLOUD_PROVIDER_PRESETS.find(p => p.id === form.provider) || CLOUD_PROVIDER_PRESETS[0])
const isWebDav = computed(() => form.protocol === 'webdav')
const anyBusy = computed(() => uploading.value || restoring.value || savingProfile.value || testing.value)

watch(anyBusy, val => emit('busy-change', val), { immediate: true })

const cloudPresets = CLOUD_PROVIDER_PRESETS.filter(p => p.group === 'cloud')
const opensourcePresets = CLOUD_PROVIDER_PRESETS.filter(p => p.group === 'opensource')
const otherPresets = CLOUD_PROVIDER_PRESETS.filter(p => p.group === 'other')

function presetLabel(id: string) {
  const found = CLOUD_PROVIDER_PRESETS.find(p => p.id === id)
  if (!found) return id
  return locale.value === 'zh' ? found.labelZh : found.labelEn
}

function formatNumber(value: number) {
  return new Intl.NumberFormat(locale.value).format(value)
}

function formatSize(value: number) {
  if (value < 1024) return `${formatNumber(value)} B`
  const unit = value < 1024 * 1024 ? 'KiB' : 'MiB'
  return `${new Intl.NumberFormat(locale.value, { maximumFractionDigits: 2 }).format(value / (unit === 'KiB' ? 1024 : 1024 * 1024))} ${unit}`
}

function formatTime(raw?: string) {
  if (!raw) return '—'
  const date = new Date(raw)
  if (Number.isNaN(date.getTime())) return raw
  return new Intl.DateTimeFormat(locale.value, {
    year: 'numeric', month: '2-digit', day: '2-digit',
    hour: '2-digit', minute: '2-digit', second: '2-digit',
  }).format(date)
}

function scheduleSummary(profile: CloudStorageProfile) {
  if (!profile.autoBackupEnabled) return t('migration.cloudPanel.scheduleOff')
  const hour = String(profile.scheduleHour ?? 3).padStart(2, '0')
  if (profile.scheduleType === 'weekly') {
    const days = tm('migration.cloudPanel.weekdays') as string[]
    const idx = Math.max(0, Math.min(6, (profile.scheduleDayOfWeek || 1) - 1))
    return t('migration.cloudPanel.scheduleWeeklyDesc', { day: days[idx] || '', hour })
  }
  return t('migration.cloudPanel.scheduleDailyDesc', { hour })
}

function stopTimer() {
  if (progressTimer !== undefined) {
    window.clearInterval(progressTimer)
    progressTimer = undefined
  }
}

function startCreep(targetRef: typeof uploadPercent, start: number, cap: number) {
  stopTimer()
  targetRef.value = start
  progressTimer = window.setInterval(() => {
    if (targetRef.value >= cap) { stopTimer(); return }
    const step = targetRef.value < 60 ? 5 : targetRef.value < 80 ? 3 : 1
    targetRef.value = Math.min(cap, targetRef.value + step)
  }, 420)
}

function extractError(cause: unknown): string {
  if (cause instanceof CloudBackupApiError) {
    if (cause.code.startsWith('migration.')) {
      const key = cause.code.slice('migration.'.length)
      const translated = t(`migration.errors.${key}`)
      if (translated !== `migration.errors.${key}`) return translated
    }
    return cause.message
  }
  if (cause instanceof Error && cause.message) return cause.message
  return t('migration.errors.requestFailed')
}

async function loadProfiles(keepSelection = true) {
  loadingProfiles.value = true
  profileError.value = ''
  try {
    const list = await listCloudProfiles()
    profiles.value = list
    if (!keepSelection || !list.some(p => p.id === selectedProfileId.value)) {
      selectedProfileId.value = list[0]?.id || ''
    }
    if (selectedProfileId.value) {
      await loadObjects()
    } else {
      objects.value = []
    }
  } catch (cause) {
    profileError.value = extractError(cause)
    ElMessage.error({ message: profileError.value, duration: 5000 })
  } finally {
    loadingProfiles.value = false
  }
}

async function loadObjects() {
  if (!selectedProfileId.value) { objects.value = []; return }
  loadingObjects.value = true
  objectsError.value = ''
  try {
    objects.value = await listCloudObjects(selectedProfileId.value)
  } catch (cause) {
    objects.value = []
    objectsError.value = extractError(cause)
    ElMessage.error({ message: objectsError.value, duration: 5000 })
  } finally {
    loadingObjects.value = false
  }
}

function applyPreset(id: CloudProviderId) {
  const preset = CLOUD_PROVIDER_PRESETS.find(p => p.id === id)
  if (!preset) return
  form.provider = preset.id
  form.protocol = preset.protocol
  form.region = preset.defaultRegion
  form.pathStyle = preset.defaultPathStyle
  form.allowPrivateNetwork = preset.defaultAllowPrivate
  if (!editingId.value && !form.name) {
    form.name = locale.value === 'zh' ? preset.labelZh : preset.labelEn
  }
}

function openCreateDialog() {
  editingId.value = undefined
  editingSecretSet.value = false
  editingPassphraseSet.value = false
  form.name = ''
  form.provider = 'r2'
  form.protocol = 's3'
  form.endpoint = ''
  form.region = 'auto'
  form.bucket = ''
  form.prefix = 'oci-start'
  form.accessKey = ''
  form.secretKey = ''
  form.pathStyle = true
  form.allowPrivateNetwork = false
  form.backupPassphrase = ''
  form.autoBackupEnabled = false
  form.scheduleType = 'daily'
  form.scheduleHour = 3
  form.scheduleDayOfWeek = 1
  form.maxRetain = 10
  editorOpen.value = true
}

function openEditDialog(profile: CloudStorageProfile) {
  editingId.value = profile.id
  editingSecretSet.value = profile.secretKeySet
  editingPassphraseSet.value = profile.passphraseSet
  form.name = profile.name
  form.provider = profile.provider || 'custom_s3'
  form.protocol = profile.protocol || 's3'
  form.endpoint = profile.endpoint
  form.region = profile.region || ''
  form.bucket = profile.bucket || ''
  form.prefix = (profile.prefix || '').replace(/\/+$/, '')
  form.accessKey = profile.accessKey || ''
  form.secretKey = ''
  form.pathStyle = profile.pathStyle
  form.allowPrivateNetwork = profile.allowPrivateNetwork
  form.backupPassphrase = ''
  form.autoBackupEnabled = profile.autoBackupEnabled
  form.scheduleType = profile.scheduleType || 'daily'
  form.scheduleHour = profile.scheduleHour ?? 3
  form.scheduleDayOfWeek = profile.scheduleDayOfWeek || 1
  form.maxRetain = profile.maxRetain ?? 10
  editorOpen.value = true
}

function buildPayload(): CloudStorageProfileInput {
  return {
    id: editingId.value,
    name: form.name.trim(),
    provider: form.provider,
    protocol: form.protocol,
    endpoint: form.endpoint.trim(),
    region: form.region.trim(),
    bucket: form.bucket.trim(),
    prefix: form.prefix.trim(),
    accessKey: form.accessKey.trim(),
    secretKey: form.secretKey,
    pathStyle: form.pathStyle,
    allowPrivateNetwork: form.allowPrivateNetwork,
    backupPassphrase: form.backupPassphrase,
    autoBackupEnabled: form.autoBackupEnabled,
    scheduleType: form.scheduleType,
    scheduleHour: form.scheduleHour,
    scheduleDayOfWeek: form.scheduleDayOfWeek,
    maxRetain: form.maxRetain,
  }
}

async function handleTestForm() {
  if (testing.value) return
  testing.value = true
  try {
    await testCloudProfile(buildPayload())
    ElMessage.success({ message: t('migration.cloudPanel.testSuccess'), showClose: true })
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true, duration: 5000 })
  } finally {
    testing.value = false
  }
}

async function handleTestSelected() {
  const p = selectedProfile.value
  if (!p || testing.value) return
  testing.value = true
  try {
    await testCloudProfile({
      id: p.id,
      name: p.name,
      provider: p.provider,
      protocol: p.protocol,
      endpoint: p.endpoint,
      region: p.region,
      bucket: p.bucket,
      prefix: p.prefix,
      accessKey: p.accessKey,
      pathStyle: p.pathStyle,
      allowPrivateNetwork: p.allowPrivateNetwork,
      autoBackupEnabled: p.autoBackupEnabled,
      scheduleType: p.scheduleType,
      scheduleHour: p.scheduleHour,
      scheduleDayOfWeek: p.scheduleDayOfWeek,
      maxRetain: p.maxRetain,
    })
    ElMessage.success({ message: t('migration.cloudPanel.testSuccess'), showClose: true })
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true, duration: 5000 })
  } finally {
    testing.value = false
  }
}

async function handleSaveProfile() {
  if (savingProfile.value) return
  savingProfile.value = true
  try {
    const saved = await saveCloudProfile(buildPayload())
    editorOpen.value = false
    ElMessage.success({ message: t('migration.cloudPanel.savedProfile'), showClose: true })
    selectedProfileId.value = saved.id
    await loadProfiles(true)
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true, duration: 5000 })
  } finally {
    savingProfile.value = false
  }
}

async function handleDeleteProfile() {
  const p = selectedProfile.value
  if (!p || anyBusy.value) return
  try {
    await ElMessageBox.confirm(
      t('migration.cloudPanel.confirmDeleteProfile', { name: p.name }),
      t('migration.cloudPanel.deleteProfile'),
      { type: 'warning', confirmButtonText: t('migration.cloudPanel.delete'), cancelButtonText: t('migration.cancel') },
    )
  } catch { return }
  try {
    await deleteCloudProfile(p.id)
    ElMessage.success({ message: t('migration.cloudPanel.deletedProfile'), showClose: true })
    await loadProfiles(false)
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true })
  }
}

function triggerUploadBackup() {
  const p = selectedProfile.value
  if (!p || uploading.value || restoring.value) return
  if (!p.passphraseSet) {
    uploadPassphrase.value = ''
    uploadPassDialogOpen.value = true
    return
  }
  void executeUpload()
}

async function confirmUploadWithPassphrase() {
  if (uploadPassphrase.value.trim().length < 8) {
    ElMessage.error({ message: t('migration.cloudPanel.passphraseHint'), showClose: true })
    return
  }
  const pass = uploadPassphrase.value.trim()
  uploadPassDialogOpen.value = false
  uploadPassphrase.value = ''
  await executeUpload(pass)
}

async function executeUpload(passphrase?: string) {
  const p = selectedProfile.value
  if (!p || uploading.value) return
  uploading.value = true
  startCreep(uploadPercent, 15, 90)
  try {
    const res = await uploadCloudBackupNow(p.id, passphrase)
    stopTimer()
    uploadPercent.value = 100
    const msg = res.pruned > 0
      ? t('migration.cloudPanel.uploadSuccessPruned', { name: res.name, pruned: res.pruned })
      : t('migration.cloudPanel.uploadSuccess', { name: res.name, size: formatSize(res.size) })
    ElMessage.success({ message: msg, showClose: true, duration: 4500 })
    await loadProfiles(true)
  } catch (cause) {
    stopTimer()
    ElMessage.error({ message: extractError(cause), showClose: true, duration: 6000 })
  } finally {
    stopTimer()
    uploading.value = false
    uploadPercent.value = 0
  }
}

async function handleDownloadObject(item: RemoteBackupObject) {
  const p = selectedProfile.value
  if (!p || downloadingKey.value) return
  downloadingKey.value = item.key
  try {
    const { blob, filename } = await downloadCloudObject(p.id, item.key)
    const url = URL.createObjectURL(blob)
    const anchor = document.createElement('a')
    anchor.href = url
    anchor.download = filename
    anchor.hidden = true
    document.body.appendChild(anchor)
    anchor.click()
    anchor.remove()
    window.setTimeout(() => URL.revokeObjectURL(url), 60_000)
    ElMessage.success({ message: t('migration.downloadStarted'), showClose: true })
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true })
  } finally {
    downloadingKey.value = ''
  }
}

function openRestoreDialog(item: RemoteBackupObject) {
  if (anyBusy.value) return
  restoreTarget.value = item
  restorePassphrase.value = ''
  restoreChecked.value = false
  restoreDialogOpen.value = true
}

async function confirmCloudRestore() {
  const p = selectedProfile.value
  const item = restoreTarget.value
  if (!p || !item || !restoreChecked.value || restoring.value) return
  restoring.value = true
  startCreep(restorePercent, 12, 92)
  try {
    const receipt = await restoreCloudObject(p.id, item.key, restorePassphrase.value)
    stopTimer()
    restorePercent.value = 100
    restoreDialogOpen.value = false
    ElMessage.success({
      message: t('migration.importSuccessToast', { count: formatNumber(receipt.importedRows) }),
      showClose: true,
      duration: 4500,
    })
    const target = route.path === '/m' || route.path.startsWith('/m/') ? '/m/tenants' : '/tenants/list'
    await router.push(target)
  } catch (cause) {
    stopTimer()
    ElMessage.error({ message: extractError(cause), showClose: true, duration: 6000 })
  } finally {
    stopTimer()
    restoring.value = false
    restorePercent.value = 0
    restorePassphrase.value = ''
  }
}

async function handleDeleteObject(item: RemoteBackupObject) {
  const p = selectedProfile.value
  if (!p || anyBusy.value) return
  try {
    await ElMessageBox.confirm(
      t('migration.cloudPanel.confirmDeleteObject', { name: item.name }),
      t('migration.cloudPanel.delete'),
      { type: 'warning', confirmButtonText: t('migration.cloudPanel.delete'), cancelButtonText: t('migration.cancel') },
    )
  } catch { return }
  try {
    await deleteCloudObject(p.id, item.key)
    ElMessage.success({ message: t('migration.cloudPanel.deletedObject'), showClose: true })
    await loadObjects()
  } catch (cause) {
    ElMessage.error({ message: extractError(cause), showClose: true })
  }
}

function manageProfile(command: string) {
  const profile = selectedProfile.value
  if (!profile || anyBusy.value) return
  if (command === 'edit') openEditDialog(profile)
  if (command === 'test') void handleTestSelected()
  if (command === 'delete') void handleDeleteProfile()
}

onMounted(() => { void loadProfiles(false) })
onBeforeUnmount(() => { stopTimer() })
</script>

<template>
  <div class="cloud-backup-panel">
    <p v-if="loadingProfiles && !profiles.length" class="migration-card cloud-loading" role="status">{{ t('migration.cloudPanel.loading') }}</p>
    <div v-else-if="profileError" class="migration-card cloud-load-error">
      <span class="migration-error">{{ profileError }}</span>
      <GhostBtn @click="loadProfiles()"><i class="i-mdi-refresh" aria-hidden="true" />{{ t('migration.cloudPanel.retry') }}</GhostBtn>
    </div>
    <BackupWorkspace
      v-else-if="!profiles.length"
      icon="i-mdi-cloud-sync-outline"
      :title="t('migration.cloudPanel.emptyTitle')"
      :description="t('migration.cloudPanel.emptyHint')"
      :guide-title="t('migration.cloudPanel.supported')"
    >
      <dl class="migration-details migration-specs">
        <div><dt>{{ t('migration.cloudPanel.encryption') }}</dt><dd>{{ t('migration.cloudPanel.encryptionHint') }}</dd></div>
        <div><dt>{{ t('migration.cloudPanel.schedule') }}</dt><dd>{{ t('migration.cloudPanel.scheduleHint') }}</dd></div>
        <div><dt>{{ t('migration.cloudPanel.retention') }}</dt><dd>{{ t('migration.cloudPanel.retentionHint') }}</dd></div>
      </dl>
      <template #actions>
        <span class="migration-help"><i class="i-mdi-lan-connect" aria-hidden="true" />{{ t('migration.cloudPanel.testHint') }}</span>
        <PrimaryBtn @click="openCreateDialog">
          <i class="i-mdi-plus" aria-hidden="true" />{{ t('migration.cloudPanel.addProfile') }}
        </PrimaryBtn>
      </template>
      <template #guide>
        <section>
          <i class="i-mdi-cloud-outline" aria-hidden="true" />
          <div><h4>{{ t('migration.cloudPanel.providerCloud') }}</h4><p>{{ t('migration.cloudPanel.cloudExamples') }}</p></div>
        </section>
        <section>
          <i class="i-mdi-server-outline" aria-hidden="true" />
          <div><h4>{{ t('migration.cloudPanel.providerOpensource') }}</h4><p>MinIO · RustFS · Garage · SeaweedFS</p></div>
        </section>
        <section>
          <i class="i-mdi-folder-network-outline" aria-hidden="true" />
          <div><h4>WebDAV</h4><p>{{ t('migration.cloudPanel.webdavExamples') }}</p></div>
        </section>
      </template>
    </BackupWorkspace>
    <template v-else>
      <section class="migration-card cloud-profile-card">
        <div class="cloud-profile-bar">
          <div class="cloud-profile-picker">
            <label for="cloud-profile-select" class="migration-label">{{ t('migration.cloudPanel.profileSelect') }}</label>
            <el-select
              id="cloud-profile-select"
              v-model="selectedProfileId"
              :disabled="anyBusy || loadingProfiles || loadingObjects"
              class="cloud-profile-select"
              @change="loadObjects"
            >
              <el-option v-for="p in profiles" :key="p.id" :label="`${p.name} (${presetLabel(p.provider)})`" :value="p.id" />
            </el-select>
          </div>
          <div class="cloud-profile-actions">
            <el-dropdown trigger="click" placement="bottom-end" :disabled="anyBusy || !selectedProfile" @command="manageProfile">
              <GhostBtn :loading="testing" :disabled="anyBusy || !selectedProfile">
                <i class="i-mdi-cog-outline" aria-hidden="true" />{{ t('migration.cloudPanel.manage') }}<i class="i-mdi-chevron-down" aria-hidden="true" />
              </GhostBtn>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item command="edit"><i class="i-mdi-pencil-outline" aria-hidden="true" />{{ t('migration.cloudPanel.editProfile') }}</el-dropdown-item>
                  <el-dropdown-item command="test"><i class="i-mdi-lan-connect" aria-hidden="true" />{{ t('migration.cloudPanel.testConnection') }}</el-dropdown-item>
                  <el-dropdown-item command="delete" divided class="cloud-delete-item"><i class="i-mdi-delete-outline" aria-hidden="true" />{{ t('migration.cloudPanel.deleteProfile') }}</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>
            <GhostBtn :disabled="anyBusy" @click="openCreateDialog">
              <i class="i-mdi-plus" aria-hidden="true" />{{ t('migration.cloudPanel.addProfile') }}
            </GhostBtn>
          </div>
        </div>

        <dl v-if="selectedProfile" class="cloud-summary-grid">
          <div>
            <dt>{{ selectedProfile.protocol === 'webdav' ? t('migration.cloudPanel.webdavRoot') : t('migration.cloudPanel.bucket') }}</dt>
            <dd>
              <span class="cloud-mono">{{ selectedProfile.bucket || '—' }}<span v-if="selectedProfile.prefix"> / {{ selectedProfile.prefix }}</span></span>
              <small :title="selectedProfile.endpoint">{{ selectedProfile.endpoint }}</small>
            </dd>
          </div>
          <div>
            <dt>{{ t('migration.cloudPanel.schedule') }}</dt>
            <dd>
              {{ scheduleSummary(selectedProfile) }}
              <small>{{ selectedProfile.maxRetain > 0 ? t('migration.cloudPanel.retainDesc', { count: selectedProfile.maxRetain }) : t('migration.cloudPanel.retainUnlimited') }}</small>
            </dd>
          </div>
          <div>
            <dt>{{ t('migration.cloudPanel.lastBackup') }}</dt>
            <dd>
              <template v-if="selectedProfile.lastBackupAt">
                <span class="cloud-status-tag" :class="selectedProfile.lastBackupStatus === 'success' ? 'is-ok' : 'is-fail'">
                  {{ t(selectedProfile.lastBackupStatus === 'success' ? 'migration.cloudPanel.statusSuccess' : 'migration.cloudPanel.statusFailed') }}
                </span>
                <small>{{ formatTime(selectedProfile.lastBackupAt) }}</small>
              </template>
              <template v-else>{{ t('migration.cloudPanel.neverBackedUp') }}</template>
            </dd>
          </div>
        </dl>

        <div v-if="uploading" class="cloud-upload-progress">
          <div class="migration-progress-header">
            <span id="cloud-upload-progress-label" class="migration-progress-title">{{ t('migration.cloudPanel.uploading') }}</span>
            <span class="migration-progress-percent">{{ uploadPercent }}%</span>
          </div>
          <progress class="migration-progress-bar" :value="uploadPercent" max="100" aria-labelledby="cloud-upload-progress-label" />
        </div>

      </section>

      <section class="migration-card cloud-objects-card">
        <header class="cloud-objects-header">
          <h3>
            {{ t('migration.cloudPanel.remoteTitle') }}
            <span v-if="!loadingObjects && !objectsError">{{ objects.length }}</span>
          </h3>
          <div class="cloud-primary-bar">
            <GhostBtn :disabled="!selectedProfile || loadingObjects || anyBusy" :loading="loadingObjects" @click="loadObjects">
              <i v-if="!loadingObjects" class="i-mdi-refresh" aria-hidden="true" />{{ t('migration.cloudPanel.refreshList') }}
            </GhostBtn>
            <PrimaryBtn :disabled="!selectedProfile || anyBusy" :loading="uploading" @click="triggerUploadBackup">
              <i v-if="!uploading" class="i-mdi-cloud-upload-outline" aria-hidden="true" />{{ t('migration.cloudPanel.uploadNow') }}
            </PrimaryBtn>
          </div>
        </header>
        <p v-if="loadingObjects" class="cloud-list-state migration-help" role="status">{{ t('migration.cloudPanel.loadingList') }}</p>
        <p v-else-if="objectsError" class="cloud-list-state migration-error">{{ objectsError }}</p>
        <p v-else-if="objects.length === 0" class="cloud-list-state migration-help">{{ t('migration.cloudPanel.remoteEmpty') }}</p>
        <template v-else>
          <MobileRecordList
            v-if="compact"
            list-id="cloud-backup-objects"
            :record-keys="objects.map(o => o.key)"
            :aria-label="t('migration.cloudPanel.remoteTitle')"
          >
            <MobileRecordCard
              v-for="item in objects"
              :key="item.key"
              :record-key="item.key"
              :summary-title="item.name"
              :summary-meta="formatSize(item.size)"
            >
              <template #identity><h4 class="mobile-record-title migration-filename">{{ item.name }}</h4></template>
              <dl class="mobile-record-fields">
                <div><dt>{{ t('migration.cloudPanel.fileSize') }}</dt><dd>{{ formatSize(item.size) }}</dd></div>
                <div><dt>{{ t('migration.cloudPanel.lastModified') }}</dt><dd>{{ formatTime(item.lastModified) }}</dd></div>
              </dl>
              <template #footer>
                <GhostBtn :disabled="anyBusy" @click="openRestoreDialog(item)">{{ t('migration.cloudPanel.restore') }}</GhostBtn>
                <GhostBtn :disabled="anyBusy || downloadingKey === item.key" :loading="downloadingKey === item.key" @click="handleDownloadObject(item)">{{ t('migration.cloudPanel.download') }}</GhostBtn>
                <GhostBtn danger :disabled="anyBusy" @click="handleDeleteObject(item)">{{ t('migration.cloudPanel.delete') }}</GhostBtn>
              </template>
            </MobileRecordCard>
          </MobileRecordList>

          <div v-else class="migration-table-scroll cloud-table-scroll">
            <table class="migration-result-table cloud-objects-table">
              <caption>{{ t('migration.cloudPanel.remoteTitle') }}</caption>
              <thead>
                <tr>
                  <th scope="col">{{ t('migration.cloudPanel.fileName') }}</th>
                  <th scope="col">{{ t('migration.cloudPanel.fileSize') }}</th>
                  <th scope="col">{{ t('migration.cloudPanel.lastModified') }}</th>
                  <th scope="col">{{ t('migration.cloudPanel.actions') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="item in objects" :key="item.key">
                  <th scope="row" class="cloud-obj-name">
                    <span><i class="i-mdi-file-lock-outline" aria-hidden="true" />{{ item.name }}</span>
                  </th>
                  <td>{{ formatSize(item.size) }}</td>
                  <td>{{ formatTime(item.lastModified) }}</td>
                  <td class="cloud-actions-cell">
                    <div class="cloud-row-actions">
                      <GhostBtn :disabled="anyBusy" @click="openRestoreDialog(item)">
                        <i class="i-mdi-cloud-download-outline" aria-hidden="true" />{{ t('migration.cloudPanel.restore') }}
                      </GhostBtn>
                      <GhostBtn :disabled="anyBusy || downloadingKey === item.key" :loading="downloadingKey === item.key" @click="handleDownloadObject(item)">
                        <i class="i-mdi-download" aria-hidden="true" />{{ t('migration.cloudPanel.download') }}
                      </GhostBtn>
                      <GhostBtn danger :disabled="anyBusy" @click="handleDeleteObject(item)">
                        <i class="i-mdi-delete-outline" aria-hidden="true" />{{ t('migration.cloudPanel.delete') }}
                      </GhostBtn>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </section>
    </template>

    <!-- Add / Edit Storage Profile Drawer (slides from right) -->
    <el-drawer
      v-model="editorOpen"
      direction="rtl"
      size="min(560px, 100vw)"
      class="cloud-drawer"
      :title="t(editingId ? 'migration.cloudPanel.editProfile' : 'migration.cloudPanel.addProfile')"
      append-to-body
      :close-on-click-modal="false"
    >
      <form class="cloud-form" @submit.prevent="handleSaveProfile">
        <div class="cloud-form-grid">
          <div class="cloud-field">
            <label for="cloud-provider-select">{{ t('migration.cloudPanel.provider') }}</label>
            <el-select
              id="cloud-provider-select"
              :model-value="form.provider"
              @update:model-value="val => applyPreset(val as CloudProviderId)"
            >
              <el-option-group :label="t('migration.cloudPanel.providerCloud')">
                <el-option v-for="p in cloudPresets" :key="p.id" :label="locale === 'zh' ? p.labelZh : p.labelEn" :value="p.id" />
              </el-option-group>
              <el-option-group :label="t('migration.cloudPanel.providerOpensource')">
                <el-option v-for="p in opensourcePresets" :key="p.id" :label="locale === 'zh' ? p.labelZh : p.labelEn" :value="p.id" />
              </el-option-group>
              <el-option-group :label="t('migration.cloudPanel.providerOther')">
                <el-option v-for="p in otherPresets" :key="p.id" :label="locale === 'zh' ? p.labelZh : p.labelEn" :value="p.id" />
              </el-option-group>
            </el-select>
          </div>
          <div class="cloud-field">
            <label for="cloud-name-input">{{ t('migration.cloudPanel.profileName') }}</label>
            <el-input id="cloud-name-input" v-model="form.name" :placeholder="t('migration.cloudPanel.profileNamePlaceholder')" maxlength="80" />
          </div>
        </div>

        <div class="cloud-field">
          <label for="cloud-endpoint-input">{{ t('migration.cloudPanel.endpoint') }}</label>
          <el-input id="cloud-endpoint-input" v-model="form.endpoint" :placeholder="currentPreset.endpointPlaceholder" />
        </div>

        <div class="cloud-form-grid">
          <div class="cloud-field">
            <label for="cloud-bucket-input">{{ t(isWebDav ? 'migration.cloudPanel.webdavRoot' : 'migration.cloudPanel.bucket') }}</label>
            <el-input id="cloud-bucket-input" v-model="form.bucket" :placeholder="currentPreset.bucketPlaceholder" />
          </div>
          <div v-if="!isWebDav" class="cloud-field">
            <label for="cloud-region-input">{{ t('migration.cloudPanel.region') }}</label>
            <el-input id="cloud-region-input" v-model="form.region" placeholder="auto / us-east-1" />
          </div>
          <div class="cloud-field">
            <label for="cloud-prefix-input">{{ t('migration.cloudPanel.prefix') }}</label>
            <el-input id="cloud-prefix-input" v-model="form.prefix" :placeholder="t('migration.cloudPanel.prefixPlaceholder')" />
          </div>
        </div>

        <div class="cloud-form-grid">
          <div class="cloud-field">
            <label for="cloud-ak-input">{{ t(isWebDav ? 'migration.cloudPanel.webdavUser' : 'migration.cloudPanel.accessKey') }}</label>
            <el-input id="cloud-ak-input" v-model="form.accessKey" autocomplete="off" />
          </div>
          <div class="cloud-field">
            <label for="cloud-sk-input">{{ t(isWebDav ? 'migration.cloudPanel.webdavPass' : 'migration.cloudPanel.secretKey') }}</label>
            <el-input
              id="cloud-sk-input"
              v-model="form.secretKey"
              type="password"
              show-password
              autocomplete="new-password"
              :placeholder="editingSecretSet ? t('migration.cloudPanel.keepExistingSecret') : ''"
            />
          </div>
        </div>

        <div class="cloud-toggles">
          <label v-if="!isWebDav" class="migration-check">
            <input v-model="form.pathStyle" type="checkbox" />
            <span>{{ t('migration.cloudPanel.pathStyle') }}</span>
          </label>
          <label class="migration-check">
            <input v-model="form.allowPrivateNetwork" type="checkbox" />
            <span>{{ t('migration.cloudPanel.allowPrivate') }}</span>
          </label>
        </div>

        <div class="cloud-field">
          <label for="cloud-passphrase-input">{{ t('migration.cloudPanel.passphrase') }}</label>
          <small id="cloud-passphrase-hint" class="migration-help">{{ t('migration.cloudPanel.passphraseHint') }}</small>
          <el-input
            id="cloud-passphrase-input"
            v-model="form.backupPassphrase"
            type="password"
            show-password
            autocomplete="new-password"
            aria-describedby="cloud-passphrase-hint"
            :placeholder="editingPassphraseSet ? t('migration.cloudPanel.keepExistingPassphrase') : t('migration.cloudPanel.passphrasePlaceholder')"
          />
        </div>

        <div class="cloud-schedule-box">
          <label class="migration-check">
            <input v-model="form.autoBackupEnabled" type="checkbox" />
            <span>{{ t('migration.cloudPanel.autoBackup') }}</span>
          </label>
          <div class="cloud-form-grid cloud-schedule-grid">
            <div v-if="form.autoBackupEnabled" class="cloud-field">
              <label for="cloud-sched-type">{{ t('migration.cloudPanel.scheduleType') }}</label>
              <el-select id="cloud-sched-type" v-model="form.scheduleType">
                <el-option value="daily" :label="t('migration.cloudPanel.daily')" />
                <el-option value="weekly" :label="t('migration.cloudPanel.weekly')" />
              </el-select>
            </div>
            <div v-if="form.autoBackupEnabled && form.scheduleType === 'weekly'" class="cloud-field">
              <label for="cloud-sched-day">{{ t('migration.cloudPanel.scheduleDay') }}</label>
              <el-select id="cloud-sched-day" v-model="form.scheduleDayOfWeek">
                <el-option v-for="(d, idx) in (tm('migration.cloudPanel.weekdays') as string[])" :key="idx" :value="idx + 1" :label="d" />
              </el-select>
            </div>
            <div v-if="form.autoBackupEnabled" class="cloud-field">
              <label for="cloud-sched-hour">{{ t('migration.cloudPanel.scheduleHour') }}</label>
              <el-input-number id="cloud-sched-hour" v-model="form.scheduleHour" :min="0" :max="23" />
            </div>
            <div class="cloud-field">
              <label for="cloud-max-retain">{{ t('migration.cloudPanel.maxRetain') }}</label>
              <el-input-number id="cloud-max-retain" v-model="form.maxRetain" :min="0" :max="200" />
            </div>
          </div>
          <small class="migration-help">{{ t('migration.cloudPanel.maxRetainHint') }}</small>
        </div>
      </form>
      <template #footer>
        <GhostBtn :disabled="savingProfile" :loading="testing" @click="handleTestForm">
          <i class="i-mdi-lan-connect" aria-hidden="true" />{{ t('migration.cloudPanel.testConnection') }}
        </GhostBtn>
        <GhostBtn :disabled="savingProfile" @click="editorOpen = false">{{ t('migration.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="savingProfile" @click="handleSaveProfile">{{ t('migration.cloudPanel.saveProfile') }}</PrimaryBtn>
      </template>
    </el-drawer>

    <!-- Upload Passphrase Drawer (slides from right when profile has no saved passphrase) -->
    <el-drawer
      v-model="uploadPassDialogOpen"
      direction="rtl"
      size="min(440px, 100vw)"
      class="cloud-drawer"
      :title="t('migration.cloudPanel.uploadPassphraseTitle')"
      append-to-body
      :close-on-click-modal="false"
    >
      <div class="cloud-form">
        <p class="migration-help">{{ t('migration.cloudPanel.uploadPassphraseHint') }}</p>
        <el-input
          v-model="uploadPassphrase"
          type="password"
          show-password
          autocomplete="new-password"
          :placeholder="t('migration.cloudPanel.passphrasePlaceholder')"
          @keyup.enter="confirmUploadWithPassphrase"
        />
      </div>
      <template #footer>
        <GhostBtn @click="uploadPassDialogOpen = false">{{ t('migration.cancel') }}</GhostBtn>
        <PrimaryBtn @click="confirmUploadWithPassphrase">{{ t('migration.cloudPanel.uploadNow') }}</PrimaryBtn>
      </template>
    </el-drawer>

    <!-- Restore Confirmation & Progress Drawer (slides from right) -->
    <el-drawer
      v-model="restoreDialogOpen"
      direction="rtl"
      size="min(480px, 100vw)"
      class="cloud-drawer"
      :title="t(restoring ? 'migration.progressTitle' : 'migration.cloudPanel.restoreTitle')"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="!restoring"
      :show-close="!restoring"
    >
      <template v-if="restoring">
        <div class="migration-progress-panel">
          <div class="migration-progress-header">
            <span id="cloud-restore-progress-label" class="migration-progress-title">{{ t('migration.cloudPanel.restoring') }}</span>
            <span class="migration-progress-percent">{{ restorePercent }}%</span>
          </div>
          <progress class="migration-progress-bar" :value="restorePercent" max="100" aria-labelledby="cloud-restore-progress-label" />
          <p class="migration-progress-warning">
            <i class="i-mdi-alert-outline" aria-hidden="true" />
            <span>{{ t('migration.progressWarning') }}</span>
          </p>
        </div>
      </template>
      <template v-else-if="restoreTarget">
        <div class="cloud-form">
          <p class="migration-help">{{ t('migration.cloudPanel.restoreHint', { name: restoreTarget.name }) }}</p>
          <dl class="migration-details">
            <div><dt>{{ t('migration.cloudPanel.fileName') }}</dt><dd class="migration-filename">{{ restoreTarget.name }}</dd></div>
            <div><dt>{{ t('migration.cloudPanel.fileSize') }}</dt><dd>{{ formatSize(restoreTarget.size) }}</dd></div>
          </dl>
          <div class="cloud-field cloud-restore-pass">
            <label for="cloud-restore-pass-input">{{ t('migration.cloudPanel.restorePassphraseLabel') }}</label>
            <small id="cloud-restore-pass-hint" class="migration-help">{{ t('migration.cloudPanel.restorePassphraseHint') }}</small>
            <el-input
              id="cloud-restore-pass-input"
              v-model="restorePassphrase"
              type="password"
              show-password
              autocomplete="off"
              aria-describedby="cloud-restore-pass-hint"
              :placeholder="t('migration.cloudPanel.restorePassphrasePlaceholder')"
            />
          </div>
          <label class="migration-check">
            <input v-model="restoreChecked" type="checkbox" />
            <span>{{ t('migration.cloudPanel.restoreConfirmCheck') }}</span>
          </label>
        </div>
      </template>
      <template #footer>
        <GhostBtn :disabled="restoring" @click="restoreDialogOpen = false">{{ t('migration.cancel') }}</GhostBtn>
        <PrimaryBtn :disabled="!restoreChecked || restoring" :loading="restoring" @click="confirmCloudRestore">
          {{ t('migration.cloudPanel.restoreStart') }}
        </PrimaryBtn>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.cloud-backup-panel { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--panel-gap); }
.cloud-loading, .cloud-load-error { margin: 0; padding: var(--panel-pad); }
.cloud-load-error { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; }
.cloud-load-error .migration-error { flex: 1; min-width: 0; margin: 0; }
.cloud-profile-card, .cloud-objects-card { padding: 0 var(--panel-pad); }
.cloud-profile-card { padding-bottom: 18px; }
.cloud-profile-bar, .cloud-objects-header {
  display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; padding-block: 14px;
}
.cloud-profile-picker { display: flex; align-items: center; min-width: 0; flex: 1 1 300px; gap: 12px; }
.cloud-profile-picker > label { flex: none; font-weight: 600; }
.cloud-profile-select { min-width: 0; max-width: 360px; }
.cloud-profile-actions, .cloud-primary-bar { display: flex; flex-wrap: wrap; gap: 8px; }
.cloud-profile-actions .btn, .cloud-primary-bar .btn { max-width: 100%; }
html:root .el-dropdown-menu__item.cloud-delete-item { color: var(--status-danger); }
.cloud-summary-grid {
  display: grid; grid-template-columns: minmax(0, 1.6fr) repeat(2, minmax(0, 1fr));
  gap: 14px; margin: 0; padding-top: 16px; border-top: 1px solid var(--border);
}
.cloud-summary-grid > div { min-width: 0; }
.cloud-summary-grid > div + div { padding-left: clamp(16px, 2.5cqi, 36px); border-left: 1px solid var(--border); }
.cloud-summary-grid dt { font-size: var(--font-size-secondary); color: var(--text-secondary); }
.cloud-summary-grid dd { margin: 6px 0 0; font-weight: 500; overflow-wrap: anywhere; }
.cloud-summary-grid small {
  display: block; margin-top: 4px; font-size: var(--font-size-secondary); color: var(--text-secondary); font-weight: 400;
}
.cloud-mono { font: var(--font-size-secondary)/1.5 var(--mono); }
.cloud-status-tag { display: inline-flex; align-items: center; gap: 7px; }
.cloud-status-tag::before { content: ''; width: 7px; height: 7px; background: currentColor; border-radius: 50%; }
.cloud-status-tag.is-ok { color: var(--status-ok); }
.cloud-status-tag.is-fail { color: var(--status-danger); }
.cloud-upload-progress { margin-top: 16px; display: grid; gap: 8px; }
.cloud-objects-header h3 { display: flex; align-items: center; gap: 8px; margin: 0; font-size: var(--font-size-section); font-weight: 600; }
.cloud-objects-header h3 span {
  padding: 1px 7px; border-radius: var(--r-sm); background: var(--bg-card-subtle);
  color: var(--text-secondary); font-size: var(--font-size-secondary); font-variant-numeric: tabular-nums;
}
.cloud-list-state { text-align: center; padding: 32px 12px; margin: 0; border-top: 1px solid var(--border); }
.cloud-table-scroll { margin: 0 calc(-1 * var(--panel-pad)); border-radius: 0 0 var(--r-card) var(--r-card); }
.cloud-objects-table tbody tr:last-child > * { border-bottom: 0; }
.cloud-objects-table caption { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); }
.cloud-objects-table { font-size: var(--font-size-secondary); }
.cloud-objects-table :is(td, th) { padding: 9px 12px; text-align: left; font-variant-numeric: tabular-nums; }
.cloud-objects-table :is(td, th):last-child { text-align: right; padding-right: var(--panel-pad); }
.cloud-objects-table thead th {
  background: color-mix(in srgb, var(--bg-card-subtle) 55%, var(--bg-card));
  border-top: 1px solid var(--border); color: var(--text-secondary); font-weight: 600;
}
.cloud-objects-table th:first-child { padding-left: var(--panel-pad); }
.cloud-obj-name > span { display: flex; align-items: center; gap: 8px; white-space: normal; word-break: break-all; }
.cloud-obj-name i { color: var(--brand); }
.cloud-row-actions { display: inline-flex; flex-wrap: wrap; gap: 8px; }
.cloud-actions-cell .cloud-row-actions { flex-wrap: nowrap; gap: 4px; }
.cloud-actions-cell .btn { border: 0; background: transparent; padding: 4px 7px; }
.cloud-actions-cell .btn:not(:disabled):hover { background: var(--brand-subtle); }
.cloud-actions-cell .btn.danger:not(:disabled):hover { background: var(--status-danger-bg); }
.cloud-actions-cell .btn i { width: 16px; height: 16px; }
@container backup (max-width: 900px) {
  .cloud-actions-cell .btn i { display: none; }
  .cloud-objects-table :is(td, th) { padding-inline: 7px; }
}
/* A desktop sidebar can leave less space than a tablet in portrait. */
@container backup (max-width: 800px) {
  .cloud-table-scroll { margin-inline: 0; border-radius: 0; border-top: 1px solid var(--border); }
  .cloud-objects-table, .cloud-objects-table tbody { display: block; }
  .cloud-objects-table tbody tr:last-child { border-bottom: 0; }
  .cloud-objects-table tbody td:last-child { padding-right: 0; }
  .cloud-objects-table thead { position: absolute; clip-path: inset(50%); width: 1px; height: 1px; overflow: hidden; }
  .cloud-objects-table tr {
    display: grid; align-items: center; grid-template-columns: auto minmax(0, 1fr) auto;
    gap: 5px 12px; padding-block: 12px; border-bottom: 1px solid var(--border);
  }
  .cloud-objects-table tbody :is(th:first-child, td) { padding: 0; border: 0; }
  .cloud-obj-name { grid-column: 1 / 3; }
  .cloud-actions-cell { grid-area: 1 / 3 / 3 / 4; }
  .cloud-objects-table td:not(.cloud-actions-cell) { white-space: normal; color: var(--text-secondary); }
}
@container backup (max-width: 650px) {
  .cloud-profile-picker { display: grid; grid-template-columns: minmax(0, 1fr); gap: 6px; }
  .cloud-profile-select { max-width: none; }
  .cloud-profile-actions, .cloud-primary-bar { flex: 1 1 100%; }
  .cloud-summary-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .cloud-summary-grid > div:first-child { grid-column: 1 / -1; }
  .cloud-summary-grid > div + div { border: 0; padding: 0; }
  .cloud-objects-card .mobile-record-list { padding-inline: 0; border-top: 1px solid var(--border); }
  .cloud-objects-card .mobile-record-title { font-size: var(--font-size-secondary); }
}
@container backup (max-width: 350px) {
  .cloud-profile-actions .btn i:first-child { display: none; }
  .cloud-summary-grid dd { font-size: var(--font-size-secondary); }
}
.cloud-form { display: grid; grid-template-columns: minmax(0, 1fr); gap: 18px; }
.cloud-form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; }
.cloud-field { display: grid; grid-template-columns: minmax(0, 1fr); align-content: start; gap: 6px; }
.cloud-field .el-input-number { width: 100%; }
.cloud-field label { font-size: var(--font-size-secondary); font-weight: 500; color: var(--text-primary); }
.cloud-toggles { display: grid; grid-template-columns: minmax(0, 1fr); gap: 8px; padding: 10px 12px; border: 1px solid var(--border); border-radius: var(--r-sm); background: var(--bg-card-subtle); }
.cloud-schedule-box { display: grid; grid-template-columns: minmax(0, 1fr); gap: 12px; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--r-sm); background: var(--bg-card-subtle); }
.cloud-schedule-grid { align-items: end; }
.cloud-restore-pass { margin-bottom: 14px; }
@media (max-width: 680px) {
  .cloud-form-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
