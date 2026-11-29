<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  fetchConfigFiles, fetchConfigHistory, fetchConfigVersion, fetchGlobalSettings, isAbort, isValidIpOrCidr, nginxErrorMessage,
  nginxValidationFailure, refreshCloudflareIps, runRuntimeAction, saveGlobalSettings,
  type ConfigFile, type ConfigVersion, type ConfigVersionDetail, type GlobalSettings, type NginxValidationFailure, type RuntimeAction,
} from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import CodeView from './CodeView.vue'
import LogViewer from './LogViewer.vue'
import TagInput from './TagInput.vue'
import ValidationPanel from './ValidationPanel.vue'
import { useNginx, useNginxText } from '../useNginx'

const props = withDefaults(defineProps<{ primaryTaken?: boolean }>(), { primaryTaken: false })
const { n, text, copy } = useNginxText()
const store = useNginx()
const status = computed(() => store.status.value)
const controller = new AbortController()

// ---- Runtime actions ----------------------------------------------------------------
const actions: { key: RuntimeAction; icon: string; confirm?: boolean }[] = [
  { key: 'start', icon: 'i-mdi-play' }, { key: 'stop', icon: 'i-mdi-stop', confirm: true },
  { key: 'restart', icon: 'i-mdi-restart', confirm: true }, { key: 'reload', icon: 'i-mdi-reload' }, { key: 'test', icon: 'i-mdi-check-network-outline' },
]
const running = ref<RuntimeAction | null>(null)
const output = ref<{ action: RuntimeAction; ok: boolean; text: string } | null>(null)
async function run(action: RuntimeAction, confirm?: boolean) {
  if (running.value) return
  if (confirm) {
    try {
      await ElMessageBox.confirm(n(`service.confirm.${action}`), n(`service.action.${action}`), { type: 'warning', confirmButtonText: n(`service.action.${action}`), cancelButtonText: n('common.cancel') })
    } catch { return }
  }
  running.value = action
  try {
    const result = await runRuntimeAction(action, { silent: true })
    output.value = { action, ok: result.ok, text: result.output || n(result.ok ? 'service.noOutput' : 'common.failed') }
  } catch (cause) {
    output.value = { action, ok: false, text: nginxErrorMessage(cause, n('common.failed')) }
  } finally {
    running.value = null
    void store.refreshStatus()
  }
}

// ---- Global settings ------------------------------------------------------------------
const settings = ref<GlobalSettings | null>(null)
const settingsError = ref('')
const saving = ref(false)
const refreshingIps = ref(false)
const failure = shallowRef<NginxValidationFailure | null>(null)
async function loadSettings() {
  try {
    settings.value = await fetchGlobalSettings({ signal: controller.signal })
    settingsError.value = ''
  } catch (cause) {
    if (!isAbort(cause)) settingsError.value = nginxErrorMessage(cause, n('common.loadFailed'))
  }
}
async function saveSettings() {
  if (!settings.value || saving.value) return
  if (!/^\d+[kmg]?$/i.test(settings.value.maxBodySize.trim())) { settingsError.value = n('validation.size'); return }
  saving.value = true
  failure.value = null
  settingsError.value = ''
  try {
    const saved = await saveGlobalSettings({ ...settings.value, maxBodySize: settings.value.maxBodySize.trim() }, { silent: true })
    if (saved) settings.value = { ...saved, cfIpRanges: saved.cfIpRanges ?? [], ipDeny: saved.ipDeny ?? [] }
    ElMessage.success(n(status.value?.running ? 'siteForm.saved' : 'siteForm.savedOffline'))
    store.refreshStatusSoon()
  } catch (cause) {
    failure.value = nginxValidationFailure(cause)
    if (!failure.value) settingsError.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { saving.value = false }
}
async function refreshIps() {
  refreshingIps.value = true
  try {
    const next = await refreshCloudflareIps({ silent: true })
    if (settings.value) settings.value = { ...settings.value, cfIpRanges: next.cfIpRanges, cfIpUpdatedAt: next.cfIpUpdatedAt }
    else settings.value = next
    ElMessage.success(n('service.cfIpsRefreshed', { count: next.cfIpRanges.length }))
  } catch (cause) {
    ElMessage.error(nginxErrorMessage(cause, n('common.failed')))
  } finally { refreshingIps.value = false }
}

// ---- Files / history / logs -------------------------------------------------------------
const section = ref<'files' | 'history' | 'logs'>('files')
const files = ref<ConfigFile[]>([])
const filesLoading = ref(false)
const fileName = ref('')
const currentFile = computed(() => files.value.find(file => file.name === fileName.value) ?? files.value[0] ?? null)
async function loadFiles() {
  filesLoading.value = true
  try {
    files.value = await fetchConfigFiles({ signal: controller.signal })
    if (!files.value.some(file => file.name === fileName.value)) fileName.value = files.value[0]?.name ?? ''
  } catch (cause) {
    if (!isAbort(cause)) ElMessage.error(nginxErrorMessage(cause, n('common.loadFailed')))
  } finally { filesLoading.value = false }
}
const history = ref<ConfigVersion[]>([])
const historyLoading = ref(false)
const version = ref<ConfigVersionDetail | null>(null)
const versionLoading = ref<number | null>(null)
const versionView = ref<'diff' | string>('diff')
async function loadHistory() {
  historyLoading.value = true
  try {
    history.value = await fetchConfigHistory({ signal: controller.signal })
    if (!version.value && history.value[0]) void openVersion(history.value[0].id)
  } catch (cause) {
    if (!isAbort(cause)) ElMessage.error(nginxErrorMessage(cause, n('common.loadFailed')))
  } finally { historyLoading.value = false }
}
async function openVersion(id: number) {
  versionLoading.value = id
  try {
    version.value = await fetchConfigVersion(id, { signal: controller.signal })
    versionView.value = 'diff'
  } catch (cause) {
    if (!isAbort(cause)) ElMessage.error(nginxErrorMessage(cause, n('common.loadFailed')))
  } finally { if (versionLoading.value === id) versionLoading.value = null }
}
const versionCode = computed(() => !version.value ? '' : versionView.value === 'diff'
  ? version.value.diff : version.value.files.find(file => file.name === versionView.value)?.content ?? '')
watch(section, value => {
  if (value === 'history' && !history.value.length) void loadHistory()
  if (value === 'files' && !files.value.length) void loadFiles()
})

onMounted(() => { void loadSettings(); void loadFiles() })
onBeforeUnmount(() => controller.abort())
defineExpose({ reload: () => { void loadSettings(); void loadFiles(); if (section.value === 'history') void loadHistory() } })
</script>

<template>
  <div class="nginx-service">
    <div class="nginx-card-grid">
      <!-- Runtime -->
      <section class="nginx-subcard" data-motion-enter>
        <header class="nginx-subcard-head">
          <h3>{{ n('service.runtime') }}</h3>
          <span v-if="status" class="nginx-status" :class="status.running ? 'is-success' : 'is-neutral'">{{ n(`status.state.${status.installed ? (status.running ? 'running' : 'stopped') : 'missing'}`) }}</span>
        </header>
        <dl v-if="status" class="nginx-kv">
          <div><dt>{{ n('service.mode') }}</dt><dd>{{ n(`status.mode.${status.mode}`) }}</dd></div>
          <div><dt>{{ n('service.version') }}</dt><dd>{{ status.version ? `${status.flavor || 'nginx'} ${status.version}` : '—' }}</dd></div>
          <div><dt>{{ n(status.mode === 'DOCKER' ? 'service.image' : 'service.binary') }}</dt><dd class="nginx-mono">{{ text(status.binary) }}</dd></div>
          <div><dt>{{ n('service.confPath') }}</dt><dd class="nginx-mono">{{ text(status.confPath) }}</dd></div>
          <div><dt>{{ n('service.managedDir') }}</dt><dd class="nginx-mono nginx-copyable">{{ status.managedDir }}<button type="button" class="nginx-icon-btn" :title="n('common.copy')" :aria-label="n('common.copy')" @click="copy(status.managedDir)"><i class="i-mdi-content-copy" aria-hidden="true" /></button></dd></div>
          <div><dt>{{ n('service.include') }}</dt><dd><span class="nginx-status" :class="status.includeInstalled ? 'is-success' : 'is-warning'">{{ n(status.includeInstalled ? 'service.includeOk' : 'service.includeMissing') }}</span></dd></div>
          <div><dt>{{ n('service.stream') }}</dt><dd><span class="nginx-status" :class="status.streamSupported ? 'is-success' : 'is-warning'">{{ n(status.streamSupported ? 'service.streamOk' : 'service.streamMissing') }}</span></dd></div>
          <div><dt>{{ n('service.ports') }}</dt><dd class="nginx-ports">
            <span v-for="port in status.ports" :key="port.port" class="nginx-badge" :class="port.listening === true ? 'is-success' : port.listening === false ? 'is-neutral' : 'is-info'" :title="port.process || undefined">
              {{ port.port }} · {{ port.listening == null ? n('service.portUnknown') : port.listening ? (port.process || n('service.listening')) : n('service.free') }}
            </span>
            <span v-if="!status.ports.length">—</span>
          </dd></div>
          <div v-if="status.lastApplyAt"><dt>{{ n('service.lastApply') }}</dt><dd>{{ status.lastApplyAt }}</dd></div>
        </dl>
        <div class="nginx-action-row">
          <GhostBtn v-for="action in actions" :key="action.key" :danger="action.key === 'stop'" :loading="running === action.key" :disabled="!!running || !status?.installed || !status?.canManage" @click="run(action.key, action.confirm)">
            <i :class="action.icon" aria-hidden="true" />{{ n(`service.action.${action.key}`) }}
          </GhostBtn>
        </div>
        <Transition name="nginx-fade">
          <div v-if="output" class="nginx-output" :class="output.ok ? 'is-success' : 'is-error'" role="status">
            <header><i :class="output.ok ? 'i-mdi-check-circle' : 'i-mdi-close-circle'" aria-hidden="true" />{{ n(`service.action.${output.action}`) }} · {{ n(output.ok ? 'service.ok' : 'service.failed') }}
              <button type="button" class="nginx-icon-btn" :title="n('common.dismiss')" :aria-label="n('common.dismiss')" @click="output = null"><i class="i-mdi-close" aria-hidden="true" /></button>
            </header>
            <pre class="nginx-console is-inline">{{ output.text }}</pre>
          </div>
        </Transition>
      </section>

      <!-- Global settings -->
      <section class="nginx-subcard" data-motion-enter>
        <header class="nginx-subcard-head"><h3>{{ n('service.global') }}</h3></header>
        <template v-if="settings">
          <form class="nginx-form is-tight" novalidate @submit.prevent="saveSettings">
            <label class="nginx-switch-field"><el-switch v-model="settings.gzip" /><span>{{ n('service.gzip') }}</span></label>
            <label class="nginx-switch-field"><el-switch v-model="settings.serverTokens" /><span>{{ n('service.serverTokens') }}</span></label>
            <label class="nginx-field">
              <span>{{ n('service.maxBodySize') }}</span>
              <el-input v-model="settings.maxBodySize" class="nginx-mono-input" placeholder="50m" />
            </label>
            <div class="nginx-field">
              <span>{{ n('service.ipDeny') }}</span>
              <TagInput v-model="settings.ipDeny" :validate="isValidIpOrCidr" :invalid-text="n('validation.ipIgnored')" :placeholder="n('access.ipPlaceholder')" :aria-label="n('service.ipDeny')" />
              <small class="nginx-hint">{{ n('service.ipDenyHint') }}</small>
            </div>
            <div class="nginx-cf-ips">
              <div>
                <strong>{{ n('service.cfIps', { count: settings.cfIpRanges.length }) }}</strong>
                <small>{{ settings.cfIpUpdatedAt ? n('service.cfIpsUpdated', { time: settings.cfIpUpdatedAt }) : n('service.cfIpsBuiltin') }}</small>
              </div>
              <GhostBtn :loading="refreshingIps" @click="refreshIps"><i class="i-mdi-cloud-sync-outline" aria-hidden="true" />{{ n('service.refreshCfIps') }}</GhostBtn>
            </div>
            <Transition name="nginx-fade"><ValidationPanel v-if="failure" :failure="failure" @dismiss="failure = null" /></Transition>
            <p v-if="settingsError" class="nginx-inline-note is-error" role="alert">{{ settingsError }}</p>
            <div class="nginx-action-row is-end">
              <GhostBtn v-if="props.primaryTaken" :loading="saving" @click="saveSettings"><i class="i-mdi-content-save-outline" aria-hidden="true" />{{ n('common.save') }}</GhostBtn>
              <PrimaryBtn v-else :loading="saving" @click="saveSettings"><i class="i-mdi-content-save-outline" aria-hidden="true" />{{ n('common.save') }}</PrimaryBtn>
            </div>
          </form>
        </template>
        <div v-else-if="settingsError" class="nginx-empty is-small" role="alert"><p>{{ settingsError }}</p><GhostBtn @click="loadSettings">{{ n('common.retry') }}</GhostBtn></div>
        <div v-else class="nginx-drawer-loading" aria-hidden="true"><span v-for="row in 4" :key="row" class="nginx-skeleton is-block" /></div>
      </section>
    </div>

    <!-- Files / history / logs -->
    <section class="nginx-subcard is-wide" data-motion-enter>
      <header class="nginx-subcard-head">
        <el-segmented v-model="section" :options="[{ value: 'files', label: n('service.files') }, { value: 'history', label: n('service.history') }, { value: 'logs', label: n('service.logs') }]" :aria-label="n('service.files')" />
        <GhostBtn v-if="section !== 'logs'" :loading="section === 'files' ? filesLoading : historyLoading" :title="n('common.refresh')" :aria-label="n('common.refresh')" @click="section === 'files' ? loadFiles() : loadHistory()"><i class="i-mdi-refresh" aria-hidden="true" /></GhostBtn>
      </header>
      <Transition name="nginx-fade" mode="out-in">
        <div v-if="section === 'files'" key="files" class="nginx-split">
          <nav class="nginx-split-list" :aria-label="n('service.files')">
            <button v-for="file in files" :key="file.name" type="button" :class="{ 'is-active': currentFile?.name === file.name }" :title="file.path" @click="fileName = file.name">
              <i class="i-mdi-file-cog-outline" aria-hidden="true" /><span class="nginx-truncate">{{ file.name }}</span>
            </button>
            <p v-if="!files.length" class="nginx-muted">{{ filesLoading ? n('common.loading') : n('service.noFiles') }}</p>
          </nav>
          <CodeView :code="currentFile?.content ?? ''" :title="currentFile?.path ?? ''" :busy="filesLoading" max-height="520px" />
        </div>
        <div v-else-if="section === 'history'" key="history" class="nginx-split">
          <nav class="nginx-split-list" :aria-label="n('service.history')">
            <button v-for="entry in history" :key="entry.id" type="button" :class="{ 'is-active': version?.id === entry.id }" @click="openVersion(entry.id)">
              <span class="nginx-version">
                <strong>v{{ entry.version }}<span v-if="entry.current" class="nginx-badge is-success">{{ n('service.current') }}</span><span v-if="versionLoading === entry.id" class="nginx-spinner" aria-hidden="true" /></strong>
                <small>{{ entry.createdAt }}</small>
                <small v-if="entry.reason" class="nginx-truncate" :title="entry.reason">{{ entry.reason }}</small>
              </span>
            </button>
            <p v-if="!history.length" class="nginx-muted">{{ historyLoading ? n('common.loading') : n('service.noHistory') }}</p>
          </nav>
          <div class="nginx-version-view">
            <el-select v-if="version" v-model="versionView" class="nginx-version-select" :aria-label="n('service.history')">
              <el-option value="diff" :label="n('service.diff')" />
              <el-option v-for="file in version.files" :key="file.name" :value="file.name" :label="file.name" />
            </el-select>
            <CodeView :code="versionCode" :language="versionView === 'diff' ? 'diff' : 'nginx'" :busy="versionLoading != null" max-height="520px" :empty-text="n(version ? 'service.noDiff' : 'service.pickVersion')" />
          </div>
        </div>
        <LogViewer v-else key="logs" height="440px" />
      </Transition>
    </section>
  </div>
</template>
