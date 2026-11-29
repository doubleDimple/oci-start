<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import { loadLoginTenancyGateStatus } from '@/api/securitySettings'
import { navigateWithFeedback } from '@/utils/navigation'

const DISMISS_STORAGE_KEY = 'oci_tenancy_gate_prompt_dismissed'

const props = defineProps<{ username: string; ready: boolean }>()
const { t } = useI18n()
const router = useRouter()

const visible = ref(false)
const dontRemindAgain = ref(false)
let checkedForSession = false
let requestController: AbortController | undefined

function isPermanentlyDismissed(): boolean {
  try {
    return localStorage.getItem(DISMISS_STORAGE_KEY) === 'true'
  } catch {
    return false
  }
}

function persistDismissIfChecked() {
  if (!dontRemindAgain.value) return
  try {
    localStorage.setItem(DISMISS_STORAGE_KEY, 'true')
  } catch {
    // Ignore storage errors in restricted environments.
  }
}

async function checkTenancyGateStatus() {
  if (checkedForSession || isPermanentlyDismissed()) return
  checkedForSession = true
  requestController?.abort()
  const controller = new AbortController()
  requestController = controller
  try {
    const configured = await loadLoginTenancyGateStatus(controller.signal)
    if (controller.signal.aborted) return
    if (!configured && !isPermanentlyDismissed()) {
      dontRemindAgain.value = false
      visible.value = true
    }
  } catch {
    // Allow retry on next session if request failed transiently.
    checkedForSession = false
  }
}

watch(
  [() => props.username, () => props.ready],
  ([username, ready]) => {
    if (!ready || !username) {
      visible.value = false
      return
    }
    void checkTenancyGateStatus()
  },
  { immediate: true },
)

function handleDismiss() {
  persistDismissIfChecked()
  visible.value = false
}

function handleConfigureNow() {
  persistDismissIfChecked()
  visible.value = false
  void navigateWithFeedback(router, '/system/settings?section=tenancy')
}

onBeforeUnmount(() => {
  requestController?.abort()
})
</script>

<template>
  <el-dialog
    v-model="visible"
    :title="t('securitySettings.tenancyPrompt.title')"
    width="min(480px, calc(100vw - 24px))"
    align-center
    append-to-body
    :show-close="true"
    :close-on-click-modal="true"
    :close-on-press-escape="true"
    @close="persistDismissIfChecked"
  >
    <div class="tenancy-prompt-body">
      <div class="tenancy-prompt-lead">
        <span class="tenancy-prompt-icon" aria-hidden="true">
          <i class="i-mdi-domain" />
        </span>
        <p class="tenancy-prompt-message">{{ t('securitySettings.tenancyPrompt.message') }}</p>
      </div>
      <p class="tenancy-prompt-hint">{{ t('securitySettings.tenancyPrompt.hint') }}</p>
      <label class="tenancy-prompt-check">
        <input v-model="dontRemindAgain" type="checkbox" />
        <span>{{ t('securitySettings.tenancyPrompt.dontRemind') }}</span>
      </label>
    </div>
    <template #footer>
      <el-button @click="handleDismiss">{{ t('securitySettings.tenancyPrompt.dismiss') }}</el-button>
      <el-button type="primary" @click="handleConfigureNow">{{ t('securitySettings.tenancyPrompt.configure') }}</el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.tenancy-prompt-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
}
.tenancy-prompt-lead {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}
.tenancy-prompt-icon {
  display: grid;
  place-items: center;
  width: 36px;
  height: 36px;
  border-radius: 8px;
  background: var(--brand-subtle, rgba(0, 104, 140, 0.1));
  color: var(--brand, #00688c);
  flex: none;
}
.tenancy-prompt-icon > i {
  font-size: 20px;
}
.tenancy-prompt-message {
  margin: 0;
  line-height: 1.65;
  color: var(--text-primary);
  font-weight: 500;
}
.tenancy-prompt-hint {
  margin: 0;
  line-height: 1.6;
  font-size: 13px;
  color: var(--text-secondary);
}
.tenancy-prompt-check {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  margin-top: 4px;
  font-size: 13px;
  color: var(--text-secondary);
  cursor: pointer;
  user-select: none;
}
.tenancy-prompt-check input {
  width: 15px;
  height: 15px;
  accent-color: var(--brand, #00688c);
  cursor: pointer;
}
</style>
