<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import SettingsPanel from '../SettingsPanel.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import SecuritySecretInput from './SecuritySecretInput.vue'
import { copyCredentialText } from '@/utils/initialCredentials'
import {
  disableVaultEncryption,
  enableVaultEncryption,
  encryptPendingVaultFiles,
  fetchVaultStatus,
  generateStrongVaultMasterKey,
  rotateVaultPassword,
  sealVaultNow,
  validateVaultPasswordLocal,
  waitForVaultTransition,
  type VaultStatus,
} from '@/api/vaultSettings'

const { t } = useI18n()

const status = ref<VaultStatus | null>(null)
const loading = ref(false)
const loaded = ref(false)
const loadError = ref('')
const actionNotice = ref('')
const actionError = ref('')
const busy = ref(false)
const cliCopied = ref(false)

// Dialog states
const enableOpen = ref(false)
const disableOpen = ref(false)
const rotateOpen = ref(false)
const sealOpen = ref(false)
const recoveryOpen = ref(false)

const enableForm = reactive({ password: '', confirm: '' })
const disableForm = reactive({ currentSecret: '' })
const rotateForm = reactive({ currentSecret: '', newPassword: '', confirm: '' })
const dialogError = ref('')
const enableGeneratedKey = ref('')
const enableKeyCopied = ref(false)
const rotateGeneratedKey = ref('')
const rotateKeyCopied = ref(false)

// Recovery key & restart progress modal state
const recoveryKey = ref('')
const recoverySavedChecked = ref(false)
const recoveryCopied = ref(false)
const restarting = ref(false)
const restartDone = ref(false)
const restartTimeout = ref(false)
const restartMode = ref<'enable' | 'disable' | 'seal' | 'rotate'>('enable')

let disposed = false

const isEnabled = computed(() => Boolean(status.value?.enabled))
const canCloseRecovery = computed(() => {
  if (restarting.value) return false
  if (recoveryKey.value && !recoverySavedChecked.value) return false
  return true
})

async function refresh() {
  loading.value = true
  loadError.value = ''
  try {
    const res = await fetchVaultStatus()
    if (!disposed) {
      status.value = res
      loaded.value = true
    }
  } catch (err) {
    if (!disposed) loadError.value = err instanceof Error ? err.message : t('securitySettings.vault.loadFailed')
  } finally {
    if (!disposed) loading.value = false
  }
}

function openEnable() {
  enableForm.password = ''
  enableForm.confirm = ''
  enableGeneratedKey.value = ''
  enableKeyCopied.value = false
  dialogError.value = ''
  actionError.value = ''
  actionNotice.value = ''
  enableOpen.value = true
}

function clearEnableDraft() {
  enableForm.password = ''
  enableForm.confirm = ''
  enableGeneratedKey.value = ''
  enableKeyCopied.value = false
  dialogError.value = ''
}

function generateEnableMasterKey() {
  try {
    const key = generateStrongVaultMasterKey(48)
    enableGeneratedKey.value = key
    enableForm.password = key
    enableForm.confirm = key
    enableKeyCopied.value = false
    dialogError.value = ''
  } catch (err) {
    dialogError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  }
}

function handleEnableManualInput() {
  if (enableGeneratedKey.value && (enableForm.password !== enableGeneratedKey.value || enableForm.confirm !== enableGeneratedKey.value)) {
    enableGeneratedKey.value = ''
    enableKeyCopied.value = false
  }
}

function openDisable() {
  disableForm.currentSecret = ''
  dialogError.value = ''
  actionError.value = ''
  actionNotice.value = ''
  disableOpen.value = true
}

function openRotate() {
  rotateForm.currentSecret = ''
  rotateForm.newPassword = ''
  rotateForm.confirm = ''
  rotateGeneratedKey.value = ''
  rotateKeyCopied.value = false
  dialogError.value = ''
  actionError.value = ''
  actionNotice.value = ''
  rotateOpen.value = true
}

function clearRotateDraft() {
  rotateForm.currentSecret = ''
  rotateForm.newPassword = ''
  rotateForm.confirm = ''
  rotateGeneratedKey.value = ''
  rotateKeyCopied.value = false
  dialogError.value = ''
}

function generateRotateMasterKey() {
  try {
    const key = generateStrongVaultMasterKey(48)
    rotateGeneratedKey.value = key
    rotateForm.newPassword = key
    rotateForm.confirm = key
    rotateKeyCopied.value = false
    dialogError.value = ''
  } catch (err) {
    dialogError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  }
}

function handleRotateManualInput() {
  if (rotateGeneratedKey.value && (rotateForm.newPassword !== rotateGeneratedKey.value || rotateForm.confirm !== rotateGeneratedKey.value)) {
    rotateGeneratedKey.value = ''
    rotateKeyCopied.value = false
  }
}

async function submitEnable() {
  dialogError.value = ''
  const errKey = validateVaultPasswordLocal(enableForm.password)
  if (errKey) {
    dialogError.value = t(`securitySettings.vault.passwordRules.${errKey}`)
    return
  }
  if (enableForm.password !== enableForm.confirm) {
    dialogError.value = t('securitySettings.vault.passwordRules.mismatch')
    return
  }
  busy.value = true
  try {
    const pwd = enableForm.password
    const res = await enableVaultEncryption(pwd, status.value?.publicKey ?? null)
    enableForm.password = ''
    enableForm.confirm = ''
    enableGeneratedKey.value = ''
    enableKeyCopied.value = false
    enableOpen.value = false

    recoveryKey.value = res.recoveryKey
    recoverySavedChecked.value = false
    recoveryCopied.value = false
    restartMode.value = 'enable'
    restarting.value = true
    restartDone.value = false
    restartTimeout.value = false
    recoveryOpen.value = true

    const ready = await waitForVaultTransition({ expectEnabled: true })
    if (!disposed) {
      restarting.value = false
      restartDone.value = ready
      restartTimeout.value = !ready
      if (ready) {
        await refresh()
        actionNotice.value = t('securitySettings.vault.enableDone')
      }
    }
  } catch (err) {
    dialogError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  } finally {
    if (!disposed) busy.value = false
  }
}

async function submitDisable() {
  dialogError.value = ''
  if (!disableForm.currentSecret.trim()) {
    dialogError.value = t('securitySettings.vault.enterCurrentSecret')
    return
  }
  busy.value = true
  try {
    await disableVaultEncryption(disableForm.currentSecret, status.value?.publicKey ?? null)
    disableForm.currentSecret = ''
    disableOpen.value = false

    recoveryKey.value = ''
    recoverySavedChecked.value = true
    restartMode.value = 'disable'
    restarting.value = true
    restartDone.value = false
    restartTimeout.value = false
    recoveryOpen.value = true

    const ready = await waitForVaultTransition({ expectEnabled: false })
    if (!disposed) {
      restarting.value = false
      restartDone.value = ready
      restartTimeout.value = !ready
      if (ready) {
        await refresh()
        actionNotice.value = t('securitySettings.vault.disableDone')
      }
    }
  } catch (err) {
    dialogError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  } finally {
    if (!disposed) busy.value = false
  }
}

async function submitRotate() {
  dialogError.value = ''
  if (!rotateForm.currentSecret.trim()) {
    dialogError.value = t('securitySettings.vault.enterCurrentSecret')
    return
  }
  const errKey = validateVaultPasswordLocal(rotateForm.newPassword)
  if (errKey) {
    dialogError.value = t(`securitySettings.vault.passwordRules.${errKey}`)
    return
  }
  if (rotateForm.newPassword !== rotateForm.confirm) {
    dialogError.value = t('securitySettings.vault.passwordRules.mismatch')
    return
  }
  busy.value = true
  try {
    const res = await rotateVaultPassword(
      rotateForm.currentSecret,
      rotateForm.newPassword,
      status.value?.publicKey ?? null,
    )
    rotateForm.currentSecret = ''
    rotateForm.newPassword = ''
    rotateForm.confirm = ''
    rotateGeneratedKey.value = ''
    rotateKeyCopied.value = false
    rotateOpen.value = false

    recoveryKey.value = res.recoveryKey
    recoverySavedChecked.value = false
    recoveryCopied.value = false
    restartMode.value = 'rotate'
    restarting.value = false
    restartDone.value = true
    restartTimeout.value = false
    recoveryOpen.value = true
    actionNotice.value = t('securitySettings.vault.rotateDone')
    await refresh()
  } catch (err) {
    dialogError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  } finally {
    if (!disposed) busy.value = false
  }
}

async function submitSeal() {
  busy.value = true
  actionError.value = ''
  try {
    await sealVaultNow()
    sealOpen.value = false
    recoveryKey.value = ''
    recoverySavedChecked.value = true
    restartMode.value = 'seal'
    restarting.value = true
    restartDone.value = false
    restartTimeout.value = false
    recoveryOpen.value = true

    const sealed = await waitForVaultTransition({ expectSealed: true, maxAttempts: 40 })
    if (!disposed) {
      restarting.value = false
      if (sealed) {
        window.location.replace('/vault-unlock')
      } else {
        restartTimeout.value = true
      }
    }
  } catch (err) {
    actionError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
    sealOpen.value = false
  } finally {
    if (!disposed) busy.value = false
  }
}

async function handleEncryptPending() {
  busy.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    const res = await encryptPendingVaultFiles()
    actionNotice.value = res.message
    await refresh()
  } catch (err) {
    actionError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
  } finally {
    if (!disposed) busy.value = false
  }
}

async function copyText(text: string, flag: 'cli' | 'recovery' | 'enableKey' | 'rotateKey') {
  const ok = await copyCredentialText(text)
  if (!ok) return
  if (flag === 'cli') {
    cliCopied.value = true
    window.setTimeout(() => { if (!disposed) cliCopied.value = false }, 2000)
  } else if (flag === 'recovery') {
    recoveryCopied.value = true
    window.setTimeout(() => { if (!disposed) recoveryCopied.value = false }, 2000)
  } else if (flag === 'enableKey') {
    enableKeyCopied.value = true
    window.setTimeout(() => { if (!disposed) enableKeyCopied.value = false }, 2500)
  } else {
    rotateKeyCopied.value = true
    window.setTimeout(() => { if (!disposed) rotateKeyCopied.value = false }, 2500)
  }
}

function downloadRecoveryKey() {
  if (!recoveryKey.value) return
  const content = [
    'OCI-START Data Vault Recovery Key',
    '==================================',
    `Generated At: ${new Date().toISOString()}`,
    `Recovery Key: ${recoveryKey.value}`,
    '',
    'Keep this file offline in a secure password manager.',
    'Do NOT store this file on the same server as ./data/.',
  ].join('\n')
  const blob = new Blob([content], { type: 'text/plain;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `oci-start-vault-recovery-${new Date().toISOString().slice(0, 10)}.txt`
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  URL.revokeObjectURL(url)
}

function closeRecoveryModal() {
  if (!canCloseRecovery.value) return
  recoveryKey.value = ''
  recoveryOpen.value = false
}

onMounted(() => {
  void refresh()
})

onBeforeUnmount(() => {
  disposed = true
  clearEnableDraft()
  disableForm.currentSecret = ''
  clearRotateDraft()
  recoveryKey.value = ''
})

defineExpose({ refresh, isEnabled, loaded })
</script>

<template>
  <div class="vault-panel">
    <div v-if="actionNotice" class="settings-notice" role="status">
      <p>{{ actionNotice }}</p>
      <GhostBtn @click="actionNotice = ''">{{ t('securitySettings.dismiss') }}</GhostBtn>
    </div>
    <PageErrorNotice v-if="loadError">{{ loadError }}</PageErrorNotice>
    <PageErrorNotice v-if="actionError">{{ actionError }}</PageErrorNotice>

    <div class="settings-cards">
      <SettingsPanel :title="t('securitySettings.vault.switchHeading')" icon="i-mdi-lock-outline">
        <template #status>
          <span class="security-state" :class="{ 'is-active': loaded && isEnabled }">
            {{ loaded ? t(`securitySettings.vault.${isEnabled ? 'stateEnabled' : 'stateDisabled'}`) : '—' }}
          </span>
        </template>
        <span v-if="status?.envAutoUnlocked" class="vault-env-badge">
          {{ t('securitySettings.vault.envAutoTag') }}
        </span>
        <p class="settings-help">{{ t('securitySettings.vault.summary') }}</p>

        <div class="vault-metrics">
          <div class="vault-metric">
            <span class="vault-metric-label">{{ t('securitySettings.vault.metricDb') }}</span>
            <strong class="vault-metric-value" :class="{ 'is-ok': status?.h2Encrypted }">
              {{ status?.h2Encrypted ? t('securitySettings.vault.encrypted') : t('securitySettings.vault.plaintext') }}
            </strong>
          </div>
          <div class="vault-metric">
            <span class="vault-metric-label">{{ t('securitySettings.vault.metricKeyLocation') }}</span>
            <strong class="vault-metric-value">
              {{ isEnabled ? t('securitySettings.vault.ramOnly') : '—' }}
            </strong>
          </div>
          <div class="vault-metric">
            <span class="vault-metric-label">{{ t('securitySettings.vault.metricEncryptedFiles') }}</span>
            <strong class="vault-metric-value vault-num">{{ status?.encryptedFiles ?? 0 }}</strong>
          </div>
          <div class="vault-metric">
            <span class="vault-metric-label">{{ t('securitySettings.vault.metricPlainFiles') }}</span>
            <strong class="vault-metric-value vault-num">{{ status?.plaintextFiles ?? 0 }}</strong>
          </div>
        </div>

        <div v-if="isEnabled && (status?.plaintextFiles ?? 0) > 0" class="vault-pending-bar">
          <span>{{ t('securitySettings.vault.pendingHint', { count: status?.plaintextFiles ?? 0 }) }}</span>
          <GhostBtn :loading="busy" @click="handleEncryptPending">
            <i class="i-mdi-shield-sync-outline" aria-hidden="true" />
            {{ t('securitySettings.vault.encryptPendingBtn') }}
          </GhostBtn>
        </div>
        <template #footer>
          <PrimaryBtn v-if="!isEnabled" :disabled="loading || busy" @click="openEnable">
            <i class="i-mdi-lock-plus-outline" aria-hidden="true" />
            {{ t('securitySettings.vault.enableBtn') }}
          </PrimaryBtn>
          <template v-else>
            <GhostBtn :disabled="loading || busy" @click="openRotate">
              <i class="i-mdi-key-change" aria-hidden="true" />
              {{ t('securitySettings.vault.rotateBtn') }}
            </GhostBtn>
            <GhostBtn :disabled="loading || busy" @click="sealOpen = true">
              <i class="i-mdi-lock-outline" aria-hidden="true" />
              {{ t('securitySettings.vault.sealBtn') }}
            </GhostBtn>
            <GhostBtn danger :disabled="loading || busy" @click="openDisable">
              <i class="i-mdi-lock-open-variant-outline" aria-hidden="true" />
              {{ t('securitySettings.vault.disableBtn') }}
            </GhostBtn>
          </template>
        </template>
      </SettingsPanel>

      <SettingsPanel :title="t('securitySettings.vault.guideTitle')" icon="i-mdi-book-open-outline">
        <div class="settings-field">
          <label for="vault-cli-cmd">{{ t('securitySettings.vault.cliTitle') }}</label>
          <div class="settings-input-action">
            <input
              id="vault-cli-cmd"
              :value="status?.cliCatCommand || 'java -jar oci-server.jar --vault-cat <file>'"
              type="text"
              readonly
              class="vault-mono-input"
            />
            <GhostBtn @click="copyText(status?.cliCatCommand || 'java -jar oci-server.jar --vault-cat <file>', 'cli')">
              <i :class="cliCopied ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
              {{ cliCopied ? t('securitySettings.copied') : t('securitySettings.vault.copyCmd') }}
            </GhostBtn>
          </div>
          <small>{{ t('securitySettings.vault.cliHint') }}</small>
        </div>

        <div class="settings-divider" />

        <ul class="vault-notes">
          <li>{{ t('securitySettings.vault.noteRam') }}</li>
          <li>{{ t('securitySettings.vault.noteScope') }}</li>
          <li>{{ t('securitySettings.vault.noteRestart') }}</li>
          <li>{{ t('securitySettings.vault.noteEnv') }}</li>
        </ul>
      </SettingsPanel>
    </div>

    <!-- Dialog 1: Enable Encryption -->
    <el-dialog
      v-model="enableOpen"
      class="security-confirm-dialog"
      :title="t('securitySettings.vault.enableDialogTitle')"
      width="540px"
      append-to-body
      :close-on-click-modal="false"
      @close="clearEnableDraft"
    >
      <div class="vault-dialog-body">
        <p class="vault-dialog-hint">{{ t('securitySettings.vault.enableDialogHint') }}</p>

        <div class="vault-gen-bar">
          <GhostBtn v-if="!enableGeneratedKey" :disabled="busy" @click="generateEnableMasterKey">
            <i class="i-mdi-auto-fix" aria-hidden="true" />
            {{ t('securitySettings.vault.generateKeyBtn') }}
          </GhostBtn>
        </div>

        <div v-if="enableGeneratedKey" class="vault-gen-card">
          <div class="vault-gen-head">
            <span class="vault-gen-title">
              <i class="i-mdi-key-variant" aria-hidden="true" />
              {{ t('securitySettings.vault.generatedKeyTitle') }}
            </span>
            <div class="vault-gen-actions">
              <GhostBtn :disabled="busy" @click="generateEnableMasterKey">
                <i class="i-mdi-refresh" aria-hidden="true" />
                {{ t('securitySettings.vault.regenerateKeyBtn') }}
              </GhostBtn>
              <PrimaryBtn :disabled="busy" @click="copyText(enableGeneratedKey, 'enableKey')">
                <i :class="enableKeyCopied ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
                {{ enableKeyCopied ? t('securitySettings.copied') : t('securitySettings.vault.copyMasterKeyBtn') }}
              </PrimaryBtn>
            </div>
          </div>
          <div class="vault-gen-code">
            <code>{{ enableGeneratedKey }}</code>
          </div>
          <p class="vault-gen-warn">
            <i class="i-mdi-alert-outline" aria-hidden="true" />
            <span>{{ t('securitySettings.vault.generatedOnceWarn') }}</span>
          </p>
        </div>

        <SecuritySecretInput
          id="vault-enable-pwd"
          v-model="enableForm.password"
          :label="t('securitySettings.vault.masterPassword')"
          :disabled="busy"
          autocomplete="new-password"
          @update:model-value="handleEnableManualInput"
        />
        <SecuritySecretInput
          id="vault-enable-confirm"
          v-model="enableForm.confirm"
          :label="t('securitySettings.vault.confirmMasterPassword')"
          :disabled="busy"
          autocomplete="new-password"
          @update:model-value="handleEnableManualInput"
        />
        <small class="vault-rule-hint">{{ t('securitySettings.vault.passwordRuleSummary') }}</small>
        <p v-if="dialogError" class="settings-inline-error" role="alert">{{ dialogError }}</p>
      </div>
      <template #footer>
        <GhostBtn :disabled="busy" @click="enableOpen = false">{{ t('securitySettings.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="busy" @click="submitEnable">{{ t('securitySettings.vault.confirmEnableBtn') }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 2: Disable Encryption -->
    <el-dialog
      v-model="disableOpen"
      class="security-confirm-dialog"
      :title="t('securitySettings.vault.disableDialogTitle')"
      width="500px"
      append-to-body
      :close-on-click-modal="false"
    >
      <div class="vault-dialog-body">
        <p class="vault-dialog-hint">{{ t('securitySettings.vault.disableDialogHint') }}</p>
        <SecuritySecretInput
          id="vault-disable-secret"
          v-model="disableForm.currentSecret"
          :label="t('securitySettings.vault.currentSecretLabel')"
          :disabled="busy"
          autocomplete="off"
        />
        <p v-if="dialogError" class="settings-inline-error" role="alert">{{ dialogError }}</p>
      </div>
      <template #footer>
        <GhostBtn :disabled="busy" @click="disableOpen = false">{{ t('securitySettings.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="busy" @click="submitDisable">{{ t('securitySettings.vault.confirmDisableBtn') }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 3: Rotate Master Password -->
    <el-dialog
      v-model="rotateOpen"
      class="security-confirm-dialog"
      :title="t('securitySettings.vault.rotateDialogTitle')"
      width="540px"
      append-to-body
      :close-on-click-modal="false"
      @close="clearRotateDraft"
    >
      <div class="vault-dialog-body">
        <p class="vault-dialog-hint">{{ t('securitySettings.vault.rotateDialogHint') }}</p>
        <SecuritySecretInput
          id="vault-rotate-old"
          v-model="rotateForm.currentSecret"
          :label="t('securitySettings.vault.currentSecretLabel')"
          :disabled="busy"
          autocomplete="off"
        />

        <div class="vault-gen-bar">
          <GhostBtn v-if="!rotateGeneratedKey" :disabled="busy" @click="generateRotateMasterKey">
            <i class="i-mdi-auto-fix" aria-hidden="true" />
            {{ t('securitySettings.vault.generateKeyBtn') }}
          </GhostBtn>
        </div>

        <div v-if="rotateGeneratedKey" class="vault-gen-card">
          <div class="vault-gen-head">
            <span class="vault-gen-title">
              <i class="i-mdi-key-variant" aria-hidden="true" />
              {{ t('securitySettings.vault.generatedKeyTitle') }}
            </span>
            <div class="vault-gen-actions">
              <GhostBtn :disabled="busy" @click="generateRotateMasterKey">
                <i class="i-mdi-refresh" aria-hidden="true" />
                {{ t('securitySettings.vault.regenerateKeyBtn') }}
              </GhostBtn>
              <PrimaryBtn :disabled="busy" @click="copyText(rotateGeneratedKey, 'rotateKey')">
                <i :class="rotateKeyCopied ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
                {{ rotateKeyCopied ? t('securitySettings.copied') : t('securitySettings.vault.copyMasterKeyBtn') }}
              </PrimaryBtn>
            </div>
          </div>
          <div class="vault-gen-code">
            <code>{{ rotateGeneratedKey }}</code>
          </div>
          <p class="vault-gen-warn">
            <i class="i-mdi-alert-outline" aria-hidden="true" />
            <span>{{ t('securitySettings.vault.generatedOnceWarn') }}</span>
          </p>
        </div>

        <SecuritySecretInput
          id="vault-rotate-new"
          v-model="rotateForm.newPassword"
          :label="t('securitySettings.vault.newMasterPassword')"
          :disabled="busy"
          autocomplete="new-password"
          @update:model-value="handleRotateManualInput"
        />
        <SecuritySecretInput
          id="vault-rotate-confirm"
          v-model="rotateForm.confirm"
          :label="t('securitySettings.vault.confirmMasterPassword')"
          :disabled="busy"
          autocomplete="new-password"
          @update:model-value="handleRotateManualInput"
        />
        <small class="vault-rule-hint">{{ t('securitySettings.vault.passwordRuleSummary') }}</small>
        <p v-if="dialogError" class="settings-inline-error" role="alert">{{ dialogError }}</p>
      </div>
      <template #footer>
        <GhostBtn :disabled="busy" @click="rotateOpen = false">{{ t('securitySettings.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="busy" @click="submitRotate">{{ t('securitySettings.vault.confirmRotateBtn') }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 4: Confirm Manual Seal -->
    <el-dialog
      v-model="sealOpen"
      class="security-confirm-dialog"
      :title="t('securitySettings.vault.sealDialogTitle')"
      width="460px"
      append-to-body
      :close-on-click-modal="false"
    >
      <p class="vault-dialog-hint">{{ t('securitySettings.vault.sealDialogHint') }}</p>
      <template #footer>
        <GhostBtn :disabled="busy" @click="sealOpen = false">{{ t('securitySettings.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="busy" @click="submitSeal">{{ t('securitySettings.vault.confirmSealBtn') }}</PrimaryBtn>
      </template>
    </el-dialog>

    <!-- Dialog 5: One-Time Recovery Key & Reload Progress -->
    <el-dialog
      :model-value="recoveryOpen"
      class="security-confirm-dialog"
      :title="recoveryKey ? t('securitySettings.vault.recoveryTitle') : t('securitySettings.vault.transitionTitle')"
      width="540px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="false"
      :show-close="false"
    >
      <div class="vault-dialog-body">
        <template v-if="recoveryKey">
          <p class="vault-dialog-warn">{{ t('securitySettings.vault.recoveryWarn') }}</p>
          <div class="vault-recovery-box">
            <code>{{ recoveryKey }}</code>
          </div>
          <div class="vault-recovery-actions">
            <GhostBtn @click="copyText(recoveryKey, 'recovery')">
              <i :class="recoveryCopied ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
              {{ recoveryCopied ? t('securitySettings.copied') : t('securitySettings.vault.copyRecovery') }}
            </GhostBtn>
            <GhostBtn @click="downloadRecoveryKey">
              <i class="i-mdi-download-outline" aria-hidden="true" />
              {{ t('securitySettings.vault.downloadRecovery') }}
            </GhostBtn>
          </div>
          <label class="vault-confirm-check">
            <input v-model="recoverySavedChecked" type="checkbox" />
            <span>{{ t('securitySettings.vault.recoveryAck') }}</span>
          </label>
        </template>

        <div v-if="restarting" class="vault-progress-pill is-running" role="status">
          <i class="i-mdi-loading vault-spin" aria-hidden="true" />
          <span>{{ t(`securitySettings.vault.restarting.${restartMode}`) }}</span>
        </div>
        <div v-else-if="restartDone" class="vault-progress-pill is-ok" role="status">
          <i class="i-mdi-check-circle-outline" aria-hidden="true" />
          <span>{{ t(`securitySettings.vault.done.${restartMode}`) }}</span>
        </div>
        <div v-else-if="restartTimeout" class="vault-progress-pill is-warn" role="alert">
          <i class="i-mdi-alert-outline" aria-hidden="true" />
          <span>{{ t('securitySettings.vault.restartTimeout') }}</span>
        </div>
      </div>
      <template #footer>
        <PrimaryBtn :disabled="!canCloseRecovery" @click="closeRecoveryModal">
          {{ t('securitySettings.vault.finishBtn') }}
        </PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.vault-panel {
  display: flex;
  flex-direction: column;
  gap: var(--panel-gap);
  min-width: 0;
}
.vault-env-badge {
  display: inline-flex;
  align-items: center;
  align-self: flex-start;
  padding: 2px 9px;
  border-radius: var(--r-pill, 999px);
  border: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--brand);
  font-size: var(--font-size-caption, 12px);
  font-weight: 600;
}
.vault-metrics {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  border-block: 1px solid var(--border);
}
.vault-metric {
  padding: 12px 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}
.vault-metric:nth-child(-n+2) { border-bottom: 1px solid var(--border); }
.vault-metric:nth-child(even) { padding-left: var(--panel-pad); }
.vault-metric-label {
  font-size: var(--font-size-caption, 12px);
  color: var(--text-muted);
}
.vault-metric-value {
  font-size: var(--font-size-body, 14px);
  font-weight: 600;
  color: var(--text-primary);
  overflow-wrap: anywhere;
}
.vault-metric-value.is-ok {
  color: var(--status-ok);
}
.vault-num {
  font-family: var(--mono);
  font-variant-numeric: tabular-nums;
}
.vault-pending-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  border: 1px solid var(--status-warn);
  background: var(--status-warn-bg);
  font-size: var(--font-size-secondary, 13px);
  color: var(--text-primary);
}
.vault-mono-input {
  font-family: var(--mono) !important;
  font-size: var(--font-size-caption, 12px) !important;
}
.vault-notes {
  margin: 0;
  padding-left: 18px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  font-size: var(--font-size-secondary, 13px);
  line-height: 1.6;
  color: var(--text-secondary);
}
.vault-dialog-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
}
.vault-dialog-hint {
  margin: 0 !important;
  font-size: var(--font-size-secondary, 13px);
  line-height: 1.6;
  color: var(--text-secondary);
}
.vault-dialog-warn {
  margin: 0 !important;
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  border: 1px solid var(--status-danger);
  background: var(--status-danger-bg);
  font-size: var(--font-size-secondary, 13px);
  line-height: 1.55;
  color: var(--text-primary);
}
.vault-rule-hint {
  font-size: var(--font-size-caption, 12px);
  color: var(--text-muted);
}
.vault-gen-bar {
  display: flex;
  align-items: center;
  justify-content: flex-start;
}
.vault-gen-bar:empty {
  display: none;
}
.vault-gen-card {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border-radius: var(--r-sm, 8px);
  border: 1px solid color-mix(in srgb, var(--brand) 40%, var(--border));
  background: var(--bg-card-subtle);
}
.vault-gen-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  flex-wrap: wrap;
}
.vault-gen-title {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: var(--font-size-caption, 12px);
  font-weight: 700;
  color: var(--brand);
}
.vault-gen-title > i {
  width: 15px;
  height: 15px;
  font-size: 15px;
}
.vault-gen-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.vault-gen-code {
  padding: 10px 12px;
  border-radius: 6px;
  border: 1px dashed var(--border-strong);
  background: var(--bg-card);
  word-break: break-all;
  user-select: all;
}
.vault-gen-code code {
  font-family: var(--mono);
  font-size: 13px;
  font-weight: 700;
  line-height: 1.55;
  color: var(--text-primary);
}
.vault-gen-warn {
  margin: 0 !important;
  display: flex;
  align-items: flex-start;
  gap: 6px;
  padding: 8px 10px;
  border-radius: 6px;
  border: 1px solid rgba(220, 38, 38, 0.35);
  background: rgba(220, 38, 38, 0.08);
  font-size: var(--font-size-caption, 12px);
  font-weight: 600;
  line-height: 1.5;
  color: #dc2626;
}
.vault-gen-warn > i {
  width: 16px;
  height: 16px;
  font-size: 16px;
  flex: none;
  margin-top: 1px;
}
.vault-recovery-box {
  padding: 14px 16px;
  border-radius: var(--r-sm, 8px);
  border: 1px dashed var(--border-strong);
  background: var(--bg-card-subtle);
  text-align: center;
  word-break: break-all;
}
.vault-recovery-box code {
  font-family: var(--mono);
  font-size: 15px;
  font-weight: 700;
  letter-spacing: 0.4px;
  color: var(--text-primary);
}
.vault-recovery-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.vault-confirm-check {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: var(--font-size-secondary, 13px);
  font-weight: 600;
  color: var(--text-primary);
  cursor: pointer;
}
.vault-progress-pill {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  font-size: var(--font-size-secondary, 13px);
  border: 1px solid var(--border);
}
.vault-progress-pill.is-running {
  background: var(--brand-subtle);
  border-color: var(--brand);
  color: var(--text-primary);
}
.vault-progress-pill.is-ok {
  background: var(--status-ok-bg);
  border-color: var(--status-ok);
  color: var(--status-ok);
}
.vault-progress-pill.is-warn {
  background: var(--status-warn-bg);
  border-color: var(--status-warn);
  color: var(--status-warn);
}
.vault-spin {
  animation: vault-rot 0.9s linear infinite;
}
@keyframes vault-rot {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
@media (max-width: 560px) {
  .vault-metrics {
    grid-template-columns: 1fr;
  }
}
</style>
