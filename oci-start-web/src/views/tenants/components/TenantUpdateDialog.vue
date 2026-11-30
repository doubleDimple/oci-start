<script setup lang="ts">
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import GhostBtn from '@/components/GhostBtn.vue'
import { useCompactViewport } from '@/composables/useCompactViewport'
import { tenantCsrfToken, type TenantRow } from '@/api/tenant'
import { checkSession } from '@/utils/session'

const props = defineProps<{ tenant: TenantRow }>()
const emit = defineEmits<{ close: []; changed: [] }>()
const { t } = useI18n()
const compact = useCompactViewport()
const state = ref<'idle' | 'running' | 'success' | 'error'>('idle')
const logs = ref<string[]>([])
const errorKey = ref('')
const errorText = ref('')
const message = computed(() => state.value === 'error'
  ? errorText.value || t(`tenant.update.${errorKey.value}`)
  : t(`tenant.update.${state.value}`))
const tenantDisplayName = computed(() =>
  props.tenant.defName || props.tenant.tenancyName || t('tenant.update.currentTenant'),
)
const logArea = ref<HTMLElement | null>(null)
let source: EventSource | undefined
let flushTimer: ReturnType<typeof setTimeout> | undefined
let timeout: ReturnType<typeof setTimeout> | undefined
let pending: string[] = []
let disposed = false

function flush() {
  clearTimeout(flushTimer)
  flushTimer = undefined
  if (!pending.length || disposed) return
  const followTail =
    !logArea.value ||
    logArea.value.scrollHeight -
      logArea.value.scrollTop -
      logArea.value.clientHeight <
      50
  logs.value = [...logs.value, ...pending].slice(-300)
  pending = []
  if (followTail)
    void nextTick(() => {
      if (logArea.value) logArea.value.scrollTop = logArea.value.scrollHeight
    })
}
function append(line: string) {
  pending.push(line)
  if (!flushTimer) flushTimer = setTimeout(flush, 100)
}
function stop() {
  source?.close()
  source = undefined
  clearTimeout(timeout)
  flush()
}
function fail(key: string, text = '') {
  stop()
  state.value = 'error'
  errorKey.value = key
  errorText.value = text
}
function start() {
  if (state.value === 'running') return
  state.value = 'running'
  logs.value = []
  errorKey.value = ''
  errorText.value = ''
  const params = new URLSearchParams({
    tenantId: props.tenant.id,
    _csrf: tenantCsrfToken(),
  })
  try {
    source = new EventSource(`/tenants/updateTenant?${params}`, {
      withCredentials: true,
    })
    const activeSource = source
    source.addEventListener('progress', (event) =>
      append((event as MessageEvent).data),
    )
    source.addEventListener('success', (event) => {
      append((event as MessageEvent).data || t('tenant.update.success'))
      stop()
      state.value = 'success'
      emit('changed')
    })
    source.addEventListener('error', (event) => {
      if (disposed || source !== activeSource || state.value !== 'running') return
      void checkSession()
      fail(
        'interrupted',
        (event as MessageEvent).data || '',
      )
    })
    timeout = setTimeout(
      () => fail('timeout'),
      180000,
    )
  } catch {
    fail('connectionFailed')
  }
}
async function copyLogs() {
  try {
    await navigator.clipboard.writeText(logs.value.join('\n'))
    ElMessage.success(t('tenant.update.copied'))
  } catch {
    ElMessage.error(t('tenant.update.copyFailed'))
  }
}
function close() {
  stop()
  emit('close')
}
onBeforeUnmount(() => {
  stop()
  disposed = true
  clearTimeout(flushTimer)
  pending = []
})
</script>

<template>
  <el-drawer
    :model-value="true"
    :title="t('tenant.actions.update')"
    direction="rtl"
    :size="compact ? 'min(94vw, 480px)' : '560px'"
    append-to-body
    class="tenant-update-drawer"
    @close="close"
  >
    <template #header>
      <div class="update-drawer-header">
        <span class="update-icon" :class="{ 'is-running': state === 'running', 'is-success': state === 'success' }">
          <i class="i-mdi-sync" aria-hidden="true" />
        </span>
        <div class="update-drawer-heading">
          <h3 class="update-drawer-title">{{ t('tenant.actions.update') }}</h3>
          <p class="update-drawer-subtitle">{{ tenantDisplayName }}</p>
        </div>
      </div>
    </template>

    <div class="update-drawer-body">
      <div class="update-status-card" :class="`is-${state}`">
        <div class="update-status-copy">
          <strong>{{ tenantDisplayName }}</strong>
          <p v-if="state !== 'error'">{{ message }}</p>
        </div>
        <i
          v-if="state === 'success'"
          class="i-mdi-check-circle-outline update-success"
          aria-hidden="true"
        />
      </div>

      <div
        v-if="state !== 'idle'"
        ref="logArea"
        class="update-log"
        tabindex="0"
        :aria-label="t('tenant.update.logs')"
      >
        <p v-if="!logs.length" class="update-waiting">{{ t('tenant.update.connecting') }}</p>
        <p v-for="(line, index) in logs" :key="index">{{ line }}</p>
      </div>

      <PageErrorNotice v-if="state === 'error'">
        {{ message }}
      </PageErrorNotice>

      <p v-if="state === 'running'" class="update-note">
        {{ t('tenant.update.closeHint') }}
      </p>
    </div>

    <template #footer>
      <div class="update-drawer-footer">
        <GhostBtn v-if="logs.length" @click="copyLogs">{{ t('tenant.update.copy') }}</GhostBtn>
        <GhostBtn @click="close">
          {{ state === 'idle' ? t('tenant.common.cancel') : t('tenant.common.close') }}
        </GhostBtn>
        <PrimaryBtn v-if="state === 'idle'" @click="start">{{ t('tenant.update.start') }}</PrimaryBtn>
        <PrimaryBtn v-else-if="state === 'running'" loading>{{ t('tenant.update.busy') }}</PrimaryBtn>
      </div>
    </template>
  </el-drawer>
</template>

<style>
.tenant-update-drawer {
  --el-drawer-bg-color: var(--bg-card);
  background: var(--bg-card);
  font-family: var(--sans);
  font-size: var(--font-size-body);
  color: var(--text-primary);
}
.tenant-update-drawer .el-drawer__header {
  margin: 0;
  padding: 18px 20px;
  border-bottom: 1px solid var(--border);
  color: var(--text-primary);
  align-items: flex-start;
  gap: 12px;
}
.tenant-update-drawer .el-drawer__close-btn {
  width: 36px;
  height: 36px;
  border-radius: var(--r-pill);
  color: var(--text-secondary);
  flex-shrink: 0;
  transition: background-color 180ms ease, color 180ms ease;
}
.tenant-update-drawer .el-drawer__close-btn:is(:hover, :focus-visible) {
  color: var(--brand);
  background: var(--bg-hover);
}
.tenant-update-drawer .el-drawer__body {
  display: flex;
  flex-direction: column;
  min-height: 0;
  padding: 20px;
  overflow: hidden;
  background: var(--bg-card);
}
.tenant-update-drawer .el-drawer__footer {
  padding: 14px 20px;
  border-top: 1px solid var(--border);
  background: var(--bg-card);
}
.tenant-update-drawer .update-drawer-header {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}
.tenant-update-drawer .update-icon {
  display: grid;
  place-items: center;
  flex: none;
  width: 38px;
  height: 38px;
  border-radius: 10px;
  background: var(--status-ok-bg, var(--brand-subtle));
  color: var(--brand);
  font-size: 20px;
}
.tenant-update-drawer .update-icon.is-running i {
  animation: tenant-update-spin 1.1s linear infinite;
}
.tenant-update-drawer .update-drawer-heading {
  min-width: 0;
}
.tenant-update-drawer .update-drawer-title {
  margin: 0;
  font-size: var(--font-size-dialog-title);
  font-weight: 600;
  line-height: 1.35;
  color: var(--text-primary);
}
.tenant-update-drawer .update-drawer-subtitle {
  margin: 2px 0 0;
  font-size: var(--font-size-secondary);
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tenant-update-drawer .update-drawer-body {
  display: flex;
  flex-direction: column;
  flex: 1;
  min-height: 0;
  gap: 14px;
}
.tenant-update-drawer .update-status-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border-radius: var(--r-card, 12px);
  border: 1px solid var(--border);
  background: var(--bg-card-subtle);
}
.tenant-update-drawer .update-status-copy {
  min-width: 0;
}
.tenant-update-drawer .update-status-copy strong {
  display: block;
  font-size: var(--font-size-body);
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.tenant-update-drawer .update-status-copy p {
  margin: 4px 0 0;
  color: var(--text-secondary);
  font-size: var(--font-size-secondary);
}
.tenant-update-drawer .update-success {
  color: var(--brand);
  flex-shrink: 0;
  font-size: 22px;
}
.tenant-update-drawer .update-log {
  flex: 1;
  min-height: 220px;
  overflow: auto;
  padding: 14px 16px;
  background: var(--bg-search);
  border: 1px solid var(--border);
  border-radius: 12px;
  font: 12.5px/1.65 var(--mono);
  color: var(--text-primary);
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}
.tenant-update-drawer .update-log p {
  margin: 0 0 6px;
}
.tenant-update-drawer .update-log p:last-child {
  margin-bottom: 0;
}
.tenant-update-drawer .update-log .update-waiting {
  color: var(--text-secondary);
  font-family: var(--sans);
  font-size: var(--font-size-secondary);
}
.tenant-update-drawer .update-note {
  margin: 0;
  color: var(--text-secondary);
  font-size: var(--font-size-secondary);
}
.tenant-update-drawer .update-drawer-footer {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  justify-content: flex-end;
}
@keyframes tenant-update-spin {
  to {
    transform: rotate(360deg);
  }
}
@media (max-width: 760px) {
  .tenant-update-drawer .el-drawer__header {
    padding: 16px 16px 14px;
  }
  .tenant-update-drawer .el-drawer__body {
    padding: 16px;
  }
  .tenant-update-drawer .el-drawer__footer {
    padding: 12px 16px calc(12px + env(safe-area-inset-bottom));
  }
}
@media (prefers-reduced-motion: reduce) {
  .tenant-update-drawer .update-icon.is-running i {
    animation: none;
  }
  .tenant-update-drawer .el-drawer__close-btn {
    transition: none;
  }
}
</style>
