<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import { copyCredentialText } from '@/utils/initialCredentials'
import {
  fetchIpWhitelistStatus,
  isValidIpLiteral,
  saveIpWhitelistConfig,
  testIpWhitelistMatch,
  validateCidrInput,
  type IpWhitelistEntry,
  type IpWhitelistMatchResult,
  type IpWhitelistStatus,
} from '@/api/ipWhitelistSettings'

const emit = defineEmits<{
  (e: 'saved', status: IpWhitelistStatus): void
}>()

const { t, locale } = useI18n()

const status = ref<IpWhitelistStatus | null>(null)
const loading = ref(false)
const loaded = ref(false)
const saving = ref(false)
const loadError = ref('')
const actionNotice = ref('')
const actionError = ref('')
const confirmOpen = ref(false)
const emergencyCopied = ref(false)

const draft = reactive({
  enabled: false,
  allowLoopback: false,
  entries: [] as IpWhitelistEntry[],
})
const savedBaseline = ref('')

// Add rule form state
const newCidr = ref('')
const newRemark = ref('')
const addError = ref('')
const cidrInputRef = ref<HTMLInputElement | null>(null)

// Dry-run IP tester state
const testIp = ref('')
const testing = ref(false)
const testError = ref('')
const testResult = ref<IpWhitelistMatchResult | null>(null)
const testInputRef = ref<HTMLInputElement | null>(null)

let disposed = false
let readController: AbortController | undefined

const isEnabled = computed(() => Boolean(status.value?.enabled))
const isEffectiveEnabled = computed(() => Boolean(status.value?.effectiveEnabled))
const maxEntries = computed(() => status.value?.maxEntries || 200)
const emergencyCmd = 'OCI_IP_WHITELIST_DISABLED=true'

function serializeDraft(): string {
  return JSON.stringify({
    enabled: draft.enabled,
    allowLoopback: draft.allowLoopback,
    entries: draft.entries.map(e => ({ cidr: e.cidr.trim(), remark: (e.remark || '').trim() })),
  })
}

const isDirty = computed(() => loaded.value && serializeDraft() !== savedBaseline.value)

const currentIpValid = computed(() => isValidIpLiteral(status.value?.currentClientIp || ''))

const currentIpInEntries = computed(() => {
  const cur = (status.value?.currentClientIp || '').trim().toLowerCase()
  if (!cur) return false
  return draft.entries.some(entry => entry.cidr.trim().toLowerCase() === cur)
})

const draftLikelyAllowsCurrentIp = computed(() => {
  const cur = (status.value?.currentClientIp || '').trim()
  if (!cur || !currentIpValid.value) return false
  if (currentIpInEntries.value) return true
  if (draft.allowLoopback && status.value?.currentIsLoopback) return true
  // Also allow if server already confirmed current IP matches an unchanged rule
  if (status.value?.currentMatchedCidr && draft.entries.some(e => e.cidr === status.value?.currentMatchedCidr)) {
    return true
  }
  return false
})

const needsSelfIpWarning = computed(() => {
  if (!draft.enabled || status.value?.emergencyBypass) return false
  if (draft.entries.length === 0) return true
  return !draftLikelyAllowsCurrentIp.value && !draft.entries.some(e => e.cidr.includes('/'))
})

const tableLabelVars = computed(() => ({
  '--label-remark': JSON.stringify(t('securitySettings.ipWhitelist.colRemark')),
  '--label-added': JSON.stringify(t('securitySettings.ipWhitelist.colAdded')),
  '--label-actions': JSON.stringify(t('securitySettings.ipWhitelist.colActions')),
}))

function applyStatusToDraft(next: IpWhitelistStatus) {
  status.value = next
  draft.enabled = Boolean(next.enabled)
  draft.allowLoopback = Boolean(next.allowLoopback)
  draft.entries = (next.entries || []).map(item => ({
    id: item.id,
    cidr: item.cidr,
    remark: item.remark || '',
    createdAt: item.createdAt,
  }))
  savedBaseline.value = serializeDraft()
  addError.value = ''
  testResult.value = null
  testError.value = ''
}

function discardDraft() {
  if (status.value) {
    applyStatusToDraft(status.value)
    actionError.value = ''
  }
}

async function refresh() {
  readController?.abort()
  const controller = new AbortController()
  readController = controller
  loading.value = true
  loadError.value = ''
  try {
    const res = await fetchIpWhitelistStatus(controller.signal)
    if (!disposed && readController === controller) {
      applyStatusToDraft(res)
      loaded.value = true
    }
  } catch (err) {
    if (!disposed && readController === controller && !(err instanceof DOMException && err.name === 'AbortError')) {
      loadError.value = err instanceof Error ? err.message : t('securitySettings.ipWhitelist.loadFailed')
    }
  } finally {
    if (!disposed && readController === controller) {
      readController = undefined
      loading.value = false
    }
  }
}

function addEntryInternal(cidrRaw: string, remarkRaw: string): boolean {
  addError.value = ''
  actionError.value = ''
  const cidr = cidrRaw.trim()
  const errKey = validateCidrInput(cidr)
  if (errKey) {
    addError.value = t(`securitySettings.ipWhitelist.validation.${errKey}`)
    cidrInputRef.value?.focus()
    return false
  }
  if (draft.entries.length >= maxEntries.value) {
    addError.value = t('securitySettings.ipWhitelist.validation.maxEntries', { max: maxEntries.value })
    cidrInputRef.value?.focus()
    return false
  }
  const lowered = cidr.toLowerCase()
  if (draft.entries.some(item => item.cidr.trim().toLowerCase() === lowered)) {
    addError.value = t('securitySettings.ipWhitelist.validation.duplicate')
    cidrInputRef.value?.focus()
    return false
  }
  draft.entries.push({
    cidr,
    remark: remarkRaw.trim().slice(0, 64),
    createdAt: new Date().toISOString(),
  })
  testResult.value = null
  return true
}

function handleAddRule() {
  if (addEntryInternal(newCidr.value, newRemark.value)) {
    newCidr.value = ''
    newRemark.value = ''
  }
}

function handleAddCurrentIp() {
  const cur = (status.value?.currentClientIp || '').trim()
  if (!currentIpValid.value) {
    actionError.value = t('securitySettings.ipWhitelist.validation.unknownCurrentIp')
    return
  }
  if (currentIpInEntries.value) {
    actionNotice.value = t('securitySettings.ipWhitelist.currentIpAlreadyAdded', { ip: cur })
    return
  }
  if (addEntryInternal(cur, t('securitySettings.ipWhitelist.currentIpDefaultRemark'))) {
    actionNotice.value = t('securitySettings.ipWhitelist.currentIpAddedDraft', { ip: cur })
  }
}

function removeEntry(index: number) {
  draft.entries.splice(index, 1)
  actionError.value = ''
  testResult.value = null
}

function openConfirmSave() {
  actionError.value = ''
  actionNotice.value = ''
  if (draft.enabled && draft.entries.length === 0) {
    actionError.value = t('securitySettings.ipWhitelist.validation.emptyWhenEnabled')
    cidrInputRef.value?.focus()
    return
  }
  confirmOpen.value = true
}

async function submitSave() {
  saving.value = true
  actionError.value = ''
  actionNotice.value = ''
  try {
    const saved = await saveIpWhitelistConfig({
      enabled: draft.enabled,
      allowLoopback: draft.allowLoopback,
      entries: draft.entries.map(item => ({
        id: item.id,
        cidr: item.cidr.trim(),
        remark: (item.remark || '').trim(),
        createdAt: item.createdAt,
      })),
    })
    if (!disposed) {
      confirmOpen.value = false
      applyStatusToDraft(saved)
      actionNotice.value = saved.enabled
        ? t('securitySettings.ipWhitelist.savedEnabled', { count: saved.ruleCount })
        : t('securitySettings.ipWhitelist.savedDisabled')
      emit('saved', saved)
    }
  } catch (err) {
    if (!disposed) {
      confirmOpen.value = false
      actionError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
    }
  } finally {
    if (!disposed) saving.value = false
  }
}

async function handleTestIp() {
  testError.value = ''
  testResult.value = null
  const candidate = testIp.value.trim()
  if (!candidate) {
    testError.value = t('securitySettings.ipWhitelist.validation.testEmpty')
    testInputRef.value?.focus()
    return
  }
  if (!isValidIpLiteral(candidate)) {
    testError.value = t('securitySettings.ipWhitelist.validation.testInvalid')
    testInputRef.value?.focus()
    return
  }
  testing.value = true
  try {
    const res = await testIpWhitelistMatch({
      ip: candidate,
      allowLoopback: draft.allowLoopback,
      entries: draft.entries.map(item => ({
        id: item.id,
        cidr: item.cidr.trim(),
        remark: (item.remark || '').trim(),
      })),
    })
    if (!disposed) {
      testResult.value = res
    }
  } catch (err) {
    if (!disposed) {
      testError.value = err instanceof Error ? err.message : t('securitySettings.errors.requestFailed')
    }
  } finally {
    if (!disposed) testing.value = false
  }
}

async function copyEmergencyCmd() {
  const ok = await copyCredentialText(emergencyCmd)
  if (!ok) return
  emergencyCopied.value = true
  window.setTimeout(() => {
    if (!disposed) emergencyCopied.value = false
  }, 2000)
}

function formatTime(iso?: string | null): string {
  if (!iso) return '—'
  const date = new Date(iso)
  if (Number.isNaN(date.getTime())) return '—'
  return new Intl.DateTimeFormat(locale.value, {
    year: 'numeric',
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  }).format(date)
}

onMounted(() => {
  void refresh()
})

onBeforeUnmount(() => {
  disposed = true
  readController?.abort()
})

defineExpose({
  refresh,
  isEnabled,
  isEffectiveEnabled,
  loaded,
  isDirty,
  discardDraft,
})
</script>

<template>
  <div class="ipwl-panel">
    <div v-if="status?.emergencyBypass" class="security-notice is-warning" role="alert">
      <p>{{ t('securitySettings.ipWhitelist.bypassNotice') }}</p>
    </div>
    <div v-if="actionNotice" class="security-notice" role="status">
      <p>{{ actionNotice }}</p>
      <GhostBtn @click="actionNotice = ''">{{ t('securitySettings.dismiss') }}</GhostBtn>
    </div>
    <PageErrorNotice v-if="loadError">{{ loadError }}</PageErrorNotice>
    <PageErrorNotice v-if="actionError">{{ actionError }}</PageErrorNotice>

    <div class="security-cards">
      <!-- Card 1: Protection Switch, Loopback Policy & Current IP -->
      <div class="security-card">
        <div class="security-material-heading">
          <h3>{{ t('securitySettings.ipWhitelist.switchHeading') }}</h3>
          <div class="ipwl-badges">
            <span v-if="status?.serverPort" class="ipwl-port-badge">
              :{{ status.serverPort }}
            </span>
            <span class="ipwl-mode-badge">
              <i class="i-mdi-incognito" aria-hidden="true" />
              {{ t('securitySettings.ipWhitelist.stealthBadge') }}
            </span>
          </div>
        </div>

        <p class="security-help">{{ t('securitySettings.ipWhitelist.summary') }}</p>

        <div class="ipwl-switches">
          <div class="ipwl-switch-row">
            <div class="ipwl-switch-text">
              <label for="ipwl-enable-switch">{{ t('securitySettings.ipWhitelist.enableLabel') }}</label>
              <small>{{ t('securitySettings.ipWhitelist.enableHint') }}</small>
            </div>
            <label class="security-toggle">
              <span>{{ draft.enabled ? t('securitySettings.enabled') : t('securitySettings.disabled') }}</span>
              <input
                id="ipwl-enable-switch"
                v-model="draft.enabled"
                type="checkbox"
                role="switch"
                :aria-label="t('securitySettings.ipWhitelist.enableLabel')"
                :disabled="loading || saving"
              />
              <span class="security-switch" aria-hidden="true" />
            </label>
          </div>

          <div class="ipwl-switch-row">
            <div class="ipwl-switch-text">
              <label for="ipwl-loopback-switch">{{ t('securitySettings.ipWhitelist.loopbackLabel') }}</label>
              <small>{{ t('securitySettings.ipWhitelist.loopbackHint') }}</small>
            </div>
            <label class="security-toggle">
              <span>{{ draft.allowLoopback ? t('securitySettings.enabled') : t('securitySettings.disabled') }}</span>
              <input
                id="ipwl-loopback-switch"
                v-model="draft.allowLoopback"
                type="checkbox"
                role="switch"
                :aria-label="t('securitySettings.ipWhitelist.loopbackLabel')"
                :disabled="loading || saving"
              />
              <span class="security-switch" aria-hidden="true" />
            </label>
          </div>
        </div>

        <div class="ipwl-current-box" :class="{ 'is-warn': needsSelfIpWarning }">
          <div class="ipwl-current-meta">
            <span class="ipwl-current-label">{{ t('securitySettings.ipWhitelist.currentIpLabel') }}</span>
            <div class="ipwl-current-ip-row">
              <code class="ipwl-mono">{{ status?.currentClientIp || '—' }}</code>
              <span v-if="status?.currentIsLoopback" class="ipwl-chip">
                {{ t('securitySettings.ipWhitelist.loopbackTag') }}
              </span>
              <span
                v-if="loaded"
                class="ipwl-chip"
                :class="draftLikelyAllowsCurrentIp ? 'is-ok' : 'is-warn'"
              >
                {{
                  draftLikelyAllowsCurrentIp
                    ? t('securitySettings.ipWhitelist.currentIpAllowedTag')
                    : t('securitySettings.ipWhitelist.currentIpNotListedTag')
                }}
              </span>
            </div>
          </div>
          <GhostBtn
            :disabled="loading || saving || !currentIpValid || currentIpInEntries"
            @click="handleAddCurrentIp"
          >
            <i :class="currentIpInEntries ? 'i-mdi-check' : 'i-mdi-plus-circle-outline'" aria-hidden="true" />
            {{
              currentIpInEntries
                ? t('securitySettings.ipWhitelist.currentIpAddedBtn')
                : t('securitySettings.ipWhitelist.addCurrentIpBtn')
            }}
          </GhostBtn>
        </div>

        <div class="security-divider" />

        <div class="ipwl-save-bar">
          <span class="ipwl-dirty-hint" role="status">
            {{ isDirty ? t('securitySettings.dirty') : status?.updatedAt ? t('securitySettings.ipWhitelist.updatedAt', { time: formatTime(status.updatedAt) }) : '' }}
          </span>
          <div class="security-actions">
            <GhostBtn v-if="isDirty" :disabled="saving" @click="discardDraft">
              {{ t('securitySettings.ipWhitelist.resetDraftBtn') }}
            </GhostBtn>
            <PrimaryBtn :loading="saving" :disabled="loading || !loaded || !isDirty" @click="openConfirmSave">
              <i class="i-mdi-check" aria-hidden="true" />
              {{ t('securitySettings.ipWhitelist.saveBtn') }}
            </PrimaryBtn>
          </div>
        </div>
      </div>

      <!-- Card 2: Dry-Run IP Tester & Emergency Bypass Notes -->
      <div class="security-card">
        <div class="security-field">
          <label for="ipwl-test-input">{{ t('securitySettings.ipWhitelist.testerTitle') }}</label>
          <div class="security-input-action">
            <input
              id="ipwl-test-input"
              ref="testInputRef"
              v-model="testIp"
              type="text"
              autocomplete="off"
              autocapitalize="off"
              :spellcheck="false"
              :placeholder="t('securitySettings.ipWhitelist.testerPlaceholder')"
              :aria-invalid="testError ? 'true' : 'false'"
              :aria-describedby="testError ? 'ipwl-test-error' : undefined"
              :disabled="loading || testing"
              @input="testError = ''"
              @keydown.enter.prevent="handleTestIp"
            />
            <GhostBtn :loading="testing" :disabled="loading || !loaded" @click="handleTestIp">
              <i class="i-mdi-radar" aria-hidden="true" />
              {{ t('securitySettings.ipWhitelist.testerBtn') }}
            </GhostBtn>
          </div>
          <small v-if="testError" id="ipwl-test-error" class="security-inline-error" role="alert">{{ testError }}</small>
          <small v-else>{{ t('securitySettings.ipWhitelist.testerHint') }}</small>

          <div
            v-if="testResult"
            class="ipwl-test-result"
            :class="testResult.allowed ? 'is-allowed' : 'is-blocked'"
            role="status"
          >
            <i :class="testResult.allowed ? 'i-mdi-check-circle-outline' : 'i-mdi-close-octagon-outline'" aria-hidden="true" />
            <span>
              <template v-if="testResult.allowed && testResult.matchType === 'loopback'">
                {{ t('securitySettings.ipWhitelist.testAllowedLoopback', { ip: testResult.clientIp }) }}
              </template>
              <template v-else-if="testResult.allowed">
                {{
                  t('securitySettings.ipWhitelist.testAllowedRule', {
                    ip: testResult.clientIp,
                    cidr: testResult.matchedCidr || '',
                  })
                }}
                <template v-if="testResult.matchedRemark">（{{ testResult.matchedRemark }}）</template>
              </template>
              <template v-else>
                {{ t('securitySettings.ipWhitelist.testBlocked', { ip: testResult.clientIp }) }}
              </template>
            </span>
          </div>
        </div>

        <div class="security-divider" />

        <div class="security-field">
          <label for="ipwl-emergency-cmd">{{ t('securitySettings.ipWhitelist.emergencyTitle') }}</label>
          <div class="security-input-action">
            <input
              id="ipwl-emergency-cmd"
              :value="emergencyCmd"
              type="text"
              readonly
              class="ipwl-mono"
            />
            <GhostBtn @click="copyEmergencyCmd">
              <i :class="emergencyCopied ? 'i-mdi-check' : 'i-mdi-content-copy'" aria-hidden="true" />
              {{ emergencyCopied ? t('securitySettings.copied') : t('securitySettings.ipWhitelist.copyEnvBtn') }}
            </GhostBtn>
          </div>
          <small>{{ t('securitySettings.ipWhitelist.emergencyHint') }}</small>
        </div>

        <div class="security-divider" />

        <ul class="ipwl-notes">
          <li>{{ t('securitySettings.ipWhitelist.noteStealth') }}</li>
          <li>{{ t('securitySettings.ipWhitelist.noteScope') }}</li>
          <li>{{ t('securitySettings.ipWhitelist.noteAntiLockout') }}</li>
          <li>{{ t('securitySettings.ipWhitelist.noteCidr') }}</li>
        </ul>
      </div>
    </div>

    <!-- Full-Width Card: Whitelist Rules Manager -->
    <div class="security-card ipwl-rules-card">
      <div class="security-material-heading">
        <h3 id="ipwl-rules-heading">{{ t('securitySettings.ipWhitelist.rulesHeading') }}</h3>
        <span>{{ t('securitySettings.ipWhitelist.rulesCount', { count: draft.entries.length, max: maxEntries }) }}</span>
      </div>

      <form class="ipwl-add-form" novalidate @submit.prevent="handleAddRule">
        <div class="security-field ipwl-add-cidr">
          <label for="ipwl-cidr-input">{{ t('securitySettings.ipWhitelist.cidrLabel') }}</label>
          <input
            id="ipwl-cidr-input"
            ref="cidrInputRef"
            v-model="newCidr"
            type="text"
            autocomplete="off"
            autocapitalize="off"
            :spellcheck="false"
            :placeholder="t('securitySettings.ipWhitelist.cidrPlaceholder')"
            :aria-invalid="addError ? 'true' : 'false'"
            :aria-describedby="addError ? 'ipwl-cidr-error' : undefined"
            :disabled="loading || saving"
            @input="addError = ''"
          />
        </div>
        <div class="security-field ipwl-add-remark">
          <label for="ipwl-remark-input">{{ t('securitySettings.ipWhitelist.remarkLabel') }}</label>
          <input
            id="ipwl-remark-input"
            v-model="newRemark"
            type="text"
            maxlength="64"
            autocomplete="off"
            :placeholder="t('securitySettings.ipWhitelist.remarkPlaceholder')"
            :disabled="loading || saving"
          />
        </div>
        <div class="ipwl-add-btn-wrap">
          <PrimaryBtn type="submit" :disabled="loading || saving || !newCidr.trim()">
            <i class="i-mdi-plus" aria-hidden="true" />
            {{ t('securitySettings.ipWhitelist.addRuleBtn') }}
          </PrimaryBtn>
        </div>
      </form>
      <p v-if="addError" id="ipwl-cidr-error" class="security-inline-error ipwl-add-error" role="alert">
        {{ addError }}
      </p>

      <div v-if="draft.entries.length === 0" class="ipwl-empty">
        <i class="i-mdi-shield-lock-outline" aria-hidden="true" />
        <p>{{ t('securitySettings.ipWhitelist.emptyRules') }}</p>
        <GhostBtn v-if="currentIpValid" :disabled="loading || saving" @click="handleAddCurrentIp">
          <i class="i-mdi-plus-circle-outline" aria-hidden="true" />
          {{ t('securitySettings.ipWhitelist.addCurrentIpBtn') }}
        </GhostBtn>
      </div>

      <div
        v-else
        tabindex="0"
        role="region"
        aria-labelledby="ipwl-rules-heading"
        class="ipwl-table-wrapper"
      >
        <table class="ipwl-table" :style="tableLabelVars">
          <thead>
            <tr>
              <th scope="col">{{ t('securitySettings.ipWhitelist.colCidr') }}</th>
              <th scope="col">{{ t('securitySettings.ipWhitelist.colRemark') }}</th>
              <th scope="col">{{ t('securitySettings.ipWhitelist.colAdded') }}</th>
              <th scope="col" class="is-actions">{{ t('securitySettings.ipWhitelist.colActions') }}</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(entry, idx) in draft.entries" :key="entry.id || `${entry.cidr}-${idx}`">
              <th scope="row" class="ipwl-cidr-cell">
                <code class="ipwl-mono">{{ entry.cidr }}</code>
                <span
                  v-if="status?.currentClientIp && entry.cidr.toLowerCase() === status.currentClientIp.toLowerCase()"
                  class="ipwl-chip is-ok"
                >
                  {{ t('securitySettings.ipWhitelist.currentTag') }}
                </span>
              </th>
              <td class="ipwl-remark-cell">{{ entry.remark || '—' }}</td>
              <td class="ipwl-time-cell">{{ formatTime(entry.createdAt) }}</td>
              <td class="ipwl-actions-cell">
                <GhostBtn danger :disabled="saving" @click="removeEntry(idx)">
                  <i class="i-mdi-delete-outline" aria-hidden="true" />
                  {{ t('securitySettings.ipWhitelist.removeBtn') }}
                </GhostBtn>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- Confirm Save Dialog -->
    <el-dialog
      v-model="confirmOpen"
      class="security-confirm-dialog"
      :title="t('securitySettings.ipWhitelist.confirmTitle')"
      width="520px"
      append-to-body
      :close-on-click-modal="false"
      :close-on-press-escape="!saving"
      :show-close="!saving"
    >
      <p>
        {{
          draft.enabled
            ? t('securitySettings.ipWhitelist.confirmEnableHint', { count: draft.entries.length })
            : t('securitySettings.ipWhitelist.confirmDisableHint')
        }}
      </p>
      <p v-if="draft.enabled" class="ipwl-confirm-note">
        {{ t('securitySettings.ipWhitelist.confirmEmergencyHint', { env: emergencyCmd }) }}
      </p>
      <template #footer>
        <GhostBtn :disabled="saving" @click="confirmOpen = false">{{ t('securitySettings.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="saving" @click="submitSave">{{ t('securitySettings.confirm') }}</PrimaryBtn>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ipwl-panel {
  display: flex;
  flex-direction: column;
  gap: 18px;
  min-width: 0;
}
.ipwl-panel input[aria-invalid='true'] {
  border-color: var(--status-danger, #dc2626) !important;
}
.ipwl-panel input:focus-visible {
  outline: 2px solid var(--brand);
  outline-offset: 1px;
}
.ipwl-badges {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}
.ipwl-port-badge {
  display: inline-flex;
  align-items: center;
  padding: 2px 8px;
  border-radius: var(--r-pill, 999px);
  border: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--text-secondary);
  font-family: var(--mono);
  font-size: var(--font-size-caption, 12px);
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}
.ipwl-mode-badge {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 9px;
  border-radius: var(--r-pill, 999px);
  border: 1px solid var(--border);
  background: var(--bg-card);
  color: var(--brand);
  font-size: var(--font-size-caption, 12px);
  font-weight: 600;
  white-space: nowrap;
}
.ipwl-mode-badge > i {
  width: 14px;
  height: 14px;
  font-size: 14px;
}
.ipwl-switches {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.ipwl-switch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm, 8px);
  background: var(--bg-card);
}
.ipwl-switch-text {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 0;
}
.ipwl-switch-text label {
  font-size: var(--font-size-body, 14px);
  font-weight: 600;
  color: var(--text-primary);
}
.ipwl-switch-text small {
  font-size: var(--font-size-caption, 12px);
  color: var(--text-secondary);
  line-height: 1.45;
}
.ipwl-current-box {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 14px;
  border: 1px solid var(--border);
  border-radius: var(--r-sm, 8px);
  background: var(--bg-card);
}
.ipwl-current-box.is-warn {
  border-color: var(--status-warn, #d97706);
}
.ipwl-current-meta {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 0;
}
.ipwl-current-label {
  font-size: var(--font-size-caption, 12px);
  color: var(--text-muted);
}
.ipwl-current-ip-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ipwl-mono {
  font-family: var(--mono);
  font-size: 13px;
  font-variant-numeric: tabular-nums;
}
.ipwl-chip {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: var(--r-pill, 999px);
  border: 1px solid var(--border);
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
  font-size: 11.5px;
  font-weight: 600;
}
.ipwl-chip.is-ok {
  border-color: rgba(22, 163, 74, 0.4);
  background: rgba(22, 163, 74, 0.12);
  color: #15803d;
}
.ipwl-chip.is-warn {
  border-color: rgba(217, 119, 6, 0.42);
  background: rgba(217, 119, 6, 0.12);
  color: #b45309;
}
.ipwl-save-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.ipwl-dirty-hint {
  font-size: var(--font-size-secondary, 13px);
  color: var(--text-secondary);
}
.ipwl-test-result {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
  padding: 9px 12px;
  border-radius: var(--r-sm, 8px);
  font-size: var(--font-size-secondary, 13px);
  font-weight: 500;
  line-height: 1.45;
}
.ipwl-test-result.is-allowed {
  border: 1px solid rgba(22, 163, 74, 0.35);
  background: rgba(22, 163, 74, 0.1);
  color: #15803d;
}
.ipwl-test-result.is-blocked {
  border: 1px solid rgba(220, 38, 38, 0.35);
  background: rgba(220, 38, 38, 0.1);
  color: #dc2626;
}
.ipwl-notes {
  margin: 0;
  padding-left: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 8px;
  color: var(--text-secondary);
  font-size: var(--font-size-secondary, 13px);
  line-height: 1.55;
}
.ipwl-rules-card {
  gap: 14px;
}
.ipwl-add-form {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr) auto;
  align-items: end;
  gap: 12px;
}
.ipwl-add-btn-wrap {
  display: flex;
  align-items: center;
  height: 38px;
}
.ipwl-add-error {
  margin: -6px 0 0;
}
.ipwl-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  padding: 28px 16px;
  border: 1px dashed var(--border-strong, var(--border));
  border-radius: var(--r-sm, 8px);
  background: var(--bg-card);
  color: var(--text-secondary);
  text-align: center;
}
.ipwl-empty > i {
  width: 28px;
  height: 28px;
  font-size: 28px;
  color: var(--text-muted);
}
.ipwl-empty p {
  margin: 0;
  font-size: var(--font-size-secondary, 13px);
}
.ipwl-table-wrapper {
  overflow: auto;
  max-inline-size: 100%;
  max-block-size: min(420px, 60vh);
  border: 1px solid var(--border);
  border-radius: var(--r-sm, 8px);
  background: var(--bg-card);
  container-type: inline-size;
}
.ipwl-table-wrapper:focus-visible {
  outline: 2px solid var(--brand);
  outline-offset: 2px;
}
.ipwl-table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  font-size: var(--font-size-secondary, 13px);
}
.ipwl-table thead {
  position: sticky;
  inset-block-start: 0;
  z-index: 1;
  background: var(--bg-card-subtle);
}
.ipwl-table thead th {
  padding: 10px 14px;
  text-align: left;
  font-weight: 600;
  color: var(--text-secondary);
  border-bottom: 1px solid var(--border);
  white-space: nowrap;
}
.ipwl-table thead th.is-actions {
  text-align: right;
}
.ipwl-table tbody th,
.ipwl-table tbody td {
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  vertical-align: middle;
}
.ipwl-table tbody tr:last-child th,
.ipwl-table tbody tr:last-child td {
  border-bottom: 0;
}
.ipwl-cidr-cell {
  text-align: left;
  font-weight: 600;
  color: var(--text-primary);
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.ipwl-remark-cell {
  color: var(--text-primary);
  overflow-wrap: anywhere;
}
.ipwl-time-cell {
  color: var(--text-secondary);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}
.ipwl-actions-cell {
  text-align: right;
  white-space: nowrap;
}
.ipwl-confirm-note {
  margin-top: 8px;
  padding: 10px 12px;
  border-radius: var(--r-sm, 8px);
  border: 1px solid var(--border);
  background: var(--bg-card-subtle);
  color: var(--text-secondary);
  font-size: var(--font-size-secondary, 13px);
}

@container (width < 560px) {
  .ipwl-table,
  .ipwl-table thead,
  .ipwl-table tbody,
  .ipwl-table tr,
  .ipwl-table th,
  .ipwl-table td {
    display: block;
  }
  .ipwl-table thead {
    display: none;
  }
  .ipwl-table tbody tr {
    padding: 10px 12px;
    border-bottom: 1px solid var(--border);
  }
  .ipwl-table tbody tr:last-child {
    border-bottom: 0;
  }
  .ipwl-table tbody th,
  .ipwl-table tbody td {
    padding: 4px 0;
    border-bottom: 0;
    text-align: left;
  }
  .ipwl-remark-cell::before {
    content: var(--label-remark) ": ";
    color: var(--text-muted);
    font-weight: 600;
  }
  .ipwl-time-cell::before {
    content: var(--label-added) ": ";
    color: var(--text-muted);
    font-weight: 600;
  }
  .ipwl-actions-cell {
    margin-top: 6px;
    text-align: left;
  }
}

@media (max-width: 720px) {
  .ipwl-add-form {
    grid-template-columns: minmax(0, 1fr);
  }
  .ipwl-add-btn-wrap {
    height: auto;
  }
  .ipwl-switch-row {
    flex-direction: column;
    align-items: stretch;
  }
}
</style>
