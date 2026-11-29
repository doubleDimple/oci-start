<script setup lang="ts">
import { computed, onBeforeUnmount, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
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
  abortSecurityOnboardingChecks,
} = useSecurityOnboarding()

let awaitingReturnFromSettings = false
let dismissedForCurrentLoad = false
let closingForAction = false

const isSettingsRoute = (path: string) => path === '/system/settings' || path.startsWith('/system/settings/')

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
        canAutoOpen: () => !dismissedForCurrentLoad && !isSettingsRoute(route.path),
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
    if (oldPath && isSettingsRoute(oldPath) && (awaitingReturnFromSettings || !dismissedForCurrentLoad)) {
      awaitingReturnFromSettings = false
      dismissedForCurrentLoad = false
      void refreshSecurityOnboardingStatus({
        username: props.username,
        openIfIncomplete: true,
        canAutoOpen: () => !isSettingsRoute(route.path),
      })
    }
  },
)

function goToStep(step: StepView) {
  closingForAction = true
  awaitingReturnFromSettings = true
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
  // Never permanently muted — next refresh or login reminds again until all 4 steps are done.
  dismissedForCurrentLoad = true
  awaitingReturnFromSettings = false
  visible.value = false
}

function handleDialogClose() {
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
})
</script>

<template>
  <el-dialog
    v-model="visible"
    class="sec-onboard-dialog"
    :class="`is-tone-${postureTone}`"
    width="min(620px, calc(100vw - 24px))"
    align-center
    append-to-body
    :show-close="true"
    :close-on-click-modal="allCompleted"
    :close-on-press-escape="true"
    @close="handleDialogClose"
  >
    <template #header>
      <div class="so-header" :class="`is-${postureTone}`">
        <div class="so-shield" :class="`is-${postureTone}`" aria-hidden="true">
          <i :class="shieldIcon" />
        </div>
        <div class="so-header-text">
          <div class="so-title-row">
            <h2>{{ t('securitySettings.onboarding.title') }}</h2>
            <span class="so-posture-pill" :class="`is-${postureTone}`">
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
    </template>

    <div class="so-body">
      <!-- Segmented Progress Panel -->
      <div class="so-progress-box" :class="`is-${postureTone}`">
        <div class="so-progress-top">
          <div class="so-progress-meta">
            <span class="so-progress-label">{{ t('securitySettings.onboarding.progressLabel') }}</span>
            <span class="so-progress-count" :class="`is-${postureTone}`">
              {{ t('securitySettings.onboarding.completedCount', { done: completedCount, total: totalSteps }) }}
            </span>
          </div>
          <strong class="so-progress-pct" :class="`is-${postureTone}`">{{ progressPercent }}%</strong>
        </div>

        <div class="so-segments" role="progressbar" :aria-valuenow="progressPercent" aria-valuemin="0" aria-valuemax="100">
          <div
            v-for="step in steps"
            :key="step.id"
            class="so-segment"
            :class="{ 'is-done': step.done, 'is-next': step.isNext, [`is-${postureTone}`]: true }"
          >
            <div class="so-segment-track">
              <div class="so-segment-fill" />
            </div>
            <span class="so-segment-label">
              <i v-if="step.done" class="i-mdi-check-circle" aria-hidden="true" />
              <span>{{ step.order }} {{ step.shortLabel }}</span>
            </span>
          </div>
        </div>
      </div>

      <!-- 3-Step Interactive Checklist -->
      <ol class="so-steps">
        <li
          v-for="step in steps"
          :key="step.id"
          class="so-step-card"
          :class="{ 'is-done': step.done, 'is-next': step.isNext, [`is-tone-${postureTone}`]: true }"
        >
          <div class="so-step-badge" :class="{ 'is-done': step.done, 'is-next': step.isNext, [`is-tone-${postureTone}`]: true }" aria-hidden="true">
            <i v-if="step.done" class="i-mdi-check" />
            <span v-else>{{ step.order }}</span>
          </div>

          <div class="so-step-main">
            <div class="so-step-title-row">
              <i :class="step.icon" class="so-step-icon" aria-hidden="true" />
              <h3>{{ step.title }}</h3>
              <span v-if="step.done" class="so-step-tag is-done">
                {{ t('securitySettings.onboarding.statusDone') }}
              </span>
              <span v-else-if="step.isNext" class="so-step-tag is-next" :class="`is-${postureTone}`">
                {{ t('securitySettings.onboarding.statusNext') }}
              </span>
              <span v-else class="so-step-tag is-todo">
                {{ t('securitySettings.onboarding.statusTodo') }}
              </span>
            </div>
            <p class="so-step-detail">{{ step.detail }}</p>
          </div>

          <div class="so-step-action">
            <span v-if="step.done" class="so-ready-mark">
              <i class="i-mdi-shield-check" aria-hidden="true" />
              {{ t('securitySettings.onboarding.readyLabel') }}
            </span>
            <PrimaryBtn v-else-if="step.isNext" @click="goToStep(step)">
              {{ step.actionLabel }}
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </PrimaryBtn>
            <GhostBtn v-else @click="goToStep(step)">
              {{ step.actionLabel }}
              <i class="i-mdi-arrow-right" aria-hidden="true" />
            </GhostBtn>
          </div>
        </li>
      </ol>
    </div>

    <template #footer>
      <div class="so-footer">
        <span class="so-footer-note" :class="{ 'is-done': allCompleted }">
          <i :class="allCompleted ? 'i-mdi-shield-check' : 'i-mdi-alert-circle-outline'" aria-hidden="true" />
          <span>{{ allCompleted ? t('securitySettings.onboarding.allDoneNote') : t('securitySettings.onboarding.persistNote') }}</span>
        </span>
        <div class="so-footer-actions">
          <GhostBtn :loading="checking" @click="handleManualRecheck">
            <i class="i-mdi-refresh" aria-hidden="true" />
            {{ t('securitySettings.onboarding.recheck') }}
          </GhostBtn>
          <GhostBtn v-if="!allCompleted" @click="handleLater">
            {{ t('securitySettings.onboarding.later') }}
          </GhostBtn>
          <PrimaryBtn @click="handleContinueNext">
            {{
              nextStep
                ? t('securitySettings.onboarding.continueNext', { step: nextStep.shortLabel })
                : t('securitySettings.onboarding.finish')
            }}
            <i v-if="nextStep" class="i-mdi-arrow-right" aria-hidden="true" />
          </PrimaryBtn>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<style scoped>
.so-header {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  padding-right: 24px;
}
.so-shield {
  width: 48px;
  height: 48px;
  border-radius: 12px;
  display: grid;
  place-items: center;
  flex: none;
  color: #ffffff;
}
.so-shield.is-danger {
  background: linear-gradient(135deg, #dc2626 0%, #ea580c 100%);
  box-shadow: 0 6px 18px rgba(220, 38, 38, 0.32), 0 0 0 4px rgba(220, 38, 38, 0.14);
}
.so-shield.is-warn {
  background: linear-gradient(135deg, #d97706 0%, #f59e0b 100%);
  box-shadow: 0 6px 18px rgba(217, 119, 6, 0.3), 0 0 0 4px rgba(217, 119, 6, 0.14);
}
.so-shield.is-done {
  background: linear-gradient(135deg, #16a34a 0%, #059669 100%);
  box-shadow: 0 6px 18px rgba(22, 163, 74, 0.3), 0 0 0 4px rgba(22, 163, 74, 0.15);
}
.so-shield > i {
  width: 26px;
  height: 26px;
  font-size: 26px;
}
.so-header-text {
  min-width: 0;
  flex: 1;
}
.so-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}
.so-title-row h2 {
  margin: 0;
  font-size: 17px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.35;
}
.so-subtitle {
  margin: 5px 0 0;
  font-size: 13px;
  line-height: 1.55;
  color: var(--text-secondary);
}
.so-posture-pill {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 2px 10px;
  border-radius: var(--r-pill, 999px);
  font-size: 12px;
  font-weight: 700;
}
.so-posture-pill.is-danger {
  background: rgba(220, 38, 38, 0.13);
  border: 1px solid rgba(220, 38, 38, 0.4);
  color: #dc2626;
}
.so-posture-pill.is-warn {
  background: rgba(217, 119, 6, 0.14);
  border: 1px solid rgba(217, 119, 6, 0.42);
  color: #b45309;
}
.so-posture-pill.is-done {
  background: rgba(22, 163, 74, 0.14);
  border: 1px solid rgba(22, 163, 74, 0.42);
  color: #15803d;
}
.so-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: currentColor;
}

.so-body {
  display: flex;
  flex-direction: column;
  gap: 16px;
}
.so-progress-box {
  padding: 14px 16px;
  border: 1px solid var(--border);
  border-radius: 10px;
  background: var(--bg-card-subtle);
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.so-progress-box.is-danger {
  border-color: rgba(220, 38, 38, 0.32);
  background: color-mix(in srgb, rgba(220, 38, 38, 0.06) 100%, var(--bg-card-subtle));
}
.so-progress-box.is-warn {
  border-color: rgba(217, 119, 6, 0.34);
  background: color-mix(in srgb, rgba(217, 119, 6, 0.07) 100%, var(--bg-card-subtle));
}
.so-progress-box.is-done {
  border-color: rgba(22, 163, 74, 0.38);
  background: color-mix(in srgb, rgba(22, 163, 74, 0.08) 100%, var(--bg-card-subtle));
}
.so-progress-top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
}
.so-progress-meta {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.so-progress-label {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-primary);
}
.so-progress-count {
  font-size: 12px;
  font-weight: 600;
  padding: 1px 9px;
  border-radius: var(--r-pill, 999px);
  background: var(--bg-card);
  border: 1px solid var(--border);
  color: var(--text-secondary);
}
.so-progress-count.is-danger {
  border-color: rgba(220, 38, 38, 0.35);
  color: #dc2626;
}
.so-progress-count.is-warn {
  border-color: rgba(217, 119, 6, 0.35);
  color: #b45309;
}
.so-progress-count.is-done {
  border-color: rgba(22, 163, 74, 0.4);
  color: #15803d;
}
.so-progress-pct {
  font-family: var(--mono);
  font-size: 21px;
  font-weight: 800;
  font-variant-numeric: tabular-nums;
  line-height: 1;
}
.so-progress-pct.is-danger {
  color: #dc2626;
}
.so-progress-pct.is-warn {
  color: #d97706;
}
.so-progress-pct.is-done {
  color: #16a34a;
}

.so-segments {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.so-segment {
  display: flex;
  flex-direction: column;
  gap: 6px;
  min-width: 0;
}
.so-segment-track {
  height: 8px;
  border-radius: 999px;
  background: color-mix(in srgb, var(--border) 75%, transparent);
  overflow: hidden;
}
.so-segment-fill {
  height: 100%;
  width: 0%;
  border-radius: inherit;
  transition: width 280ms ease, background-color 220ms ease;
}
.so-segment.is-done .so-segment-fill {
  width: 100%;
  background: linear-gradient(90deg, #16a34a, #10b981);
}
.so-segment.is-next.is-danger .so-segment-fill {
  width: 38%;
  background: linear-gradient(90deg, #dc2626, #f97316);
}
.so-segment.is-next.is-warn .so-segment-fill {
  width: 45%;
  background: linear-gradient(90deg, #d97706, #f59e0b);
}
.so-segment-label {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11.5px;
  font-weight: 600;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.so-segment.is-done .so-segment-label {
  color: #16a34a;
}
.so-segment.is-next.is-danger .so-segment-label {
  color: #dc2626;
}
.so-segment.is-next.is-warn .so-segment-label {
  color: #d97706;
}
.so-segment-label > i {
  width: 13px;
  height: 13px;
  font-size: 13px;
  flex: none;
}

.so-steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.so-step-card {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 14px 16px;
  border-radius: 10px;
  border: 1px solid var(--border);
  background: var(--bg-card);
  transition: border-color 160ms ease, background-color 160ms ease;
}
.so-step-card.is-next.is-tone-danger {
  border-color: rgba(220, 38, 38, 0.55);
  background: color-mix(in srgb, rgba(220, 38, 38, 0.05) 100%, var(--bg-card));
}
.so-step-card.is-next.is-tone-warn {
  border-color: rgba(217, 119, 6, 0.55);
  background: color-mix(in srgb, rgba(217, 119, 6, 0.06) 100%, var(--bg-card));
}
.so-step-card.is-done {
  background: color-mix(in srgb, rgba(22, 163, 74, 0.05) 100%, var(--bg-card-subtle));
  border-color: rgba(22, 163, 74, 0.38);
}

.so-step-badge {
  width: 32px;
  height: 32px;
  border-radius: 50%;
  display: grid;
  place-items: center;
  flex: none;
  font-family: var(--mono);
  font-size: 12.5px;
  font-weight: 700;
  border: 1.5px solid var(--border-strong);
  background: var(--bg-card);
  color: var(--text-secondary);
}
.so-step-badge.is-next.is-tone-danger {
  border-color: #dc2626;
  background: #dc2626;
  color: #ffffff;
}
.so-step-badge.is-next.is-tone-warn {
  border-color: #d97706;
  background: #d97706;
  color: #ffffff;
}
.so-step-badge.is-done {
  border-color: #16a34a;
  background: #16a34a;
  color: #ffffff;
}
.so-step-badge > i {
  width: 17px;
  height: 17px;
  font-size: 17px;
}

.so-step-main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}
.so-step-title-row {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}
.so-step-icon {
  width: 16px;
  height: 16px;
  font-size: 16px;
  color: var(--text-muted);
  flex: none;
}
.so-step-card.is-next.is-tone-danger .so-step-icon {
  color: #dc2626;
}
.so-step-card.is-next.is-tone-warn .so-step-icon {
  color: #d97706;
}
.so-step-card.is-done .so-step-icon {
  color: #16a34a;
}
.so-step-title-row h3 {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
}
.so-step-tag {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: var(--r-pill, 999px);
}
.so-step-tag.is-done {
  background: rgba(22, 163, 74, 0.14);
  color: #15803d;
}
.so-step-tag.is-next.is-danger {
  background: rgba(220, 38, 38, 0.14);
  color: #dc2626;
}
.so-step-tag.is-next.is-warn {
  background: rgba(217, 119, 6, 0.15);
  color: #b45309;
}
.so-step-tag.is-todo {
  background: rgba(217, 119, 6, 0.12);
  color: #b45309;
}
.so-step-detail {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.5;
  color: var(--text-secondary);
  overflow-wrap: anywhere;
}

.so-step-action {
  flex: none;
}
.so-ready-mark {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 12.5px;
  font-weight: 700;
  color: #16a34a;
  padding: 4px 10px;
  border-radius: var(--r-pill, 999px);
  background: rgba(22, 163, 74, 0.11);
}
.so-ready-mark > i {
  width: 16px;
  height: 16px;
  font-size: 16px;
}

.so-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}
.so-footer-note {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 500;
  color: #b45309;
}
.so-footer-note.is-done {
  color: #16a34a;
  font-weight: 600;
}
.so-footer-note > i {
  width: 15px;
  height: 15px;
  font-size: 15px;
  flex: none;
}
.so-footer-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-left: auto;
}

@media (max-width: 600px) {
  .so-segments {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
  .so-step-card {
    flex-direction: column;
    align-items: stretch;
    gap: 10px;
  }
  .so-step-badge {
    display: none;
  }
  .so-step-action {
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
.sec-onboard-dialog {
  max-width: calc(100vw - 24px);
  border: 1.5px solid var(--border);
  border-radius: var(--r-card, 14px);
  background: var(--bg-card);
  font-family: var(--sans);
  overflow: hidden;
  --el-dialog-bg-color: var(--bg-card);
  --el-text-color-primary: var(--text-primary);
  --el-text-color-regular: var(--text-primary);
}
.sec-onboard-dialog.is-tone-danger {
  border-color: rgba(220, 38, 38, 0.55);
  box-shadow: 0 22px 50px rgba(0, 0, 0, 0.2), 0 0 0 1px rgba(220, 38, 38, 0.18);
}
.sec-onboard-dialog.is-tone-danger::before {
  content: '';
  display: block;
  height: 4px;
  background: linear-gradient(90deg, #dc2626 0%, #f97316 100%);
}
.sec-onboard-dialog.is-tone-warn {
  border-color: rgba(217, 119, 6, 0.55);
  box-shadow: 0 22px 50px rgba(0, 0, 0, 0.18), 0 0 0 1px rgba(217, 119, 6, 0.18);
}
.sec-onboard-dialog.is-tone-warn::before {
  content: '';
  display: block;
  height: 4px;
  background: linear-gradient(90deg, #d97706 0%, #f59e0b 100%);
}
.sec-onboard-dialog.is-tone-done {
  border-color: rgba(22, 163, 74, 0.55);
  box-shadow: 0 22px 50px rgba(0, 0, 0, 0.16), 0 0 0 1px rgba(22, 163, 74, 0.18);
}
.sec-onboard-dialog.is-tone-done::before {
  content: '';
  display: block;
  height: 4px;
  background: linear-gradient(90deg, #16a34a 0%, #10b981 100%);
}
.sec-onboard-dialog .el-dialog__header {
  margin-right: 0;
  padding: 20px 22px 15px;
  border-bottom: 1px solid var(--border);
}
.sec-onboard-dialog.is-tone-danger .el-dialog__header {
  background: linear-gradient(180deg, rgba(220, 38, 38, 0.08) 0%, transparent 100%);
}
.sec-onboard-dialog.is-tone-warn .el-dialog__header {
  background: linear-gradient(180deg, rgba(217, 119, 6, 0.09) 0%, transparent 100%);
}
.sec-onboard-dialog.is-tone-done .el-dialog__header {
  background: linear-gradient(180deg, rgba(22, 163, 74, 0.09) 0%, transparent 100%);
}
.sec-onboard-dialog .el-dialog__headerbtn {
  top: 16px;
  right: 16px;
}
.sec-onboard-dialog .el-dialog__body {
  padding: 18px 22px;
}
.sec-onboard-dialog .el-dialog__footer {
  padding: 14px 22px 18px;
  border-top: 1px solid var(--border);
}
.sec-onboard-dialog .btn {
  min-height: 32px;
  padding: 5px 12px;
  font-size: var(--font-size-secondary, 13px);
}
.sec-onboard-dialog .btn i {
  width: 15px;
  height: 15px;
  font-size: 15px;
}
.rw-shield-done {
  color: #16a34a !important;
}
.rw-shield-warn {
  color: #d97706 !important;
}
.rw-shield-danger {
  color: #dc2626 !important;
}
.rw-onboard-pill {
  font-family: var(--mono);
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 999px;
  line-height: 1.4;
}
.rw-menu-pill {
  margin-left: auto;
  margin-inline-start: 10px;
}
.rw-onboard-pill.is-done {
  background: rgba(22, 163, 74, 0.14);
  color: #15803d;
}
.rw-onboard-pill.is-warn {
  background: rgba(217, 119, 6, 0.15);
  color: #b45309;
}
.rw-onboard-pill.is-danger {
  background: rgba(220, 38, 38, 0.14);
  color: #dc2626;
}
</style>
