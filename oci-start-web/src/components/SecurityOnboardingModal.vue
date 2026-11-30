<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { navigateWithFeedback } from '@/utils/navigation'
import { useSecurityOnboarding } from '@/composables/useSecurityOnboarding'

type OnboardingStepId = 'account' | 'tenancy' | 'vault' | 'ipWhitelist'

interface StepView {
  id: OnboardingStepId
  order: string
  icon: string
  done: boolean
  isNext: boolean
  title: string
  shortLabel: string
  detail: string
  actionLabel: string
  route: string
}

const props = defineProps<{
  username: string
  ready: boolean
}>()

const { t } = useI18n()
const route = useRoute()
const router = useRouter()

const {
  visible,
  checking,
  checkedOnce,
  muted,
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
  refreshSecurityOnboardingStatus,
  setSecurityOnboardingUsername,
  setSecurityOnboardingMuted,
  abortSecurityOnboardingChecks,
} = useSecurityOnboarding()

const dialogRef = ref<HTMLDialogElement | null>(null)
let awaitingReturnFromSettings = false
let dismissedForCurrentLoad = false
let closingForAction = false

const isSettingsRoute = (path: string) => path === '/system/settings' || path.startsWith('/system/settings/')

const dontRemindChecked = computed({
  get: () => muted.value,
  set: (val: boolean) => {
    setSecurityOnboardingMuted(val)
    if (val) {
      ElMessage.info(t('securitySettings.onboarding.mutedNote'))
    }
  },
})

const firstIncompleteId = computed<OnboardingStepId | null>(() => {
  if (!accountHardened.value) return 'account'
  if (!tenancyConfigured.value) return 'tenancy'
  if (!vaultEnabled.value) return 'vault'
  if (!ipWhitelistEnabled.value) return 'ipWhitelist'
  return null
})

const steps = computed<StepView[]>(() => [
  {
    id: 'account',
    order: '01',
    icon: 'i-mdi-account-key-outline',
    done: accountHardened.value,
    isNext: firstIncompleteId.value === 'account',
    title: t('securitySettings.onboarding.steps.account.title'),
    shortLabel: t('securitySettings.onboarding.steps.account.short'),
    detail: accountHardened.value
      ? t('securitySettings.onboarding.steps.account.doneDetail', { username: props.username })
      : t('securitySettings.onboarding.steps.account.todoDetail', { username: props.username || 'admin' }),
    actionLabel: t('securitySettings.onboarding.steps.account.action'),
    route: '/system/settings?section=account',
  },
  {
    id: 'tenancy',
    order: '02',
    icon: 'i-mdi-domain',
    done: tenancyConfigured.value,
    isNext: firstIncompleteId.value === 'tenancy',
    title: t('securitySettings.onboarding.steps.tenancy.title'),
    shortLabel: t('securitySettings.onboarding.steps.tenancy.short'),
    detail: tenancyConfigured.value
      ? t('securitySettings.onboarding.steps.tenancy.doneDetail')
      : t('securitySettings.onboarding.steps.tenancy.todoDetail'),
    actionLabel: t('securitySettings.onboarding.steps.tenancy.action'),
    route: '/system/settings?section=tenancy',
  },
  {
    id: 'vault',
    order: '03',
    icon: 'i-mdi-lock-outline',
    done: vaultEnabled.value,
    isNext: firstIncompleteId.value === 'vault',
    title: t('securitySettings.onboarding.steps.vault.title'),
    shortLabel: t('securitySettings.onboarding.steps.vault.short'),
    detail: vaultEnabled.value
      ? t('securitySettings.onboarding.steps.vault.doneDetail')
      : t('securitySettings.onboarding.steps.vault.todoDetail'),
    actionLabel: t('securitySettings.onboarding.steps.vault.action'),
    route: '/system/settings?section=vault',
  },
  {
    id: 'ipWhitelist',
    order: '04',
    icon: 'i-mdi-ip-network-outline',
    done: ipWhitelistEnabled.value,
    isNext: firstIncompleteId.value === 'ipWhitelist',
    title: t('securitySettings.onboarding.steps.ipWhitelist.title'),
    shortLabel: t('securitySettings.onboarding.steps.ipWhitelist.short'),
    detail: ipWhitelistEnabled.value
      ? t('securitySettings.onboarding.steps.ipWhitelist.doneDetail')
      : t('securitySettings.onboarding.steps.ipWhitelist.todoDetail'),
    actionLabel: t('securitySettings.onboarding.steps.ipWhitelist.action'),
    route: '/system/settings?section=ipWhitelist',
  },
])

const nextStep = computed<StepView | null>(() => {
  return steps.value.find(s => !s.done) ?? null
})

watch(visible, async open => {
  await nextTick()
  const el = dialogRef.value
  if (!el) return
  if (open) {
    if (!el.open && typeof el.showModal === 'function') {
      el.showModal()
    }
  } else if (el.open) {
    el.close()
  }
}, { immediate: true })

watch(
  [() => props.username, () => props.ready],
  ([username, ready]) => {
    setSecurityOnboardingUsername(username || '')
    if (!ready || !username) {
      visible.value = false
      return
    }
    if (!checkedOnce.value) {
      void refreshSecurityOnboardingStatus({
        username,
        openIfIncomplete: true,
        canAutoOpen: () => !muted.value && !dismissedForCurrentLoad && !isSettingsRoute(route.path),
      })
    }
  },
  { immediate: true },
)

watch(
  () => route.path,
  (newPath, oldPath) => {
    if (!props.ready || !props.username) return
    if (isSettingsRoute(newPath)) {
      if (visible.value && !allCompleted.value) {
        closingForAction = true
        visible.value = false
        awaitingReturnFromSettings = true
      }
      return
    }
    if (oldPath && isSettingsRoute(oldPath) && !muted.value && (awaitingReturnFromSettings || !dismissedForCurrentLoad)) {
      awaitingReturnFromSettings = false
      dismissedForCurrentLoad = false
      void refreshSecurityOnboardingStatus({
        username: props.username,
        openIfIncomplete: true,
        canAutoOpen: () => !muted.value && !isSettingsRoute(route.path),
      })
    }
  },
)

function goToStep(step: StepView) {
  closingForAction = true
  awaitingReturnFromSettings = !muted.value
  visible.value = false
  void navigateWithFeedback(router, step.route)
}

function handleContinueNext() {
  if (nextStep.value) {
    goToStep(nextStep.value)
  } else {
    closingForAction = true
    visible.value = false
  }
}

function handleLater() {
  dismissedForCurrentLoad = true
  awaitingReturnFromSettings = false
  visible.value = false
}

function handleNativeClose() {
  const el = dialogRef.value
  if (el) {
    el.returnValue = ''
  }
  if (closingForAction) {
    closingForAction = false
    return
  }
  handleLater()
}

function handleManualRecheck() {
  void refreshSecurityOnboardingStatus({ username: props.username, openIfIncomplete: false })
}

onBeforeUnmount(() => {
  abortSecurityOnboardingChecks()
  if (dialogRef.value?.open) {
    dialogRef.value.close()
  }
})
</script>

<template>
  <dialog
    ref="dialogRef"
    class="rw-sec-dialog"
    aria-labelledby="so-dialog-title"
    :closedby="allCompleted ? 'any' : 'closerequest'"
    @close="handleNativeClose"
  >
    <header class="so-header">
      <div class="so-header-lead">
        <div class="so-icon-box" :class="`is-${postureTone}`" aria-hidden="true">
          <i :class="shieldIcon" />
        </div>
        <div class="so-header-copy">
          <div class="so-title-row">
            <h1 id="so-dialog-title">{{ t('securitySettings.onboarding.title') }}</h1>
            <span class="so-status-pill" :class="`is-${postureTone}`">
              <span class="so-dot" aria-hidden="true" />
              {{
                allCompleted
                  ? t('securitySettings.onboarding.postureDone')
                  : completedCount > 0
                    ? t('securitySettings.onboarding.postureProgress')
                    : t('securitySettings.onboarding.postureWarn')
              }}
            </span>
          </div>
          <p class="so-subtitle">{{ t('securitySettings.onboarding.subtitle') }}</p>
        </div>
      </div>

      <button
        type="button"
        class="so-close-btn"
        :aria-label="t('securitySettings.close')"
        @click="handleLater"
      >
        <i class="i-mdi-close" aria-hidden="true" />
      </button>
    </header>

    <div class="so-body">
      <!-- Clean Redwood Linear Progress Strip -->
      <div class="so-progress-strip">
        <div class="so-progress-row">
          <span class="so-progress-label">{{ t('securitySettings.onboarding.progressLabel') }}</span>
          <span class="so-progress-meta rw-mono">
            {{ t('securitySettings.onboarding.completedCount', { done: completedCount, total: totalSteps }) }}
            <span class="so-progress-sep">·</span>
            {{ progressPercent }}%
          </span>
        </div>
        <div
          class="so-progress-track"
          role="progressbar"
          :aria-valuenow="progressPercent"
          aria-valuemin="0"
          aria-valuemax="100"
        >
          <div
            class="so-progress-fill"
            :class="{ 'is-done': allCompleted }"
            :style="{ width: `${progressPercent}%` }"
          />
        </div>
      </div>

      <!-- Structured 4-Row Checklist Panel -->
      <ol class="so-checklist">
        <li
          v-for="step in steps"
          :key="step.id"
          class="so-step-row"
          :class="{ 'is-done': step.done, 'is-next': step.isNext }"
        >
          <div
            class="so-step-num"
            :class="{ 'is-done': step.done, 'is-next': step.isNext }"
            aria-hidden="true"
          >
            <i v-if="step.done" class="i-mdi-check" />
            <span v-else>{{ step.order }}</span>
          </div>

          <div class="so-step-copy">
            <div class="so-step-head">
              <h2>{{ step.title }}</h2>
              <span v-if="step.done" class="so-tag is-done">
                {{ t('securitySettings.onboarding.statusDone') }}
              </span>
              <span v-else-if="step.isNext" class="so-tag is-next">
                {{ t('securitySettings.onboarding.statusNext') }}
              </span>
              <span v-else class="so-tag is-todo">
                {{ t('securitySettings.onboarding.statusTodo') }}
              </span>
            </div>
            <p class="so-step-desc">{{ step.detail }}</p>
          </div>

          <div class="so-step-act">
            <span v-if="step.done" class="so-done-text">
              <i class="i-mdi-check-circle-outline" aria-hidden="true" />
              {{ t('securitySettings.onboarding.readyLabel') }}
            </span>
            <button
              v-else-if="step.isNext"
              type="button"
              class="so-btn so-btn-primary"
              autofocus
              @click="goToStep(step)"
            >
              <span>{{ step.actionLabel }}</span>
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </button>
            <button
              v-else
              type="button"
              class="so-btn"
              @click="goToStep(step)"
            >
              <span>{{ step.actionLabel }}</span>
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </button>
          </div>
        </li>
      </ol>
    </div>

    <footer class="so-footer">
      <div class="so-footer-left">
        <label v-if="!allCompleted" class="so-mute-check">
          <input v-model="dontRemindChecked" type="checkbox" />
          <span>{{ t('securitySettings.onboarding.dontRemind') }}</span>
        </label>
        <span v-else class="so-done-note">
          <i class="i-mdi-check-circle-outline" aria-hidden="true" />
          <span>{{ t('securitySettings.onboarding.allDoneNote') }}</span>
        </span>
      </div>

      <div class="so-footer-actions">
        <button type="button" class="so-btn" :disabled="checking" @click="handleManualRecheck">
          <i class="i-mdi-refresh" :class="{ 'so-spin': checking }" aria-hidden="true" />
          <span>{{ t('securitySettings.onboarding.recheck') }}</span>
        </button>
        <button v-if="!allCompleted" type="button" class="so-btn" @click="handleLater">
          {{ t('securitySettings.onboarding.later') }}
        </button>
        <button type="button" class="so-btn so-btn-primary" @click="handleContinueNext">
          <span>
            {{
              nextStep
                ? t('securitySettings.onboarding.continueNext', { step: nextStep.shortLabel })
                : t('securitySettings.onboarding.finish')
            }}
          </span>
          <i v-if="nextStep" class="i-mdi-arrow-right" aria-hidden="true" />
        </button>
      </div>
    </footer>
  </dialog>
</template>

<style scoped>
.rw-sec-dialog {
  padding: 0;
  margin: auto;
  width: min(640px, calc(100vw - 24px));
  max-height: calc(100dvh - 32px);
  border: 1px solid var(--rw-border, var(--border, #dfddd9));
  border-radius: 4px;
  background: var(--rw-surface, var(--bg-card, #ffffff));
  color: var(--rw-text, var(--text-primary, #161513));
  font-family: var(--sans);
  box-shadow: var(--rw-shadow-pop, 0 12px 34px rgba(22, 21, 19, 0.18));
  overflow: hidden;
}

.rw-sec-dialog[open] {
  display: flex;
  flex-direction: column;
}

.rw-sec-dialog:modal {
  overscroll-behavior: contain;
}

.rw-sec-dialog::backdrop {
  background: rgba(22, 21, 19, 0.48);
  overflow: hidden;
  overscroll-behavior: contain;
}

/* Header */
.so-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 20px 16px;
  border-bottom: 1px solid var(--rw-divider, var(--border, #eae7e2));
  background: var(--rw-banner, var(--bg-card-subtle, #fbf9f8));
}

.so-header-lead {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  min-width: 0;
  flex: 1;
}

.so-icon-box {
  width: 34px;
  height: 34px;
  border-radius: 4px;
  border: 1px solid var(--rw-border, var(--border, #dfddd9));
  background: var(--rw-surface, var(--bg-card, #ffffff));
  color: var(--rw-pine, var(--brand, #00688c));
  display: grid;
  place-items: center;
  flex: none;
  margin-top: 1px;
}

.so-icon-box.is-done {
  color: var(--rw-ok, #246b5a);
  background: var(--rw-ok-bg, #e7f4f0);
  border-color: rgba(36, 107, 90, 0.25);
}

.so-icon-box.is-warn {
  color: var(--rw-warn, #9a5b00);
  background: var(--rw-warn-bg, #fdf3e3);
  border-color: rgba(154, 91, 0, 0.24);
}

.so-icon-box.is-danger {
  color: var(--rw-danger, #b3261e);
  background: var(--rw-danger-bg, #fceceb);
  border-color: rgba(179, 38, 30, 0.24);
}

.so-icon-box > i {
  font-size: 19px;
}

.so-header-copy {
  min-width: 0;
  flex: 1;
}

.so-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.so-title-row h1 {
  margin: 0;
  font-size: 16.5px;
  font-weight: 600;
  line-height: 1.35;
  color: var(--rw-text, var(--text-primary, #161513));
}

.so-subtitle {
  margin: 4px 0 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
}

.so-status-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 8px;
  border-radius: 3px;
  font-size: 11.5px;
  font-weight: 600;
  border: 1px solid var(--rw-border, var(--border, #dfddd9));
  background: var(--rw-surface, var(--bg-card, #ffffff));
  color: var(--rw-text-2, var(--text-secondary, #4a4540));
}

.so-status-pill.is-done {
  background: var(--rw-ok-bg, #e7f4f0);
  border-color: rgba(36, 107, 90, 0.28);
  color: var(--rw-ok, #246b5a);
}

.so-status-pill.is-warn {
  background: var(--rw-warn-bg, #fdf3e3);
  border-color: rgba(154, 91, 0, 0.28);
  color: var(--rw-warn, #9a5b00);
}

.so-status-pill.is-danger {
  background: var(--rw-danger-bg, #fceceb);
  border-color: rgba(179, 38, 30, 0.28);
  color: var(--rw-danger, #b3261e);
}

.so-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.so-close-btn {
  width: 28px;
  height: 28px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
  display: grid;
  place-items: center;
  cursor: pointer;
  flex: none;
}

.so-close-btn:hover {
  background: var(--rw-surface-hover, var(--bg-hover, #e5e2dc));
  color: var(--rw-text, var(--text-primary, #161513));
}

.so-close-btn > i {
  font-size: 18px;
}

/* Body */
.so-body {
  padding: 16px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  overflow-y: auto;
  min-height: 0;
}

.so-progress-strip {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.so-progress-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  font-size: 12.5px;
}

.so-progress-label {
  font-weight: 600;
  color: var(--rw-text-2, var(--text-secondary, #4a4540));
}

.so-progress-meta {
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
  font-variant-numeric: tabular-nums;
}

.so-progress-sep {
  margin: 0 4px;
  opacity: 0.55;
}

.so-progress-track {
  height: 4px;
  border-radius: 2px;
  background: var(--rw-surface-subtle, var(--border, #eceae6));
  overflow: hidden;
}

.so-progress-fill {
  height: 100%;
  border-radius: inherit;
  background: var(--rw-pine, var(--brand, #00688c));
  transition: width 220ms ease;
}

.so-progress-fill.is-done {
  background: var(--rw-ok, #246b5a);
}

/* Structured Checklist */
.so-checklist {
  list-style: none;
  margin: 0;
  padding: 0;
  border: 1px solid var(--rw-border, var(--border, #dfddd9));
  border-radius: 4px;
  background: var(--rw-surface, var(--bg-card, #ffffff));
  overflow: hidden;
}

.so-step-row {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 13px 14px;
  border-bottom: 1px solid var(--rw-divider, var(--border, #eae7e2));
  transition: background-color 140ms ease;
}

.so-step-row:last-child {
  border-bottom: 0;
}

.so-step-row.is-next {
  background: var(--rw-banner, var(--bg-card-subtle, #fbf9f8));
}

.so-step-num {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  border: 1px solid var(--rw-border-strong, var(--border, #b7b2aa));
  background: var(--rw-surface, var(--bg-card, #ffffff));
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
  display: grid;
  place-items: center;
  flex: none;
  font-family: var(--mono);
  font-size: 11px;
  font-weight: 700;
}

.so-step-num.is-next {
  border-color: var(--rw-pine, var(--brand, #00688c));
  background: var(--rw-pine-bg, #e7f3f7);
  color: var(--rw-pine, var(--brand, #00688c));
}

.so-step-num.is-done {
  border-color: var(--rw-ok, #246b5a);
  background: var(--rw-ok, #246b5a);
  color: #ffffff;
}

.so-step-num > i {
  font-size: 14px;
}

.so-step-copy {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.so-step-head {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.so-step-head h2 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--rw-text, var(--text-primary, #161513));
}

.so-step-row.is-done .so-step-head h2 {
  color: var(--rw-text-2, var(--text-secondary, #4a4540));
}

.so-tag {
  display: inline-flex;
  align-items: center;
  padding: 1px 6px;
  border-radius: 3px;
  font-size: 11px;
  font-weight: 600;
}

.so-tag.is-done {
  background: var(--rw-ok-bg, #e7f4f0);
  color: var(--rw-ok, #246b5a);
}

.so-tag.is-next {
  background: var(--rw-pine-bg, #e7f3f7);
  color: var(--rw-pine, var(--brand, #00688c));
}

.so-tag.is-todo {
  background: var(--rw-surface-subtle, var(--bg-card-subtle, #eceae6));
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
}

.so-step-desc {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.48;
  color: var(--rw-text-muted, var(--text-secondary, #6d665f));
  overflow-wrap: anywhere;
}

.so-step-act {
  flex: none;
}

.so-done-text {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-ok, #246b5a);
  white-space: nowrap;
}

.so-done-text > i {
  font-size: 15px;
}

/* Footer */
.so-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 12px 20px;
  border-top: 1px solid var(--rw-divider, var(--border, #eae7e2));
  background: var(--rw-banner, var(--bg-card-subtle, #fbf9f8));
}

.so-footer-left {
  display: flex;
  align-items: center;
}

.so-mute-check {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  color: var(--rw-text-2, var(--text-secondary, #4a4540));
  cursor: pointer;
  user-select: none;
}

.so-mute-check input {
  width: 14px;
  height: 14px;
  accent-color: var(--rw-pine, var(--brand, #00688c));
  cursor: pointer;
}

.so-done-note {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--rw-ok, #246b5a);
}

.so-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto;
}

/* Redwood Buttons */
.so-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  height: 31px;
  padding: 0 12px;
  border: 1px solid var(--rw-border-strong, var(--border, #b7b2aa));
  border-radius: 4px;
  background: var(--rw-surface, var(--bg-card, #ffffff));
  color: var(--rw-text, var(--text-primary, #161513));
  font: inherit;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  transition: background-color 120ms ease, border-color 120ms ease;
}

.so-btn:hover:not(:disabled) {
  background: var(--rw-surface-hover, var(--bg-hover, #eceae6));
  border-color: var(--rw-text-2, var(--text-secondary, #4a4540));
}

.so-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.so-btn-primary {
  background: var(--rw-pine, var(--brand, #00688c));
  border-color: var(--rw-pine, var(--brand, #00688c));
  color: #ffffff;
}

.so-btn-primary:hover:not(:disabled) {
  background: var(--rw-pine-hover, var(--brand-hover, #004f6b));
  border-color: var(--rw-pine-hover, var(--brand-hover, #004f6b));
  color: #ffffff;
}

.so-btn > i {
  font-size: 15px;
}

.rw-mono {
  font-family: var(--mono, ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace);
}

.so-spin {
  animation: so-spin-rot 0.9s linear infinite;
}

@keyframes so-spin-rot {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}

@media (max-width: 600px) {
  .so-step-row {
    flex-direction: column;
    align-items: stretch;
    gap: 8px;
  }
  .so-step-num {
    display: none;
  }
  .so-step-act {
    display: flex;
    justify-content: flex-end;
  }
  .so-footer {
    flex-direction: column;
    align-items: stretch;
  }
  .so-footer-actions {
    margin-left: 0;
    justify-content: flex-end;
  }
}
</style>

<style>
/* Shared Redwood Topbar / Sidebar Security Status Indicators */
.rw-shield-done {
  color: var(--rw-ok, #246b5a) !important;
}
.rw-shield-warn {
  color: var(--rw-warn, #9a5b00) !important;
}
.rw-shield-danger {
  color: var(--rw-danger, #b3261e) !important;
}
.rw-onboard-pill {
  font-family: var(--mono);
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 3px;
  line-height: 1.4;
}
.rw-menu-pill {
  margin-left: auto;
  margin-inline-start: 10px;
}
.rw-onboard-pill.is-done {
  background: var(--rw-ok-bg, #e7f4f0);
  color: var(--rw-ok, #246b5a);
}
.rw-onboard-pill.is-warn {
  background: var(--rw-warn-bg, #fdf3e3);
  color: var(--rw-warn, #9a5b00);
}
.rw-onboard-pill.is-danger {
  background: var(--rw-danger-bg, #fceceb);
  color: var(--rw-danger, #b3261e);
}
</style>
