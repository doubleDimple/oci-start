import { computed, ref } from 'vue'
import { isReservedRegistrationUsername } from '@/utils/initialCredentials'
import { loadLoginTenancyGateStatus } from '@/api/securitySettings'
import { fetchVaultPublicStatus } from '@/api/vaultSettings'
import { fetchIpWhitelistSummary } from '@/api/ipWhitelistSettings'

export type SecurityPostureTone = 'danger' | 'warn' | 'done'

export const TOTAL_SECURITY_ONBOARDING_STEPS = 4
export const SECURITY_ONBOARDING_MUTE_KEY = 'oci_security_onboarding_muted_v1'

function readStoredMuted(): boolean {
  try {
    return typeof localStorage !== 'undefined' && localStorage.getItem(SECURITY_ONBOARDING_MUTE_KEY) === '1'
  } catch {
    return false
  }
}

const visible = ref(false)
const checking = ref(false)
const checkedOnce = ref(false)
const muted = ref(readStoredMuted())
const username = ref('')
const tenancyConfigured = ref(false)
const vaultEnabled = ref(false)
const ipWhitelistEnabled = ref(false)

let requestController: AbortController | undefined

const accountHardened = computed(() => {
  const u = username.value.trim()
  return Boolean(u) && !isReservedRegistrationUsername(u)
})

const completedCount = computed(() => {
  let count = 0
  if (accountHardened.value) count += 1
  if (tenancyConfigured.value) count += 1
  if (vaultEnabled.value) count += 1
  if (ipWhitelistEnabled.value) count += 1
  return count
})

const totalSteps = TOTAL_SECURITY_ONBOARDING_STEPS
const progressPercent = computed(() => Math.round((completedCount.value / totalSteps) * 100))
const allCompleted = computed(() => completedCount.value === totalSteps)

const postureTone = computed<SecurityPostureTone>(() => {
  if (allCompleted.value) return 'done'
  if (completedCount.value === 0) return 'danger'
  return 'warn'
})

const shieldIcon = computed(() => {
  if (allCompleted.value) return 'i-mdi-shield-check'
  if (completedCount.value === 0) return 'i-mdi-shield-alert'
  return 'i-mdi-shield-alert-outline'
})

export function setSecurityOnboardingUsername(value: string) {
  username.value = (value || '').trim()
}

export function setSecurityOnboardingMuted(value: boolean) {
  muted.value = Boolean(value)
  try {
    if (typeof localStorage !== 'undefined') {
      if (muted.value) {
        localStorage.setItem(SECURITY_ONBOARDING_MUTE_KEY, '1')
      } else {
        localStorage.removeItem(SECURITY_ONBOARDING_MUTE_KEY)
      }
    }
  } catch {
    // Ignore storage quota/privacy mode errors
  }
}

export async function refreshSecurityOnboardingStatus(options?: {
  username?: string
  openIfIncomplete?: boolean
  canAutoOpen?: () => boolean
}): Promise<boolean> {
  if (options?.username !== undefined) {
    username.value = (options.username || '').trim()
  }
  if (!username.value) return false

  requestController?.abort()
  const controller = new AbortController()
  requestController = controller
  checking.value = true
  try {
    const [tenancyResult, vaultResult, ipWhitelistResult] = await Promise.allSettled([
      loadLoginTenancyGateStatus(controller.signal),
      fetchVaultPublicStatus(),
      fetchIpWhitelistSummary(controller.signal),
    ])
    if (controller.signal.aborted) return false

    let succeeded = false
    if (tenancyResult.status === 'fulfilled') {
      tenancyConfigured.value = Boolean(tenancyResult.value)
      succeeded = true
    }
    if (vaultResult.status === 'fulfilled') {
      vaultEnabled.value = Boolean(vaultResult.value?.enabled)
      succeeded = true
    }
    if (ipWhitelistResult.status === 'fulfilled') {
      ipWhitelistEnabled.value = Boolean(ipWhitelistResult.value?.effectiveEnabled)
      succeeded = true
    }
    if (!succeeded) return false

    checkedOnce.value = true
    if (options?.openIfIncomplete) {
      if (allCompleted.value || muted.value) {
        visible.value = false
      } else if (!options.canAutoOpen || options.canAutoOpen()) {
        visible.value = true
      }
    }
    return true
  } finally {
    if (requestController === controller) {
      checking.value = false
    }
  }
}

/** Explicitly open the 4-step Security Hardening Modal (works even when 4/4 completed to inspect green shield). */
export function openSecurityOnboardingModal() {
  visible.value = true
  if (username.value) {
    void refreshSecurityOnboardingStatus({ openIfIncomplete: false })
  }
}

export function closeSecurityOnboardingModal() {
  visible.value = false
}

export function abortSecurityOnboardingChecks() {
  requestController?.abort()
}

export function useSecurityOnboarding() {
  return {
    visible,
    checking,
    checkedOnce,
    muted,
    username,
    tenancyConfigured,
    vaultEnabled,
    ipWhitelistEnabled,
    accountHardened,
    completedCount,
    totalSteps,
    progressPercent,
    allCompleted,
    postureTone,
    shieldIcon,
    openSecurityOnboardingModal,
    closeSecurityOnboardingModal,
    refreshSecurityOnboardingStatus,
    setSecurityOnboardingUsername,
    setSecurityOnboardingMuted,
    abortSecurityOnboardingChecks,
  }
}
