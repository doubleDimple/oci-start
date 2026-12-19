<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import PageBackButton from '@/components/PageBackButton.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import MobileRecordCard from '@/components/MobileRecordCard.vue'
import MobileRecordList from '@/components/MobileRecordList.vue'
import { vErrorToast } from '@/utils/errorToast'
import { useCompactViewport } from '@/composables/useCompactViewport'
import { isExportCode, normalizeExportCode } from '@/api/exportVerification'
import SecuritySecretInput from '@/views/settings/security/SecuritySecretInput.vue'
import BackupWorkspace from './migration/BackupWorkspace.vue'
import CloudBackupPanel from './migration/CloudBackupPanel.vue'
import { useMigration } from './migration/useMigration'
import './migration/migration.scss'

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const compact = useCompactViewport()
const currentSite = window.location.origin
const page = useMigration()
const {
  artifact, exportState, exportSaved, file, masterKey, fileValidating, fileProblem, keyProblem,
  canImport, preparedImport, importState, importAttempt, importProgress, contextLocked, busy, requiresReview,
} = page
const active = ref<'export' | 'import' | 'cloud'>('export')
const cloudBusy = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)
const exportDialog = ref<HTMLDialogElement | null>(null)
const exportCodeInput = ref<HTMLInputElement | null>(null)
const scrollArea = ref<HTMLElement | null>(null)
const confirmChecked = ref(false)
const reviewChecked = ref(false)
const dragDepth = ref(0)
const clearVisible = ref(false)
const leaveVisible = ref(false)
const downloadNotice = ref(false)
const exportDialogOpen = ref(false)
const exportCode = ref('')
const exportCodeTouched = ref(false)
const exportSendingCode = ref(false)
const exportCodeSent = ref(false)
const exportSendError = ref('')
let exportSendController: AbortController | undefined
const actionLocked = computed(() => busy.value || cloudBusy.value || !!preparedImport.value || clearVisible.value || leaveVisible.value || exportDialogOpen.value)
const unsavedExport = computed(() => !!artifact.value && !exportSaved.value)
const importDraft = computed(() => !!file.value || !!masterKey.value)
const resultVisible = computed(() => importState.value.outcome === 'success' || requiresReview.value)
const tableRows = computed(() => importState.value.result?.tables ?? [])
const exportCodeValid = computed(() => isExportCode(exportCode.value))
const exportCodeLength = computed(() => exportCode.value.trim().length)
const exportCodeError = computed(() => {
  if (exportCodeTouched.value && !exportCodeValid.value) return t('migration.exportCodeInvalid')
  if (exportState.value.problem) return errorLabel(exportState.value.problem)
  return ''
})
const exportSubmitDisabled = computed(() => exportSendingCode.value || exportState.value.pending || !exportCodeSent.value || !exportCodeValid.value)
const progressPhaseLabel = computed(() => {
  const phase = importProgress.value.phase
  if (phase === 'validating') return t('migration.progressValidating')
  if (phase === 'uploading') return t('migration.progressUploading')
  if (phase === 'processing') return t('migration.progressProcessing')
  if (phase === 'done') return t('migration.progressDone')
  return t('migration.importing')
})
const progressBytesLabel = computed(() => {
  const { phase, loaded, total } = importProgress.value
  if (phase !== 'uploading' || total <= 0) return ''
  return t('migration.progressUploadingBytes', { loaded: size(loaded), total: size(total) })
})
const progressSteps = computed(() => {
  const phase = importProgress.value.phase
  const order = phase === 'done' ? 3 : phase === 'processing' ? 2 : phase === 'uploading' ? 1 : 0
  return [
    { key: 'validate', label: t('migration.progressStepValidate'), state: order > 0 ? 'done' : 'active' },
    { key: 'upload', label: t('migration.progressStepUpload'), state: order > 1 ? 'done' : order === 1 ? 'active' : 'pending' },
    { key: 'write', label: t('migration.progressStepWrite'), state: order > 2 ? 'done' : order === 2 ? 'active' : 'pending' },
  ]
})
let finishNavigation: ((value: boolean) => void) | undefined
let redirectingAfterImport = false

function number(value: number) { return new Intl.NumberFormat(locale.value).format(value) }
function size(value: number) {
  if (value < 1024) return `${number(value)} B`
  const unit = value < 1024 * 1024 ? 'KiB' : 'MiB'
  return `${new Intl.NumberFormat(locale.value, { maximumFractionDigits: 2 }).format(value / (unit === 'KiB' ? 1024 : 1024 * 1024))} ${unit}`
}
function errorLabel(problem: { key: string; detail?: string } | null) { return problem ? problem.detail || t(`migration.errors.${problem.key}`) : '' }
function back() { if (window.history.state?.back) router.back(); else void router.push('/boot/dashboard') }
async function selectSection(section: 'export' | 'import' | 'cloud') {
  if (actionLocked.value || contextLocked.value || requiresReview.value || active.value === section) return
  active.value = section; dragDepth.value = 0; downloadNotice.value = false
  await nextTick()
  if (scrollArea.value) scrollArea.value.scrollTop = 0
  scrollArea.value?.querySelector('h2')?.focus({ preventScroll: true })
}
function exportTab() { void selectSection('export') }
function importTab() { void selectSection('import') }
function cloudTab() { void selectSection('cloud') }
async function dispatchExportCode() {
  exportSendController?.abort()
  const controller = new AbortController()
  exportSendController = controller
  exportSendingCode.value = true
  exportSendError.value = ''
  exportCodeSent.value = false
  try {
    await page.sendExportCode(controller.signal)
    if (exportSendController === controller && !controller.signal.aborted) {
      exportCodeSent.value = true
      await nextTick()
      exportCodeInput.value?.focus()
    }
  } catch (cause) {
    if (exportSendController === controller && !controller.signal.aborted) {
      exportSendError.value = cause instanceof Error && cause.message
        ? cause.message
        : t('migration.exportCodeSendFailed')
    }
  } finally {
    if (exportSendController === controller) {
      exportSendingCode.value = false
      exportSendController = undefined
    }
  }
}
async function generateBackup() {
  if (actionLocked.value || requiresReview.value || artifact.value) return
  downloadNotice.value = false
  exportCode.value = ''
  exportCodeTouched.value = false
  exportSendError.value = ''
  exportCodeSent.value = false
  exportDialogOpen.value = true
  await nextTick()
  const dialog = exportDialog.value
  if (dialog && !dialog.open) dialog.showModal()
  await dispatchExportCode()
}
function closeExportDialog() {
  if (exportState.value.pending) return
  exportSendController?.abort()
  exportSendController = undefined
  exportSendingCode.value = false
  exportDialogOpen.value = false
  const dialog = exportDialog.value
  if (dialog?.open) dialog.close()
}
function onExportDialogCancel(event: Event) {
  if (exportSendingCode.value || exportState.value.pending) {
    event.preventDefault()
    return
  }
  exportSendController?.abort()
  exportSendController = undefined
  exportDialogOpen.value = false
}
function onExportDialogClose() {
  const dialog = exportDialog.value
  if (dialog) dialog.returnValue = ''
  exportDialogOpen.value = false
}
function onExportCodeInput(event: Event) {
  const input = event.target as HTMLInputElement
  exportCode.value = input.value
  if (exportState.value.problem) page.cancelExport()
}
async function submitExportBackup() {
  if (exportSendingCode.value || exportState.value.pending || !exportCodeSent.value) return
  exportCodeTouched.value = true
  if (!exportCodeValid.value) {
    exportCodeInput.value?.focus()
    return
  }
  const ok = await page.exportBackupWithCode(normalizeExportCode(exportCode.value))
  if (ok) {
    exportDialogOpen.value = false
    const dialog = exportDialog.value
    if (dialog?.open) dialog.close()
    exportCode.value = ''
    if (scrollArea.value) scrollArea.value.scrollTop = 0
  }
}
async function downloadBackup() { downloadNotice.value = await page.downloadBackup() }
async function downloadKey() { downloadNotice.value = await page.downloadKey() }
function updateSaved(event: Event) { page.ackExportSaved((event.target as HTMLInputElement).checked) }
function requestClear() { if (!actionLocked.value) clearVisible.value = true }
function cancelClear() { clearVisible.value = false }
function clearBackup() { page.clearExport(); downloadNotice.value = false; clearVisible.value = false }
function chooseFile() { if (!actionLocked.value && !requiresReview.value && !resultVisible.value) fileInput.value?.click() }
function selectedFile(event: Event) {
  const input = event.target as HTMLInputElement
  const selected = input.files?.[0]
  input.value = ''
  if (selected && !actionLocked.value && !requiresReview.value) void page.selectFile(selected)
}
function removeFile() { if (!actionLocked.value && !requiresReview.value) void page.selectFile(null) }
function dragEnter(event: DragEvent) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  if (!actionLocked.value && !requiresReview.value) dragDepth.value += 1
}
function dragOver(event: DragEvent) {
  if (!event.dataTransfer?.types.includes('Files')) return
  event.preventDefault()
  if (event.dataTransfer) event.dataTransfer.dropEffect = actionLocked.value || requiresReview.value ? 'none' : 'copy'
}
function dragLeave(event: DragEvent) { event.preventDefault(); dragDepth.value = Math.max(0, dragDepth.value - 1) }
function dropFile(event: DragEvent) {
  event.preventDefault(); dragDepth.value = 0
  if (actionLocked.value || requiresReview.value || resultVisible.value) return
  const selected = event.dataTransfer?.files[0]
  if (selected) void page.selectFile(selected)
}
function updateKey(value: string) { page.setMasterKey(value) }
function prepareImport() {
  if (actionLocked.value || requiresReview.value) return
  confirmChecked.value = false
  page.prepareImport()
}
function importEnter(event: KeyboardEvent) {
  if (!(event.target instanceof HTMLInputElement)) return
  if (event.isComposing || event.keyCode === 229) return
  event.preventDefault(); prepareImport()
}
function cancelImport() { if (!contextLocked.value) { page.cancelImportPreparation(); confirmChecked.value = false } }
async function confirmImport() {
  if (!confirmChecked.value || contextLocked.value) return
  await page.confirmImport()
  confirmChecked.value = false
  const outcome = importState.value.outcome
  if (outcome === 'success') {
    const imported = importState.value.result?.importedRows ?? 0
    ElMessage.success({
      message: t('migration.importSuccessToast', { count: number(imported) }),
      showClose: true,
      duration: 4500,
    })
    page.resetImportResult()
    const target = route.path === '/m' || route.path.startsWith('/m/') ? '/m/tenants' : '/tenants/list'
    redirectingAfterImport = true
    try {
      await router.push(target)
    } finally {
      redirectingAfterImport = false
    }
    return
  }
  if (importState.value.problem) {
    const summary = errorLabel(importState.value.problem)
    const suffix = outcome === 'rolledBack' ? t('migration.rolledBack') : outcome === 'rejected' ? t('migration.rejected') : ''
    ElMessage.error({
      message: suffix ? `${summary} ${suffix}` : summary,
      showClose: true,
      duration: 6000,
    })
  }
  if (scrollArea.value) scrollArea.value.scrollTop = 0
}
function finishImport() { page.resetImportResult(); reviewChecked.value = false }
function acknowledgeReview() {
  if (!reviewChecked.value) return
  page.acknowledgeImportReviewed(); reviewChecked.value = false
}
function cancelLeave() {
  leaveVisible.value = false
  const resolve = finishNavigation; finishNavigation = undefined; resolve?.(false)
}
function acceptLeave() {
  leaveVisible.value = false
  const resolve = finishNavigation; finishNavigation = undefined; resolve?.(true)
}
function beforeUnload(event: BeforeUnloadEvent) {
  if (busy.value || unsavedExport.value || importDraft.value || requiresReview.value) {
    event.preventDefault(); event.returnValue = ''
  }
}
onBeforeRouteLeave(() => {
  if (redirectingAfterImport) return true
  if (busy.value || preparedImport.value || requiresReview.value || clearVisible.value || leaveVisible.value || exportDialogOpen.value) return false
  if (!unsavedExport.value && !importDraft.value) return true
  return new Promise<boolean>(resolve => { finishNavigation = resolve; leaveVisible.value = true })
})
onMounted(() => window.addEventListener('beforeunload', beforeUnload))
onBeforeUnmount(() => {
  exportSendController?.abort(); exportSendController = undefined
  finishNavigation?.(false); finishNavigation = undefined
  window.removeEventListener('beforeunload', beforeUnload)
})
</script>

<template>
  <section class="migration-page">
    <header class="migration-toolbar">
      <PageBackButton :disabled="actionLocked || requiresReview" @click="back" />
      <nav class="migration-tabs" :aria-label="t('migration.navigation')">
        <button type="button" :class="{ 'is-active': active === 'export' }" :aria-current="active === 'export' ? 'page' : undefined" :disabled="actionLocked || requiresReview" @click="exportTab"><i class="i-mdi-tray-arrow-down" aria-hidden="true" />{{ t('migration.export') }}</button>
        <button type="button" :class="{ 'is-active': active === 'import' }" :aria-current="active === 'import' ? 'page' : undefined" :disabled="actionLocked || requiresReview" @click="importTab"><i class="i-mdi-tray-arrow-up" aria-hidden="true" />{{ t('migration.import') }}</button>
        <button type="button" :class="{ 'is-active': active === 'cloud' }" :aria-current="active === 'cloud' ? 'page' : undefined" :disabled="actionLocked || requiresReview" @click="cloudTab"><i class="i-mdi-cloud-sync-outline" aria-hidden="true" />{{ t('migration.cloud') }}</button>
      </nav>
      <div class="migration-site" data-page-error-anchor>
        <i class="i-mdi-web" aria-hidden="true" />
        <span>{{ t('migration.currentSite') }}</span>
        <strong :title="currentSite">{{ currentSite }}</strong>
      </div>
    </header>

    <div ref="scrollArea" class="migration-scroll">
      <div class="migration-body">
        <template v-if="active === 'export'">
          <PageErrorNotice v-if="exportState.problem" :notify="!!artifact">{{ errorLabel(exportState.problem) }}</PageErrorNotice>
          <BackupWorkspace
            :title="t(artifact ? 'migration.generated' : 'migration.exportTitle')"
            :description="t(artifact ? 'migration.generatedHint' : 'migration.exportHint')"
            :icon="artifact ? 'i-mdi-check-circle-outline' : 'i-mdi-database-export-outline'"
            :success="!!artifact"
            :guide-title="t('migration.scope')"
          >
            <template v-if="artifact">
              <div class="migration-artifact">
                <i class="i-mdi-file-lock-outline" aria-hidden="true" />
                <div>
                  <strong>{{ artifact.filename }}</strong>
                  <small>{{ size(artifact.blob.size) }}</small>
                </div>
                <GhostBtn :disabled="actionLocked" @click="downloadBackup">
                  <i class="i-mdi-download" aria-hidden="true" />{{ t('migration.downloadBackup') }}
                </GhostBtn>
              </div>
              <div class="migration-key-section">
                <SecuritySecretInput id="migration-export-key" :label="t('migration.masterKey')" :model-value="artifact.masterKey" readonly copyable autocomplete="off" :disabled="actionLocked" />
                <GhostBtn :disabled="actionLocked" @click="downloadKey">
                  <i class="i-mdi-key-outline" aria-hidden="true" />{{ t('migration.downloadKey') }}
                </GhostBtn>
              </div>
              <p v-if="downloadNotice" class="migration-help" role="status">{{ t('migration.downloadStarted') }}</p>
            </template>
            <dl v-else class="migration-details migration-specs">
              <div><dt>{{ t('migration.format') }}</dt><dd>{{ t('migration.formatValue') }}</dd></div>
              <div><dt>{{ t('migration.fileLimit') }}</dt><dd>{{ t('migration.fileLimitValue') }}</dd></div>
              <div><dt>{{ t('migration.rowLimit') }}</dt><dd>{{ t('migration.rowLimitValue') }}</dd></div>
              <div><dt>{{ t('migration.fieldLimit') }}</dt><dd>{{ t('migration.fieldLimitValue') }}</dd></div>
            </dl>
            <template #actions>
              <template v-if="artifact">
                <label class="migration-check"><input type="checkbox" :checked="exportSaved" :disabled="actionLocked" @change="updateSaved" /><span>{{ t('migration.exportSaved') }}</span></label>
                <GhostBtn :disabled="actionLocked" @click="requestClear">{{ t('migration.clearExport') }}</GhostBtn>
              </template>
              <template v-else>
                <span class="migration-help"><i class="i-mdi-shield-check-outline" aria-hidden="true" />{{ t('migration.verifyHint') }}</span>
                <PrimaryBtn :disabled="actionLocked || requiresReview" :loading="exportState.pending" @click="generateBackup">
                  <i v-if="!exportState.pending" class="i-mdi-lock-outline" aria-hidden="true" />{{ t(exportState.pending ? 'migration.generating' : 'migration.generate') }}
                </PrimaryBtn>
              </template>
            </template>
            <template #guide>
              <section>
                <i class="i-mdi-database-outline" aria-hidden="true" />
                <div><h4>{{ t('migration.includes') }}</h4><p>{{ t('migration.includesValue') }}</p></div>
              </section>
              <section>
                <i class="i-mdi-file-remove-outline" aria-hidden="true" />
                <div>
                  <h4>{{ t('migration.excludes') }}</h4>
                  <p>{{ t('migration.scopeHint') }}</p>
                  <details>
                    <summary>{{ t('migration.excludedList') }}</summary>
                    <p>{{ t('migration.excludesValue') }}</p>
                  </details>
                </div>
              </section>
              <section>
                <i class="i-mdi-key-outline" aria-hidden="true" />
                <div><h4>{{ t('migration.keyStorage') }}</h4><p>{{ t('migration.keyHint') }}</p></div>
              </section>
            </template>
          </BackupWorkspace>
        </template>

        <template v-else-if="active === 'cloud'">
          <CloudBackupPanel @busy-change="cloudBusy = $event" />
        </template>

        <template v-else>
          <div v-if="requiresReview" class="migration-card migration-heading">
            <span class="migration-heading-icon" aria-hidden="true"><i class="i-mdi-database-import-outline" /></span>
            <div><h2 tabindex="-1">{{ t('migration.unknownTitle') }}</h2><p>{{ t('migration.unknownHint') }}</p></div>
          </div>
          <template v-if="resultVisible">
            <div class="migration-result-summary">
              <dl v-if="importAttempt" class="migration-details migration-stat-card"><div><dt>{{ t('migration.resultFile') }}</dt><dd class="migration-filename">{{ importAttempt.filename }}</dd></div></dl>
              <dl v-if="importState.result" class="migration-details migration-stat-card">
                <div><dt>{{ t('migration.importedRows') }}</dt><dd>{{ number(importState.result.importedRows) }}</dd></div>
                <div><dt>{{ t('migration.preservedRows') }}</dt><dd>{{ number(importState.result.preservedRows) }}</dd></div>
              </dl>
            </div>
            <template v-if="importState.result">
              <MobileRecordList v-if="compact" drilldown list-id="migration-table-results" :record-keys="tableRows.map(row => row.table)" class="migration-mobile-list" :aria-label="t('migration.tableResults')">
                <MobileRecordCard v-for="row in tableRows" :key="row.table" :record-key="row.table" :summary-title="row.table" :summary-meta="`${t('migration.importedRows')}: ${number(row.importedRows)}`">
                  <template #identity><h3 class="mobile-record-title">{{ row.table }}</h3></template>
                  <dl class="mobile-record-fields"><div><dt>{{ t('migration.importedRows') }}</dt><dd>{{ number(row.importedRows) }}</dd></div><div><dt>{{ t('migration.preservedRows') }}</dt><dd>{{ number(row.preservedRows) }}</dd></div></dl>
                </MobileRecordCard>
              </MobileRecordList>
              <div v-else class="migration-table-scroll"><table class="migration-result-table"><caption>{{ t('migration.tableResults') }}</caption><thead><tr><th scope="col">{{ t('migration.dataTable') }}</th><th scope="col">{{ t('migration.importedRows') }}</th><th scope="col">{{ t('migration.preservedRows') }}</th></tr></thead><tbody><tr v-for="row in tableRows" :key="row.table"><th scope="row">{{ row.table }}</th><td>{{ number(row.importedRows) }}</td><td>{{ number(row.preservedRows) }}</td></tr></tbody></table></div>
            </template>
            <label v-if="requiresReview" class="migration-check migration-review-check"><input v-model="reviewChecked" type="checkbox" /><span>{{ t('migration.unknownReview') }}</span></label>
          </template>
          <template v-else>
            <PageErrorNotice v-if="importState.problem" :notify="false"><p>{{ errorLabel(importState.problem) }}</p><p>{{ t(importState.outcome === 'rolledBack' ? 'migration.rolledBack' : 'migration.rejected') }}</p><GhostBtn @click="finishImport">{{ t('migration.editAfterFailure') }}</GhostBtn></PageErrorNotice>
            <form id="migration-import-form" class="migration-form" @submit.prevent="prepareImport">
              <BackupWorkspace
                icon="i-mdi-database-import-outline"
                :title="t('migration.importTitle')"
                :description="t('migration.importHint')"
                :guide-title="t('migration.importNotes')"
              >
                <div class="migration-file-field">
                  <span id="migration-file-label" class="migration-label">{{ t('migration.selectFile') }}</span>
                  <input ref="fileInput" class="migration-hidden-file" type="file" accept=".enc" tabindex="-1" :disabled="actionLocked" :aria-label="t('migration.selectFile')" @change="selectedFile" />
                  <div class="migration-drop-zone" :class="{ 'is-dragging': dragDepth > 0, 'is-disabled': actionLocked }" @dragenter="dragEnter" @dragover="dragOver" @dragleave="dragLeave" @drop="dropFile">
                    <button type="button" class="migration-file-choose" :class="{ 'has-file': file }" :disabled="actionLocked" aria-labelledby="migration-file-label migration-selected-name" @click="chooseFile">
                      <i :class="file ? 'i-mdi-file-lock-outline' : 'i-mdi-cloud-upload-outline'" aria-hidden="true" />
                      <span>
                        <strong id="migration-selected-name" :class="{ 'migration-filename': file }">{{ file?.name || t('migration.dropHint') }}</strong>
                        <small v-if="file">{{ size(file.size) }} · {{ t('migration.replaceFile') }}</small>
                        <small v-else>{{ t('migration.fileHint') }}</small>
                      </span>
                    </button>
                    <button v-if="file" type="button" class="migration-file-remove" :disabled="actionLocked" :aria-label="t('migration.removeFile')" :title="t('migration.removeFile')" @click="removeFile"><i class="i-mdi-close" aria-hidden="true" /></button>
                  </div>
                  <p v-if="fileValidating" class="migration-help" role="status">{{ t('migration.validatingFile') }}</p>
                  <p v-if="fileProblem" class="migration-error" role="alert">{{ errorLabel(fileProblem) }}</p>
                </div>
                <div class="migration-key-field" @keydown.enter="importEnter">
                  <SecuritySecretInput id="migration-import-key" :label="t('migration.masterKey')" :model-value="masterKey" :placeholder="t('migration.keyPlaceholder')" autocomplete="off" :disabled="actionLocked" @update:model-value="updateKey" />
                  <p v-if="keyProblem" class="migration-error" role="alert">{{ t('migration.errors.keyFormat') }}</p>
                </div>
                <template #actions>
                  <span class="migration-help" role="status">
                    <i class="i-mdi-information-outline" aria-hidden="true" />
                    {{ t(contextLocked ? 'migration.importing' : file ? 'migration.importPrepared' : 'migration.importConfirmHint') }}
                  </span>
                  <PrimaryBtn type="submit" :disabled="!canImport || actionLocked" :loading="contextLocked">
                    <i v-if="!contextLocked" class="i-mdi-database-import-outline" aria-hidden="true" />{{ t('migration.startImport') }}
                  </PrimaryBtn>
                </template>
                <template #guide>
                  <section>
                    <i class="i-mdi-database-plus-outline" aria-hidden="true" />
                    <div>
                      <h4>{{ t('migration.importPolicyTitle') }}</h4>
                      <p>{{ t('migration.importSummary') }}</p>
                      <details>
                        <summary>{{ t('migration.importDetails') }}</summary>
                        <p>{{ t('migration.importPolicy') }}</p>
                        <p>{{ t('migration.sizeLimitsValue') }}</p>
                      </details>
                    </div>
                  </section>
                  <section>
                    <i class="i-mdi-key-outline" aria-hidden="true" />
                    <div><h4>{{ t('migration.importKeys') }}</h4><p>{{ t('migration.importFiles') }}</p></div>
                  </section>
                  <section>
                    <i class="i-mdi-restart" aria-hidden="true" />
                    <div><h4>{{ t('migration.importMaintenance') }}</h4><p>{{ t('migration.importRuntime') }}</p></div>
                  </section>
                </template>
              </BackupWorkspace>
            </form>
          </template>
        </template>
      </div>
    </div>

    <footer v-if="active === 'import' && resultVisible" class="migration-footer">
      <PrimaryBtn v-if="requiresReview" :disabled="!reviewChecked" @click="acknowledgeReview">{{ t('migration.reviewed') }}</PrimaryBtn>
      <PrimaryBtn v-else @click="finishImport">{{ t('migration.complete') }}</PrimaryBtn>
    </footer>

    <dialog
      ref="exportDialog"
      v-error-toast="exportDialogOpen ? exportSendError || errorLabel(exportState.problem) : ''"
      class="migration-export-dialog"
      aria-labelledby="migration-export-dialog-title"
      @cancel="onExportDialogCancel"
      @close="onExportDialogClose"
    >
      <div class="migration-export-dialog__surface">
        <header class="migration-export-dialog__header">
          <span class="migration-export-dialog__badge" aria-hidden="true"><i class="i-mdi-shield-lock-outline" /></span>
          <div class="migration-export-dialog__heading">
            <h1 id="migration-export-dialog-title">{{ t('migration.exportDialogTitle') }}</h1>
            <p>{{ t('migration.exportDialogSubtitle') }}</p>
          </div>
          <button
            type="button"
            class="migration-export-dialog__close"
            :disabled="exportState.pending"
            :aria-label="t('migration.exportDialogClose')"
            @click="closeExportDialog"
          >
            <i class="i-mdi-close" aria-hidden="true" />
          </button>
        </header>

        <form class="migration-export-dialog__body" @submit.prevent="submitExportBackup">
          <dl class="migration-export-dialog__meta">
            <div><dt>{{ t('migration.currentSite') }}</dt><dd>{{ currentSite }}</dd></div>
            <div><dt>{{ t('migration.format') }}</dt><dd>{{ t('migration.formatValue') }}</dd></div>
          </dl>

          <div
            class="migration-export-dialog__banner"
            :class="{
              'is-sending': exportSendingCode,
              'is-sent': exportCodeSent && !exportSendError,
              'is-error': !!exportSendError,
            }"
            role="status"
            aria-live="polite"
          >
            <i
              :class="exportSendError ? 'i-mdi-alert-circle-outline' : exportCodeSent ? 'i-mdi-check-circle-outline' : 'i-mdi-email-fast-outline'"
              aria-hidden="true"
            />
            <div class="migration-export-dialog__banner-text">
              <p v-if="exportSendingCode">{{ t('migration.exportCodeSending') }}</p>
              <p v-else-if="exportSendError">{{ exportSendError }}</p>
              <p v-else>{{ t('migration.exportCodeSent') }}</p>
              <button
                v-if="exportSendError && !exportSendingCode"
                type="button"
                class="migration-export-dialog__retry"
                @click="dispatchExportCode"
              >
                {{ t('migration.exportRetrySend') }}
              </button>
            </div>
          </div>

          <div class="migration-export-dialog__field">
            <div class="migration-export-dialog__label-row">
              <label for="migration-export-code-input">{{ t('migration.exportCodeLabel') }}</label>
              <span class="migration-export-dialog__counter">{{ Math.min(8, exportCodeLength) }} / 8</span>
            </div>
            <p id="migration-export-code-hint" class="migration-export-dialog__hint">{{ t('migration.exportCodeHint') }}</p>
            <input
              id="migration-export-code-input"
              ref="exportCodeInput"
              type="text"
              class="migration-export-dialog__input"
              :value="exportCode"
              :placeholder="t('migration.exportCodePlaceholder')"
              :disabled="exportSendingCode || exportState.pending || !exportCodeSent"
              :aria-invalid="exportCodeError ? 'true' : undefined"
              aria-describedby="migration-export-code-hint migration-export-code-limit"
              autocomplete="one-time-code"
              spellcheck="false"
              maxlength="8"
              autofocus
              @input="onExportCodeInput"
              @blur="exportCodeTouched = true"
            />
            <p v-if="exportCodeError" class="migration-export-dialog__error" role="alert">{{ exportCodeError }}</p>
          </div>

          <p id="migration-export-code-limit" class="migration-export-dialog__limit">
            <i class="i-mdi-information-outline" aria-hidden="true" />
            <span>{{ t('tenantOperations.export.codeLimit') }}</span>
          </p>

          <footer class="migration-export-dialog__footer">
            <GhostBtn type="button" :disabled="exportState.pending" @click="closeExportDialog">{{ t('migration.cancel') }}</GhostBtn>
            <PrimaryBtn type="submit" :disabled="exportSubmitDisabled" :loading="exportState.pending">
              <i class="i-mdi-lock-check-outline" aria-hidden="true" />{{ t('migration.exportVerifySubmit') }}
            </PrimaryBtn>
          </footer>
        </form>
      </div>
    </dialog>

    <el-dialog :model-value="!!preparedImport" class="migration-dialog" :title="t(contextLocked ? 'migration.progressTitle' : 'migration.confirmTitle')" width="560px" append-to-body :close-on-click-modal="false" :close-on-press-escape="!contextLocked" :show-close="!contextLocked" :before-close="cancelImport">
      <template v-if="contextLocked">
        <div class="migration-progress-panel">
          <div class="migration-progress-header">
            <span id="migration-progress-label" class="migration-progress-title">{{ progressPhaseLabel }}</span>
            <span class="migration-progress-percent">{{ importProgress.percent }}%</span>
          </div>
          <progress
            class="migration-progress-bar"
            :value="importProgress.percent"
            max="100"
            aria-labelledby="migration-progress-label"
          />
          <p v-if="progressBytesLabel" class="migration-progress-bytes">{{ progressBytesLabel }}</p>
          <ol class="migration-progress-steps">
            <li v-for="step in progressSteps" :key="step.key" :class="`is-${step.state}`">
              <span class="migration-progress-step-dot" aria-hidden="true">
                <i v-if="step.state === 'done'" class="i-mdi-check" />
                <i v-else-if="step.state === 'active'" class="i-mdi-loading migration-spin" />
              </span>
              <span>{{ step.label }}</span>
            </li>
          </ol>
          <dl v-if="preparedImport" class="migration-details migration-progress-meta">
            <div><dt>{{ t('migration.fileName') }}</dt><dd class="migration-filename">{{ preparedImport.filename }}</dd></div>
            <div><dt>{{ t('migration.fileSize') }}</dt><dd>{{ size(preparedImport.size) }}</dd></div>
          </dl>
          <p class="migration-progress-warning">
            <i class="i-mdi-alert-outline" aria-hidden="true" />
            <span>{{ t('migration.progressWarning') }}</span>
          </p>
        </div>
      </template>
      <template v-else>
        <p>{{ t('migration.confirmHint') }}</p><dl v-if="preparedImport" class="migration-details"><div><dt>{{ t('migration.currentSite') }}</dt><dd>{{ currentSite }}</dd></div><div><dt>{{ t('migration.fileName') }}</dt><dd class="migration-filename">{{ preparedImport.filename }}</dd></div><div><dt>{{ t('migration.fileSize') }}</dt><dd>{{ size(preparedImport.size) }}</dd></div></dl><p>{{ t('migration.importPolicy') }}</p>
        <label class="migration-check"><input v-model="confirmChecked" type="checkbox" :disabled="contextLocked" /><span>{{ t('migration.confirmCheck') }}</span></label>
      </template>
      <template #footer><GhostBtn :disabled="contextLocked" @click="cancelImport">{{ t('migration.cancel') }}</GhostBtn><PrimaryBtn :disabled="!confirmChecked || contextLocked" :loading="contextLocked" @click="confirmImport">{{ t('migration.confirmImport') }}</PrimaryBtn></template>
    </el-dialog>
    <el-dialog :model-value="clearVisible" class="migration-dialog" :title="t('migration.clearTitle')" width="480px" append-to-body :close-on-click-modal="false" :before-close="cancelClear"><p>{{ t('migration.clearHint') }}</p><template #footer><GhostBtn @click="cancelClear">{{ t('migration.cancel') }}</GhostBtn><PrimaryBtn @click="clearBackup">{{ t('migration.clear') }}</PrimaryBtn></template></el-dialog>
    <el-dialog :model-value="leaveVisible" class="migration-dialog" :title="t('migration.leaveTitle')" width="500px" append-to-body :close-on-click-modal="false" :before-close="cancelLeave"><p v-if="unsavedExport">{{ t('migration.leaveExport') }}</p><p v-if="importDraft">{{ t('migration.leaveImport') }}</p><template #footer><GhostBtn @click="cancelLeave">{{ t('migration.keepPage') }}</GhostBtn><PrimaryBtn @click="acceptLeave">{{ t('migration.leave') }}</PrimaryBtn></template></el-dialog>
  </section>
</template>

<style scoped>
.migration-mobile-list { padding-inline: 0; margin-top: 16px; }
</style>
