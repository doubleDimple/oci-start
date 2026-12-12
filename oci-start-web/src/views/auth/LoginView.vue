<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { applyDocumentLocale, LOCALE_STORAGE_KEY } from '@/i18n'
import { setTheme, theme, type ThemePreference } from '@/composables/useTheme'
import {
  AuthError,
  fetchAuthBootstrap,
  isLoginVerificationCode,
  loginPayload,
  normalizeLoginVerificationCode,
  oauthLoginUrl,
  registerAccount,
  resetLoginTenancy,
  sendLoginCode,
  signIn,
  verifyLoginSecurityQuestion,
  verifyLoginTenancy,
  type AuthBootstrap,
} from '@/api/auth'
import { copyCredentialText, generateInitialCredentials, isReservedRegistrationUsername } from '@/utils/initialCredentials'
// 忘记密码已停用；恢复时须同步评审后台路由和登录白名单。
// import { resetPassword, sendResetCode, verifyResetCode } from '@/api/auth'
import JSEncrypt from './vendor/jsencrypt'
import { authMessages } from './messages'
import { authCopy } from './copy'
import CloudTrackLoader from '@/components/CloudTrackLoader.vue'
import TurnstileChallenge from './TurnstileChallenge.vue'

const { locale } = useI18n()
const language = computed(() => locale.value === 'en' ? 'en' : 'zh')
const copy = computed(() => authCopy[language.value])
const t = (key: string) => authMessages[language.value][key] || key

const root = ref<HTMLElement>()
const config = ref<AuthBootstrap>()
const configLoading = ref(true)
const configError = ref<unknown>()
const configRefreshing = ref(false)
const loginStateUnavailable = ref(false)
const tab = ref<'login' | 'register'>('login')
const busy = ref(false)
const oauthBusy = ref<'github' | 'google' | ''>('')
const showPassword = ref(false)

const tenancyInput = ref('')
const tenancyBusy = ref(false)
const verifiedTenancy = ref('')
const securityQuestionAnswer = ref('')
const securityQuestionBusy = ref(false)
const tenancyGateEnabled = computed(() => config.value?.tenancyGateEnabled === true && !config.value?.allowRegister)
const tenancyPassed = computed(() => !tenancyGateEnabled.value || !!verifiedTenancy.value || config.value?.tenancyVerified === true)
const tenancyGateRequired = computed(() => tenancyGateEnabled.value && !tenancyPassed.value)
const activeTenancyLabel = computed(() => verifiedTenancy.value || config.value?.verifiedTenancyName || '')
const securityQuestionRequired = computed(() => config.value?.securityQuestionRequired === true && !!config.value?.securityQuestion)
const securityQuestionText = computed(() => config.value?.securityQuestion || '')
const securityQuestionRemaining = computed(() => config.value?.securityQuestionRemainingAttempts ?? 0)

const form = reactive({
  username: '',
  password: '',
  remember: false,
  method: 'message' as 'message' | 'mfa',
  verificationCode: '',
  mfaCode: '',
  turnstileToken: '',
})
const registration = reactive({ username: '', password: '', confirmation: '' })
const registrationNotice = ref<{ type: 'success' | 'error'; key: string }>()
const copyingCredentials = ref(false)
const showRegistrationPassword = ref(false)
const reservedRegistrationName = computed(() => isReservedRegistrationUsername(registration.username))
let registrationInitialized = false
const notice = ref<{ type: 'success' | 'error'; key?: string; detail?: string }>()
const challenge = ref<InstanceType<typeof TurnstileChallenge>>()
const allowed = computed(() => !!config.value && (!config.value.turnstileEnabled || !!form.turnstileToken))
const loginBlocked = computed(() => config.value?.loginBlocked === true)
const loginDisabled = computed(() => !allowed.value || loginBlocked.value || securityQuestionRequired.value || loginStateUnavailable.value || configRefreshing.value)
const tenancyDisabled = computed(() => tenancyBusy.value || loginBlocked.value || securityQuestionRequired.value || loginStateUnavailable.value || configRefreshing.value)
const securityQuestionDisabled = computed(() => securityQuestionBusy.value || loginBlocked.value || loginStateUnavailable.value || configRefreshing.value)
const messageVisible = computed(() => config.value?.messageEnabled && form.method === 'message')
const mfaVisible = computed(() => config.value?.mfaEnabled && form.method === 'mfa')
const sending = ref(false)
const sendUntil = ref(0)
const now = ref(Date.now())
const countdown = computed(() => Math.max(0, Math.ceil((sendUntil.value - now.value) / 1000)))

const lifetime = new AbortController()
let bootstrapController: AbortController | undefined
let clock: ReturnType<typeof setInterval> | undefined
let disposed = false

function errorText(error: unknown) {
  return error instanceof AuthError ? error.detail || copy.value[error.key] : copy.value.network
}
function showError(error: unknown) {
  if (disposed) return
  notice.value = { type: 'error', detail: errorText(error) }
}
function noticeText(value: { key?: string; detail?: string }) {
  return value.detail || (value.key ? t(value.key) : '')
}

async function loadConfig(blocking = true) {
  if (disposed) return
  blocking = blocking || !config.value
  bootstrapController?.abort()
  const controller = new AbortController()
  bootstrapController = controller
  configRefreshing.value = true
  if (blocking) { configLoading.value = true; configError.value = undefined }
  try {
    const loaded = await fetchAuthBootstrap(language.value, controller.signal)
    if (disposed || controller.signal.aborted) return
    if (loaded.authenticated === true) {
      const { pathname, search } = window.location
      const params = new URLSearchParams(search)
      if (!params.has('error') && !params.has('tenant')) {
        window.location.replace(pathname.startsWith('/m/') ? '/m/tenants' : '/index')
        return
      }
    }
    if (!config.value || (form.method === 'message' && !loaded.messageEnabled) || (form.method === 'mfa' && !loaded.mfaEnabled)) {
      form.method = loaded.messageEnabled ? 'message' : 'mfa'
    }
    config.value = loaded
    if (loaded.tenancyGateEnabled) {
      if (loaded.tenancyVerified) {
        verifiedTenancy.value = loaded.verifiedTenancyName || verifiedTenancy.value
      } else {
        verifiedTenancy.value = ''
      }
    } else {
      verifiedTenancy.value = ''
    }
    loginStateUnavailable.value = false
    if (!loaded.allowRegister) tab.value = 'login'
  } catch (error) {
    if (!disposed && !controller.signal.aborted) {
      if (error instanceof AuthError && error.status === 423 && !error.securityQuestionRequired) {
        window.location.replace('/vault-unlock')
        return
      }
      loginStateUnavailable.value = true
      if (blocking) configError.value = error
      else showError(error)
    }
  } finally {
    if (!disposed && !controller.signal.aborted) {
      configLoading.value = false
      configRefreshing.value = false
    }
  }
}

async function refreshLoginStatus() {
  if (configRefreshing.value) return
  await loadConfig(false)
  if (!disposed && !loginStateUnavailable.value && !loginBlocked.value) notice.value = undefined
}

async function refreshAfterLoginError(error: unknown) {
  if (disposed) return
  if (error instanceof AuthError && error.loginBlocked && config.value) {
    config.value = { ...config.value, loginBlocked: true, loginBlockedUntil: error.loginBlockedUntil, loginBlockedMessage: error.detail }
  }
  if (error instanceof AuthError && error.securityQuestionRequired && config.value) {
    config.value = {
      ...config.value,
      securityQuestionRequired: true,
      securityQuestion: error.securityQuestion || config.value.securityQuestion || '',
      securityQuestionRemainingAttempts: error.remainingAttempts,
      securityQuestionMaxAttempts: error.maxAttempts,
    }
  }
  if (error instanceof AuthError && error.status === 503) loginStateUnavailable.value = true
  showError(error)
  const failureNotice = notice.value
  await loadConfig(false)
  if (!disposed) notice.value = failureNotice
}

async function submitSecurityQuestion() {
  if (securityQuestionDisabled.value || !config.value) return
  const answer = securityQuestionAnswer.value.trim()
  if (!answer) {
    notice.value = { type: 'error', detail: copy.value.securityAnswerRequired }
    root.value?.querySelector<HTMLInputElement>('#securityQuestionAnswer')?.focus()
    return
  }
  securityQuestionBusy.value = true
  notice.value = undefined
  try {
    await verifyLoginSecurityQuestion(answer, lifetime.signal)
    if (disposed) return
    securityQuestionAnswer.value = ''
    config.value = {
      ...config.value,
      securityQuestionRequired: false,
      securityQuestion: '',
      securityQuestionRemainingAttempts: 0,
      securityQuestionMaxAttempts: 0,
    }
    notice.value = { type: 'success', detail: copy.value.securityQuestionUnlocked }
    await loadConfig(false)
  } catch (error) {
    if (disposed) return
    securityQuestionAnswer.value = ''
    await refreshAfterLoginError(error)
  } finally {
    if (!disposed) securityQuestionBusy.value = false
  }
}

function changeLocale(value: 'zh' | 'en') {
  locale.value = value
  applyDocumentLocale(value)
  try { localStorage.setItem(LOCALE_STORAGE_KEY, value) } catch { /* Optional preference storage. */ }
  const url = new URL(window.location.href)
  url.searchParams.set('lang', value === 'en' ? 'en_US' : 'zh_CN')
  window.history.replaceState(window.history.state, '', url)
  void loadConfig(false)
}

function toggleAppearance() {
  setTheme(theme.value === 'dark' ? 'light' : 'dark')
}

function changeMethod(method: 'message' | 'mfa') {
  form.method = method
  form.verificationCode = ''
  form.mfaCode = ''
}

function setVerificationCode(event: Event) {
  const input = event.target as HTMLInputElement
  form.verificationCode = normalizeLoginVerificationCode(input.value)
  input.value = form.verificationCode
}

function validate(formId: string) {
  const element = root.value?.querySelector<HTMLFormElement>(`#${formId}`)
  return !!element?.reportValidity()
}

async function submitTenancy() {
  if (tenancyDisabled.value || !config.value) return
  const candidate = tenancyInput.value.trim()
  tenancyInput.value = candidate
  if (!candidate) {
    notice.value = { type: 'error', detail: copy.value.tenancyRequired }
    root.value?.querySelector<HTMLInputElement>('#tenancyName')?.focus()
    return
  }
  tenancyBusy.value = true
  notice.value = undefined
  try {
    const result = await verifyLoginTenancy(candidate, lifetime.signal)
    if (disposed) return
    const displayName = result.tenancyName || candidate
    verifiedTenancy.value = displayName
    config.value = { ...config.value, tenancyVerified: true, verifiedTenancyName: displayName }
    // Reload bootstrap now that the server session is verified so OAuth/MFA/Turnstile flags are revealed.
    await loadConfig(false)
    if (disposed) return
    await nextTick()
    root.value?.querySelector<HTMLInputElement>('#username')?.focus()
  } catch (error) {
    if (disposed) return
    await refreshAfterLoginError(error)
  } finally {
    if (!disposed) tenancyBusy.value = false
  }
}

async function switchTenancy() {
  if (busy.value || tenancyBusy.value || !!oauthBusy.value) return
  notice.value = undefined
  try {
    await resetLoginTenancy(lifetime.signal)
  } catch {
    // Still return to Step 1 locally even if session was already cleared.
  }
  if (disposed) return
  const previous = activeTenancyLabel.value
  verifiedTenancy.value = ''
  if (config.value) {
    config.value = { ...config.value, tenancyVerified: false, verifiedTenancyName: '' }
  }
  if (previous && !tenancyInput.value) tenancyInput.value = previous
  await nextTick()
  root.value?.querySelector<HTMLInputElement>('#tenancyName')?.focus()
}

async function submitLogin() {
  if (busy.value || loginDisabled.value || tenancyGateRequired.value || !config.value) return
  if (messageVisible.value && !isLoginVerificationCode(form.verificationCode)) {
    notice.value = { type: 'error', key: 'login.message.code.invalid' }
    root.value?.querySelector<HTMLInputElement>('#verificationCode')?.focus()
    return
  }
  if (!validate('loginForm')) return
  busy.value = true
  notice.value = undefined
  try {
    const encryptor = new JSEncrypt()
    encryptor.setPublicKey(config.value.publicKey)
    const body = loginPayload(
      { ...form, ...(activeTenancyLabel.value ? { tenancyName: activeTenancyLabel.value } : {}) },
      config.value,
      value => encryptor.encrypt(value),
    )
    const target = await signIn(body, lifetime.signal)
    if (!disposed) window.location.assign(target)
  } catch (error) {
    if (disposed) return
    if (config.value.turnstileEnabled) challenge.value?.reset()
    // A timed-out login may have succeeded server-side and consumed its RSA key.
    // Refresh the key in place so a retry can work without losing entered fields.
    await refreshAfterLoginError(error)
  } finally {
    if (!disposed) busy.value = false
  }
}

async function submitRegistration() {
  if (busy.value || !config.value?.allowRegister) return
  if (reservedRegistrationName.value) {
    registrationNotice.value = { type: 'error', key: 'login.credentials.reservedUsername' }
    root.value?.querySelector<HTMLInputElement>('#registerUsername')?.focus()
    return
  }
  const username = registration.username.trim()
  registration.username = username
  if (!validate('registerForm')) return
  if (registration.password !== registration.confirmation) {
    notice.value = { type: 'error', key: 'login.notMatch.password' }
    return
  }
  busy.value = true
  notice.value = undefined
  try {
    await registerAccount(username, registration.password, lifetime.signal)
    if (disposed) return
    form.username = username
    registration.password = registration.confirmation = ''
    showRegistrationPassword.value = false
    registrationNotice.value = undefined
    tab.value = 'login'
    notice.value = { type: 'success', key: 'login.register.success' }
    await loadConfig()
  } catch (error) {
    showError(error)
  } finally {
    if (!disposed) busy.value = false
  }
}

function regenerateRegistration() {
  if (!config.value?.allowRegister || busy.value || copyingCredentials.value) return
  try {
    const generated = generateInitialCredentials()
    Object.assign(registration, generated, { confirmation: generated.password })
    registrationNotice.value = undefined
  } catch {
    registrationNotice.value = { type: 'error', key: 'login.credentials.generateFailed' }
  }
}

async function copyRegistration(field: 'username' | 'password') {
  if (!config.value?.allowRegister || busy.value || copyingCredentials.value || !registration[field]) return
  if (field === 'username') registration.username = registration.username.trim()
  copyingCredentials.value = true
  try {
    const copied = await copyCredentialText(registration[field])
    if (!disposed) {
      registrationNotice.value = {
        type: copied ? 'success' : 'error',
        key: copied ? 'login.credentials.copied' : 'login.credentials.copyFailed',
      }
    }
  } finally {
    if (!disposed) copyingCredentials.value = false
  }
}

watch([tab, () => config.value?.allowRegister], ([current, permitted]) => {
  if (permitted === false) {
    registration.password = registration.confirmation = ''
    showRegistrationPassword.value = false
    registrationNotice.value = undefined
    return
  }
  if (current !== 'register' || !permitted || registrationInitialized) return
  registrationInitialized = true
  if (!registration.username && !registration.password && !registration.confirmation) regenerateRegistration()
})

async function sendCode() {
  if (sending.value || countdown.value || loginDisabled.value || tenancyGateRequired.value) return
  if (!form.username.trim()) {
    notice.value = { type: 'error', key: 'login.username.placeholder' }
    root.value?.querySelector<HTMLInputElement>('#username')?.focus()
    return
  }
  sending.value = true
  try {
    await sendLoginCode(form.username, lifetime.signal)
    if (disposed) return
    sendUntil.value = Date.now() + 60000
    now.value = Date.now()
    notice.value = { type: 'success', key: 'login.input.code.success' }
  } catch (error) {
    await refreshAfterLoginError(error)
  } finally {
    if (!disposed) sending.value = false
  }
}

async function oauth(provider: 'github' | 'google') {
  if (oauthBusy.value || loginDisabled.value || tenancyGateRequired.value) return
  oauthBusy.value = provider
  try {
    const url = await oauthLoginUrl(provider, form.remember, lifetime.signal)
    if (!disposed) window.location.assign(url)
  } catch (error) {
    await refreshAfterLoginError(error)
  } finally {
    if (!disposed) oauthBusy.value = ''
  }
}

watch(language, () => { document.title = t('login.page.title') })

onMounted(() => {
  let preference: ThemePreference = 'light'
  try {
    const stored = localStorage.getItem('oci_theme') || localStorage.getItem('mob-theme')
    if (stored === 'light' || stored === 'dark' || stored === 'system') preference = stored
    if (stored === 'auto') preference = 'system'
  } catch { /* Use the Redwood console light default. */ }
  setTheme(preference)
  document.title = t('login.page.title')
  const params = new URLSearchParams(window.location.search)
  const error = params.get('error')
  if (error) notice.value = error === 'true' ? { type: 'error', key: 'login.input.userOrNameError' } : { type: 'error', detail: error }
  const prefillTenant = params.get('tenant')
  if (prefillTenant && prefillTenant.trim()) tenancyInput.value = prefillTenant.trim().slice(0, 32)
  void loadConfig()
  clock = setInterval(() => { now.value = Date.now() }, 1000)
})

onBeforeUnmount(() => {
  disposed = true
  registration.password = registration.confirmation = ''
  registrationNotice.value = undefined
  lifetime.abort()
  bootstrapController?.abort()
  if (clock) clearInterval(clock)
})
</script>

<template>
  <main ref="root" class="auth-page" :class="{ 'is-tenancy-split': !configLoading && !configError && !!config && tenancyGateRequired }" :data-theme="theme">
    <div class="stage">
      <!-- Initial Bootstrap Splash: Minimalist OCI-START Hexagonal Cloud-Track Loader -->
      <section v-if="configLoading" class="auth-boot-splash" aria-busy="true">
        <CloudTrackLoader size="lg" :label="copy.loading" />
      </section>

      <!-- Step 1 Split Layout: Left Cloud Account Sign-In + Right Architectural Open-Source Showcase -->
      <div v-else-if="!configError && config && tenancyGateRequired" class="tenancy-split-shell">
        <div class="split-top-stripe" aria-hidden="true" />
        <div class="tenancy-split-grid">
          <section class="split-form-pane">
            <header class="split-pane-top">
              <div class="brand">
                <span class="brand-mark" aria-hidden="true">
                  <svg viewBox="0 0 24 24" fill="none">
                    <path d="M12 2.75L20 7.35v9.3L12 21.25 4 16.65v-9.3L12 2.75z" stroke="currentColor" stroke-width="1.75" stroke-linejoin="round" />
                    <path d="M12 12l8-4.65M12 12v9.25M12 12L4 7.35" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" opacity="0.65" />
                    <circle cx="12" cy="12" r="2.2" fill="var(--rw-accent)" />
                  </svg>
                </span>
                <span id="heroBrandName" class="nm">
                  <strong>{{ config?.siteLogoName || 'OCI-START' }}</strong>
                  <span class="nm-sep" aria-hidden="true">/</span>
                  <em>{{ copy.workspace }}</em>
                </span>
              </div>

              <div class="topbar">
                <div class="lang">
                  <button type="button" :class="{ active: language === 'zh' }" :aria-current="language === 'zh'" @click="changeLocale('zh')">中文</button>
                  <button type="button" :class="{ active: language === 'en' }" :aria-current="language === 'en'" @click="changeLocale('en')">EN</button>
                </div>
                <button
                  id="themeToggle"
                  class="icon-btn"
                  type="button"
                  :title="theme === 'dark' ? copy.light : copy.dark"
                  :aria-label="theme === 'dark' ? copy.light : copy.dark"
                  @click="toggleAppearance"
                >
                  <svg v-if="theme === 'dark'" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <circle cx="12" cy="12" r="4.5" />
                    <path d="M12 2.5v2M12 19.5v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2.5 12h2M19.5 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" />
                  </svg>
                  <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z" />
                  </svg>
                </button>
              </div>
            </header>

            <div class="split-form-center">
              <div class="split-form-inner">
                <div class="card-brand-kicker">
                  <span>{{ copy.consoleTag }}</span>
                  <span class="step-badge">{{ copy.tenancyStepBadge }}</span>
                </div>

                <div class="auth-header">
                  <h1>{{ copy.tenancyHeading }}</h1>
                  <p class="auth-subtitle">{{ copy.tenancySubtitle }}</p>
                </div>

                <div
                  v-if="notice && !(loginBlocked && notice.type === 'error')"
                  id="loginRedirectError"
                  class="message"
                  :class="`${notice.type}-message`"
                  :role="notice.type === 'error' ? 'alert' : 'status'"
                >
                  {{ noticeText(notice) }}
                </div>

                <section
                  v-if="loginBlocked || loginStateUnavailable"
                  class="login-access-notice message error-message"
                  role="alert"
                  aria-labelledby="login-access-title"
                >
                  <strong id="login-access-title">
                    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <rect x="4" y="10" width="16" height="11" rx="2" />
                      <path d="M8 10V6a4 4 0 0 1 8 0v4M12 14v3" />
                    </svg>
                    <span>{{ t(loginBlocked ? 'login.blocked.title' : 'login.blocked.unavailableTitle') }}</span>
                  </strong>
                  <p>{{ t(loginBlocked ? 'login.blocked.reason' : 'login.blocked.unavailable') }}</p>
                  <p class="login-access-hint">{{ t('login.blocked.refreshHint') }}</p>
                  <button
                    id="refresh-login-status"
                    type="button"
                    :disabled="configRefreshing || busy || tenancyBusy || sending || !!oauthBusy"
                    @click="refreshLoginStatus"
                  >
                    {{ configRefreshing ? copy.refreshing : t('login.blocked.refresh') }}
                  </button>
                </section>

                <form v-if="securityQuestionRequired" id="securityQuestionForm" class="auth-form active" novalidate @submit.prevent="submitSecurityQuestion">
                  <div class="field form-group">
                    <label>{{ copy.securityQuestionLabel }}</label>
                    <p class="auth-subtitle" style="margin: 4px 0 8px; font-weight: 600;">{{ securityQuestionText }}</p>
                    <small v-if="securityQuestionRemaining > 0" class="auth-subtitle">{{ copy.securityQuestionRemainingPrefix }}{{ securityQuestionRemaining }}</small>
                  </div>
                  <div class="field form-group">
                    <label for="securityQuestionAnswer">{{ copy.securityAnswerLabel }}</label>
                    <div class="ctrl input-container">
                      <input
                        id="securityQuestionAnswer"
                        v-model="securityQuestionAnswer"
                        type="text"
                        name="securityQuestionAnswer"
                        class="form-control"
                        autocomplete="off"
                        maxlength="120"
                        required
                        :placeholder="copy.securityAnswerPlaceholder"
                      />
                    </div>
                  </div>
                  <button id="securityQuestionSubmitButton" type="submit" class="submit btn btn-primary" :class="{ busy: securityQuestionBusy }" :disabled="securityQuestionDisabled">
                    <span class="spin" aria-hidden="true" />
                    <span class="txt">{{ securityQuestionBusy ? copy.securityAnswerVerifying : copy.securityAnswerSubmit }}</span>
                  </button>
                </form>

                <form v-else id="tenancyForm" class="auth-form active" novalidate @submit.prevent="submitTenancy">
                  <div class="field form-group">
                    <label for="tenancyName">{{ copy.tenancyLabel }}</label>
                    <div class="ctrl input-container has-prefix">
                      <span class="input-icon-prefix" aria-hidden="true">
                        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                          <path d="M3 21h18" />
                          <path d="M5 21V7l8-4v18" />
                          <path d="M19 21V11l-6-4" />
                          <path d="M9 9v.01M9 12v.01M9 15v.01M9 18v.01" />
                        </svg>
                      </span>
                      <input
                        id="tenancyName"
                        v-model="tenancyInput"
                        type="text"
                        name="tenancyName"
                        class="form-control"
                        autocomplete="organization"
                        autocapitalize="none"
                        spellcheck="false"
                        maxlength="32"
                        required
                        :placeholder="copy.tenancyPlaceholder"
                      />
                    </div>
                  </div>

                  <button id="tenancyNextButton" type="submit" class="submit btn btn-primary" :class="{ busy: tenancyBusy }" :disabled="tenancyDisabled">
                    <span class="spin" aria-hidden="true" />
                    <span class="txt">{{ tenancyBusy ? copy.tenancyVerifying : copy.tenancyNext }}</span>
                    <svg v-if="!tenancyBusy" class="submit-arrow" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M5 12h14M13 6l6 6-6 6" />
                    </svg>
                  </button>
                </form>
              </div>
            </div>

            <footer class="split-pane-foot">
              <span>© 2025–2026 doubleDimple · oci-start</span>
            </footer>
          </section>

          <aside class="split-showcase-pane" aria-label="Open-source project overview">
            <div class="showcase-bg-art" aria-hidden="true">
              <svg viewBox="0 0 640 800" preserveAspectRatio="xMidYMid slice" fill="none">
                <defs>
                  <linearGradient id="rwArcA" x1="0%" y1="0%" x2="100%" y2="100%">
                    <stop offset="0%" class="showcase-arc-a" />
                    <stop offset="100%" stop-color="#c74634" stop-opacity="0" />
                  </linearGradient>
                  <linearGradient id="rwArcB" x1="100%" y1="0%" x2="0%" y2="100%">
                    <stop offset="0%" class="showcase-arc-b" />
                    <stop offset="100%" stop-color="#00688c" stop-opacity="0" />
                  </linearGradient>
                </defs>
                <circle cx="560" cy="110" r="240" fill="url(#rwArcA)" />
                <circle cx="80" cy="690" r="290" fill="url(#rwArcB)" />
                <path class="showcase-wave-neutral" d="M-40 580 C 160 470, 380 650, 680 460" stroke-width="1.2" />
                <path class="showcase-wave-accent" d="M-40 620 C 180 510, 410 680, 680 510" stroke-width="1.2" />
                <path class="showcase-wave-brand" d="M-40 660 C 210 550, 430 710, 680 560" stroke-width="1.2" />
              </svg>
            </div>

            <div class="showcase-content">
              <div class="showcase-eyebrow">
                <span class="showcase-dot" aria-hidden="true" />
                <span>{{ copy.showcaseBadge }}</span>
              </div>

              <h2 class="showcase-title">{{ copy.showcaseTitle }}</h2>
              <p class="showcase-lead">{{ copy.showcaseLead }}</p>

              <div class="showcase-grid">
                <article
                  v-for="(item, idx) in copy.showcaseFeatures"
                  :key="item.title"
                  class="showcase-card"
                >
                  <span class="showcase-card-ic" aria-hidden="true">
                    <svg v-if="idx === 0" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
                      <circle cx="12" cy="12" r="9" />
                      <path d="M3.6 9h16.8M3.6 15h16.8M12 3a13.5 13.5 0 0 0 0 18M12 3a13.5 13.5 0 0 1 0 18" />
                    </svg>
                    <svg v-else-if="idx === 1" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
                      <rect x="3" y="4" width="18" height="6" rx="1.5" />
                      <rect x="3" y="14" width="18" height="6" rx="1.5" />
                      <path d="M7 7h.01M7 17h.01" />
                    </svg>
                    <svg v-else-if="idx === 2" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
                      <path d="M4 19h16" />
                      <path d="M7 15V9M12 15V5M17 15v-4" />
                    </svg>
                    <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
                      <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
                      <path d="m9 12 2 2 4-4" />
                    </svg>
                  </span>
                  <div class="showcase-card-copy">
                    <h3>{{ item.title }}</h3>
                    <p>{{ item.desc }}</p>
                  </div>
                </article>
              </div>

              <div class="showcase-actions">
                <a
                  href="https://github.com/doubleDimple/oci-start"
                  target="_blank"
                  rel="noopener noreferrer"
                  class="showcase-btn showcase-btn-primary"
                >
                  <svg viewBox="0 0 24 24" width="16" height="16" fill="currentColor" aria-hidden="true">
                    <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0112 6.844c.85.004 1.705.115 2.504.337 1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.019 10.019 0 0022 12.017C22 6.484 17.522 2 12 2z" />
                  </svg>
                  <span>{{ copy.showcaseGithub }}</span>
                </a>
                <a
                  href="https://github.com/doubleDimple/oci-start#readme"
                  target="_blank"
                  rel="noopener noreferrer"
                  class="showcase-btn showcase-btn-ghost"
                >
                  <span>{{ copy.showcaseDocs }}</span>
                  <svg viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="M7 17L17 7M8 7h9v9" />
                  </svg>
                </a>
              </div>

              <div class="showcase-meta">
                <span>doubleDimple / oci-start</span>
                <span aria-hidden="true">·</span>
                <span>{{ copy.showcaseMeta }}</span>
              </div>
            </div>
          </aside>
        </div>
      </div>

      <!-- Step 2 (or Direct Entry when Tenancy Gate is Unconfigured): Centered Redwood Card -->
      <template v-else>
      <header class="auth-topbar">
        <div class="brand">
          <span class="brand-mark" aria-hidden="true">
            <svg viewBox="0 0 24 24" fill="none">
              <path d="M12 2.75L20 7.35v9.3L12 21.25 4 16.65v-9.3L12 2.75z" stroke="currentColor" stroke-width="1.75" stroke-linejoin="round" />
              <path d="M12 12l8-4.65M12 12v9.25M12 12L4 7.35" stroke="currentColor" stroke-width="1.5" stroke-linejoin="round" opacity="0.65" />
              <circle cx="12" cy="12" r="2.2" fill="var(--rw-accent)" />
            </svg>
          </span>
          <span id="heroBrandName" class="nm">
            <strong>{{ config?.siteLogoName || 'OCI-START' }}</strong>
            <span class="nm-sep" aria-hidden="true">/</span>
            <em>{{ copy.workspace }}</em>
          </span>
        </div>

        <div class="topbar">
          <div class="lang">
            <button type="button" :class="{ active: language === 'zh' }" :aria-current="language === 'zh'" @click="changeLocale('zh')">中文</button>
            <button type="button" :class="{ active: language === 'en' }" :aria-current="language === 'en'" @click="changeLocale('en')">EN</button>
          </div>
          <button
            id="themeToggle"
            class="icon-btn"
            type="button"
            :title="theme === 'dark' ? copy.light : copy.dark"
            :aria-label="theme === 'dark' ? copy.light : copy.dark"
            @click="toggleAppearance"
          >
            <svg v-if="theme === 'dark'" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <circle cx="12" cy="12" r="4.5" />
              <path d="M12 2.5v2M12 19.5v2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M2.5 12h2M19.5 12h2M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4" />
            </svg>
            <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z" />
            </svg>
          </button>
        </div>
      </header>

      <section class="auth">
        <div class="login-card">
          <div class="card-accent-stripe" aria-hidden="true" />
          <div class="card-body">
            <div class="card-brand-kicker">
              <span>{{ copy.consoleTag }}</span>
              <span v-if="tenancyGateEnabled" class="step-badge">
                {{ copy.credentialsStepBadge }}
              </span>
            </div>

            <div class="auth-header">
              <h1 v-if="config?.allowRegister && tab === 'register'">{{ t('login.register') }}</h1>
              <h1 v-else>{{ copy.signInTitle }}</h1>
              <p v-if="config?.allowRegister && tab === 'register'" class="auth-subtitle">{{ copy.registerSubtitle }}</p>
              <p v-else class="auth-subtitle">{{ copy.signInSubtitle }}</p>
            </div>

            <div
              v-if="notice && !(loginBlocked && notice.type === 'error')"
              id="loginRedirectError"
              class="message"
              :class="`${notice.type}-message`"
              :role="notice.type === 'error' ? 'alert' : 'status'"
            >
              {{ noticeText(notice) }}
            </div>

            <div v-if="configError" class="config-error">
              <p class="message error-message" role="alert">{{ errorText(configError) }}</p>
              <button type="button" class="submit" @click="loadConfig()">{{ copy.retry }}</button>
            </div>

            <template v-else-if="config">
              <section
                v-if="loginBlocked || loginStateUnavailable"
                class="login-access-notice message error-message"
                role="alert"
                aria-labelledby="login-access-title"
              >
                <strong id="login-access-title">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <rect x="4" y="10" width="16" height="11" rx="2" />
                    <path d="M8 10V6a4 4 0 0 1 8 0v4M12 14v3" />
                  </svg>
                  <span>{{ t(loginBlocked ? 'login.blocked.title' : 'login.blocked.unavailableTitle') }}</span>
                </strong>
                <p>{{ t(loginBlocked ? 'login.blocked.reason' : 'login.blocked.unavailable') }}</p>
                <p class="login-access-hint">{{ t('login.blocked.refreshHint') }}</p>
                <button
                  id="refresh-login-status"
                  type="button"
                  :disabled="configRefreshing || busy || tenancyBusy || sending || !!oauthBusy"
                  @click="refreshLoginStatus"
                >
                  {{ configRefreshing ? copy.refreshing : t('login.blocked.refresh') }}
                </button>
              </section>

                <form v-if="securityQuestionRequired" id="securityQuestionForm" class="auth-form active" novalidate @submit.prevent="submitSecurityQuestion">
                  <div class="field form-group">
                    <label>{{ copy.securityQuestionLabel }}</label>
                    <p class="auth-subtitle" style="margin: 4px 0 8px; font-weight: 600;">{{ securityQuestionText }}</p>
                    <small v-if="securityQuestionRemaining > 0" class="auth-subtitle">{{ copy.securityQuestionRemainingPrefix }}{{ securityQuestionRemaining }}</small>
                  </div>
                  <div class="field form-group">
                    <label for="securityQuestionAnswer">{{ copy.securityAnswerLabel }}</label>
                    <div class="ctrl input-container">
                      <input
                        id="securityQuestionAnswer"
                        v-model="securityQuestionAnswer"
                        type="text"
                        name="securityQuestionAnswer"
                        class="form-control"
                        autocomplete="off"
                        maxlength="120"
                        required
                        :placeholder="copy.securityAnswerPlaceholder"
                      />
                    </div>
                  </div>
                  <button id="securityQuestionSubmitButton" type="submit" class="submit btn btn-primary" :class="{ busy: securityQuestionBusy }" :disabled="securityQuestionDisabled">
                    <span class="spin" aria-hidden="true" />
                    <span class="txt">{{ securityQuestionBusy ? copy.securityAnswerVerifying : copy.securityAnswerSubmit }}</span>
                  </button>
                </form>

                <template v-else>
                <div v-if="tenancyGateEnabled && activeTenancyLabel" id="tenancyContextBar" class="tenancy-context-bar">
                  <div class="tenancy-context-info">
                    <span class="tenancy-context-icon" aria-hidden="true">
                      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                        <path d="M3 21h18M5 21V7l8-4v18M19 21V11l-6-4" />
                      </svg>
                    </span>
                    <div class="tenancy-context-text">
                      <span class="tenancy-context-label">{{ copy.tenancyCurrentLabel }}</span>
                      <strong class="tenancy-context-value">{{ activeTenancyLabel }}</strong>
                    </div>
                  </div>
                  <button
                    id="switchTenancyBtn"
                    type="button"
                    class="tenancy-switch-btn"
                    :disabled="busy || !!oauthBusy"
                    @click="switchTenancy"
                  >
                    {{ copy.tenancySwitch }}
                  </button>
                </div>

                <div v-if="config.allowRegister" class="tab-group">
                  <button type="button" class="tab" :class="{ active: tab === 'login' }" :aria-pressed="tab === 'login'" :disabled="busy" @click="tab = 'login'">{{ t('login.title') }}</button>
                  <button type="button" class="tab" :class="{ active: tab === 'register' }" :aria-pressed="tab === 'register'" :disabled="busy" @click="tab = 'register'">{{ t('login.register') }}</button>
                </div>

                <form v-show="tab === 'login'" id="loginForm" class="auth-form active" novalidate @submit.prevent="submitLogin">
                  <div v-if="config.turnstileEnabled" id="turnstileContainer" class="turnstile-container">
                    <TurnstileChallenge
                      ref="challenge"
                      :site-key="config.turnstileSiteKey"
                      :locale="language"
                      :theme="theme"
                      :retry-label="copy.retry"
                      :failure-label="copy.challengeError"
                      @token="form.turnstileToken = $event"
                    />
                    <p v-if="!allowed" id="turnstileHint">{{ copy.challenge }}</p>
                  </div>

                  <div v-show="allowed" id="loginFormContent">
                    <div class="field form-group">
                      <label for="username">{{ t('login.username') }}</label>
                      <div class="ctrl input-container has-prefix">
                        <span class="input-icon-prefix" aria-hidden="true">
                          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                            <path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2" />
                            <circle cx="12" cy="7" r="4" />
                          </svg>
                        </span>
                        <input
                          id="username"
                          v-model="form.username"
                          type="text"
                          name="username"
                          class="form-control"
                          autocomplete="username"
                          autocapitalize="none"
                          spellcheck="false"
                          required
                          :placeholder="t('login.username.placeholder')"
                        />
                      </div>
                    </div>

                    <div class="field form-group">
                      <label for="password">{{ t('login.password') }}</label>
                      <div class="ctrl input-container password-container has-prefix">
                        <span class="input-icon-prefix" aria-hidden="true">
                          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                            <rect x="3" y="11" width="18" height="11" rx="2" ry="2" />
                            <path d="M7 11V7a5 5 0 0 1 10 0v4" />
                          </svg>
                        </span>
                        <input
                          id="password"
                          v-model="form.password"
                          :type="showPassword ? 'text' : 'password'"
                          name="password"
                          class="form-control"
                          autocomplete="current-password"
                          required
                          :placeholder="t('login.password.placeholder')"
                        />
                        <button
                          id="loginPasswordToggle"
                          type="button"
                          class="peek password-toggle"
                          aria-controls="password"
                          :aria-pressed="showPassword"
                          :aria-label="showPassword ? copy.hidePassword : copy.showPassword"
                          @click="showPassword = !showPassword"
                        >
                          <svg v-if="!showPassword" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                            <path d="M2 12s3.8-6.5 10-6.5S22 12 22 12s-3.8 6.5-10 6.5S2 12 2 12z" />
                            <circle cx="12" cy="12" r="2.8" />
                          </svg>
                          <svg v-else viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                            <path d="M17.94 17.94A10.07 10.07 0 0 1 12 20c-7 0-11-8-11-8a18.45 18.45 0 0 1 5.06-5.94M9.9 4.24A9.12 9.12 0 0 1 12 4c7 0 11 8 11 8a18.5 18.5 0 0 1-2.16 3.19m-6.72-1.07a3 3 0 1 1-4.24-4.24" />
                            <line x1="1" y1="1" x2="23" y2="23" />
                          </svg>
                        </button>
                      </div>
                    </div>

                    <div v-if="messageVisible" id="verificationGroup" class="field form-group">
                      <label for="verificationCode">{{ t('login.verify.code') }}</label>
                      <div class="verification-group">
                        <div class="verification-input has-prefix">
                          <span class="input-icon-prefix" aria-hidden="true">
                            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                              <path d="M4 4h16c1.1 0 2 .9 2 2v12c0 1.1-.9 2-2 2H4c-1.1 0-2-.9-2-2V6c0-1.1.9-2 2-2z" />
                              <polyline points="22,6 12,13 2,6" />
                            </svg>
                          </span>
                          <input
                            id="verificationCode"
                            :value="form.verificationCode"
                            type="text"
                            name="verificationCode"
                            class="form-control"
                            autocomplete="one-time-code"
                            inputmode="text"
                            autocapitalize="characters"
                            spellcheck="false"
                            pattern="[A-Z0-9]{8}"
                            minlength="8"
                            maxlength="8"
                            required
                            :placeholder="t('login.message.code.placeholder')"
                            @input="setVerificationCode"
                          />
                        </div>
                        <button
                          id="sendCodeBtn"
                          type="button"
                          class="btn btn-send-code"
                          :disabled="sending || countdown > 0 || loginDisabled"
                          @click="sendCode"
                        >
                          {{ sending ? t('login.input.sending') : countdown ? countdown + t('login.input.seconds.retry') : t('login.btn.send.code') }}
                        </button>
                      </div>
                    </div>

                    <div v-if="mfaVisible" id="mfaGroup" class="field form-group">
                      <label for="mfaCode">{{ t('login.mfa.code') }}</label>
                      <div class="ctrl input-container has-prefix">
                        <span class="input-icon-prefix" aria-hidden="true">
                          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                            <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
                          </svg>
                        </span>
                        <input
                          id="mfaCode"
                          v-model="form.mfaCode"
                          type="text"
                          name="mfaCode"
                          class="form-control"
                          autocomplete="one-time-code"
                          inputmode="numeric"
                          pattern="[0-9]{6}"
                          maxlength="6"
                          required
                          :placeholder="t('login.mfa.code.placeholder')"
                        />
                      </div>
                    </div>

                    <div v-if="config.messageEnabled && config.mfaEnabled" id="verificationChoice" class="field form-group">
                      <label>{{ t('login.verify.method') }}</label>
                      <div class="tab-group">
                        <button id="messageTab" type="button" class="tab" :class="{ active: form.method === 'message' }" :aria-pressed="form.method === 'message'" @click="changeMethod('message')">
                          <i class="i-mdi-email-outline" aria-hidden="true" />{{ t('login.verify.method.msg') }}
                        </button>
                        <button id="mfaTab" type="button" class="tab" :class="{ active: form.method === 'mfa' }" :aria-pressed="form.method === 'mfa'" @click="changeMethod('mfa')">
                          <i class="i-mdi-shield-check-outline" aria-hidden="true" />{{ t('login.verify.method.mfa') }}
                        </button>
                      </div>
                    </div>

                    <div class="aux form-meta">
                      <label class="check remember-me">
                        <input v-model="form.remember" type="checkbox" name="remember-me" value="true" />
                        <span>{{ t('login.remember.me') }}</span>
                      </label>
                    </div>

                    <button id="loginButton" type="submit" class="submit btn btn-primary" :class="{ busy }" :disabled="busy || loginDisabled">
                      <span class="spin" aria-hidden="true" />
                      <span class="txt">{{ busy ? t('login.input.login.loading') : t('login.btn.login') }}</span>
                    </button>

                    <div v-if="config.githubEnabled || config.googleEnabled" class="auth-divider">
                      <span>{{ copy.orThirdParty }}</span>
                    </div>
                    <div v-if="config.githubEnabled || config.googleEnabled" class="oauth-row">
                      <button v-if="config.githubEnabled" id="githubLoginBtn" type="button" class="btn btn-github btn-oauth" :disabled="!!oauthBusy || busy || loginDisabled" @click="oauth('github')">
                        <i class="i-mdi-github" aria-hidden="true" />
                        <span>{{ oauthBusy === 'github' ? t('login.input.step.next') : t('login.btn.github') }}</span>
                      </button>
                      <button v-if="config.googleEnabled" id="googleLoginBtn" type="button" class="btn btn-google btn-oauth" :disabled="!!oauthBusy || busy || loginDisabled" @click="oauth('google')">
                        <i class="i-mdi-google" aria-hidden="true" />
                        <span>{{ oauthBusy === 'google' ? t('login.input.step.next') : t('login.btn.google') }}</span>
                      </button>
                    </div>
                  </div>
                </form>

                <form v-if="config.allowRegister" v-show="tab === 'register'" id="registerForm" class="auth-form" novalidate @submit.prevent="submitRegistration">
                  <div class="registration-tools">
                    <p>{{ t('login.credentials.hint') }}</p>
                    <button type="button" :disabled="busy || copyingCredentials" @click="regenerateRegistration">{{ t('login.credentials.regenerate') }}</button>
                  </div>
                  <p v-if="registrationNotice" class="registration-feedback" :class="{ 'is-error': registrationNotice.type === 'error' }" role="status">{{ t(registrationNotice.key) }}</p>
                  <div class="field form-group">
                    <div class="registration-field-label">
                      <label for="registerUsername">{{ t('login.username') }}</label>
                      <button type="button" :disabled="busy || copyingCredentials || !registration.username" @click="copyRegistration('username')">{{ t('login.credentials.copyUsername') }}</button>
                    </div>
                    <div class="ctrl input-container has-prefix">
                      <span class="input-icon-prefix" aria-hidden="true">
                        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                          <path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2" />
                          <circle cx="12" cy="7" r="4" />
                        </svg>
                      </span>
                      <input
                        id="registerUsername"
                        v-model="registration.username"
                        type="text"
                        name="username"
                        class="form-control"
                        autocomplete="username"
                        autocapitalize="none"
                        spellcheck="false"
                        required
                        :aria-invalid="reservedRegistrationName"
                        :aria-describedby="reservedRegistrationName ? 'register-username-error' : undefined"
                        :placeholder="t('login.username.placeholder')"
                      />
                    </div>
                    <p v-if="reservedRegistrationName" id="register-username-error" class="registration-feedback is-error" role="alert">{{ t('login.credentials.reservedUsername') }}</p>
                  </div>
                  <div class="field form-group">
                    <div class="registration-field-label">
                      <label for="registerPassword">{{ t('login.password') }}</label>
                      <button type="button" :disabled="busy" :aria-pressed="showRegistrationPassword" @click="showRegistrationPassword = !showRegistrationPassword">{{ showRegistrationPassword ? copy.hidePassword : copy.showPassword }}</button>
                      <button type="button" :disabled="busy || copyingCredentials || !registration.password" @click="copyRegistration('password')">{{ t('login.credentials.copyPassword') }}</button>
                    </div>
                    <div class="ctrl input-container has-prefix">
                      <span class="input-icon-prefix" aria-hidden="true">
                        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                          <rect x="3" y="11" width="18" height="11" rx="2" ry="2" />
                          <path d="M7 11V7a5 5 0 0 1 10 0v4" />
                        </svg>
                      </span>
                      <input
                        id="registerPassword"
                        v-model="registration.password"
                        :type="showRegistrationPassword ? 'text' : 'password'"
                        name="password"
                        class="form-control"
                        autocomplete="new-password"
                        required
                        :placeholder="t('login.password.placeholder')"
                      />
                    </div>
                  </div>
                  <div class="field form-group">
                    <label for="confirmPassword">{{ t('login.confirm.password') }}</label>
                    <div class="ctrl input-container has-prefix">
                      <span class="input-icon-prefix" aria-hidden="true">
                        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                          <path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z" />
                          <polyline points="9 12 11 14 15 10" />
                        </svg>
                      </span>
                      <input
                        id="confirmPassword"
                        v-model="registration.confirmation"
                        type="password"
                        name="confirmPassword"
                        class="form-control"
                        autocomplete="new-password"
                        required
                        :placeholder="t('login.confirm.password.placeholder')"
                      />
                    </div>
                  </div>
                  <button type="submit" class="submit btn btn-primary" :disabled="busy || reservedRegistrationName">{{ busy ? t('login.input.sending') : t('login.register') }}</button>
                </form>
                </template>
            </template>
          </div>
        </div>
      </section>

      <footer class="authfoot">
        <a href="https://github.com/doubleDimple/oci-start" target="_blank" rel="noopener noreferrer" class="authfoot-link">
          <svg viewBox="0 0 24 24" width="14" height="14" fill="currentColor" aria-hidden="true">
            <path d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0112 6.844c.85.004 1.705.115 2.504.337 1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.019 10.019 0 0022 12.017C22 6.484 17.522 2 12 2z" />
          </svg>
          <span>doubleDimple / oci-start</span>
        </a>
        <span class="authfoot-sep" aria-hidden="true">·</span>
        <span class="authfoot-date">{{ copy.projectStartTime }}: 2025-10-01</span>
      </footer>
      </template>
    </div>
  </main>
</template>

<style lang="scss" src="./login.scss" />
