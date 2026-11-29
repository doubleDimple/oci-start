<script setup lang="ts">
import { computed, nextTick, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessageBox } from 'element-plus'
import {
  certificateCovers, isValidIpv4, isValidTargetUrl, nginxErrorMessage, startProvision,
  type ProvisionInput, type ProvisionProvider, type Task,
} from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import TaskTimeline from './TaskTimeline.vue'
import { useNginx, useNginxText } from '../useNginx'

defineProps<{ compact: boolean }>()
const emit = defineEmits<{ closed: [] }>()
const { n, copy, daysLabel } = useNginxText()
const store = useNginx()
const router = useRouter()
const visible = ref(true)
const loading = ref(true)
const loadError = ref('')
const phase = ref<'form' | 'progress'>('form')
const submitting = ref(false)
const submitError = ref('')
const attempted = ref(false)
const taskId = ref<string | null>(null)
const result = ref<Task | null>(null)
const started = ref(false)
const body = ref<HTMLElement | null>(null)
const context = computed(() => store.provisionContext.value)

const form = reactive({
  zoneId: '',
  subdomain: '',
  targetUrl: 'http://127.0.0.1:',
  dnsEnabled: true,
  ip: '',
  proxied: true,
  httpsEnabled: true,
  provider: 'AUTO' as ProvisionProvider,
  certificateId: null as number | null,
  wildcard: false,
  forceHttps: true,
  fixSslMode: true,
  websocket: true,
  cfRealIp: true,
})
const zone = computed(() => context.value?.zones.find(entry => entry.id === form.zoneId) ?? null)
const fullDomain = computed(() => {
  if (!zone.value) return ''
  const label = form.subdomain.trim().toLowerCase()
  return !label || label === '@' ? zone.value.name : `${label}.${zone.value.name}`
})
const providers = computed(() => (['AUTO', 'LETS_ENCRYPT', 'CF_ORIGIN', 'EXISTING'] as ProvisionProvider[])
  .filter(value => value !== 'CF_ORIGIN' || form.proxied))
const covering = computed(() => fullDomain.value ? store.certificates.value.filter(cert =>
  (cert.status === 'VALID' || cert.status === 'EXPIRING_SOON') && certificateCovers(cert.domains, fullDomain.value)) : [])

watch(() => form.proxied, proxied => {
  form.cfRealIp = proxied
  if (!proxied && form.provider === 'CF_ORIGIN') form.provider = 'AUTO'
})
watch(() => form.provider, provider => {
  if (provider === 'EXISTING' && form.certificateId == null && covering.value.length) form.certificateId = covering.value[0]!.id
})

const errors = computed(() => {
  const result: Record<string, string> = {}
  if (!zone.value) result.zone = n('validation.zone')
  if (!/^(@|\*|[a-z0-9]([a-z0-9-]*[a-z0-9])?(\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*)?$/i.test(form.subdomain.trim())) result.subdomain = n('validation.subdomain')
  if (!isValidTargetUrl(form.targetUrl)) result.targetUrl = n('validation.targetUrl')
  if (form.dnsEnabled && !isValidIpv4(form.ip)) result.ip = n('validation.ip')
  if (form.httpsEnabled && form.provider === 'EXISTING' && form.certificateId == null) result.certificate = n('validation.certificate')
  return result
})
const shown = (key: string) => attempted.value ? errors.value[key] : ''

const summary = computed(() => {
  const domain = fullDomain.value || n('provision.yourDomain')
  const parts: string[] = []
  parts.push(form.dnsEnabled
    ? n('provision.summary.dns', { domain, ip: form.ip || '—', mode: n(form.proxied ? 'sites.cfProxied' : 'sites.cfDnsOnly') })
    : n('provision.summary.noDns'))
  if (!form.httpsEnabled) parts.push(n('provision.summary.http'))
  else if (form.provider === 'AUTO') parts.push(covering.value.length ? n('provision.summary.reuse', { id: covering.value[0]!.id }) : n('provision.summary.le'))
  else parts.push(n(`provision.summary.provider.${form.provider}`))
  if (form.httpsEnabled && form.proxied && form.fixSslMode) parts.push(n('provision.summary.sslMode'))
  parts.push(n('provision.summary.site', { target: form.targetUrl }))
  return parts
})

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const value = await store.loadProvisionContext(true)
    if (value && !form.ip) form.ip = value.publicIpv4 ?? ''
    if (value && !form.zoneId && value.zones.length === 1) form.zoneId = value.zones[0]!.id
  } catch (cause) {
    loadError.value = nginxErrorMessage(cause, n('provision.loadFailed'))
  } finally { loading.value = false }
}

function payload(): ProvisionInput {
  return {
    zoneId: form.zoneId,
    zoneName: zone.value?.name ?? '',
    subdomain: form.subdomain.trim().toLowerCase(),
    targetUrl: form.targetUrl.trim(),
    dns: { enabled: form.dnsEnabled, ip: form.ip.trim(), proxied: form.proxied },
    https: {
      enabled: form.httpsEnabled,
      provider: form.provider,
      certificateId: form.provider === 'EXISTING' ? form.certificateId : null,
      wildcard: form.provider === 'LETS_ENCRYPT' && form.wildcard,
      forceHttps: form.forceHttps,
      fixSslMode: form.proxied && form.fixSslMode,
    },
    websocket: form.websocket,
    cfRealIp: form.cfRealIp,
  }
}
async function submit() {
  if (submitting.value) return
  attempted.value = true
  if (Object.keys(errors.value).length) {
    await nextTick()
    body.value?.querySelector('.nginx-field-error')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
    return
  }
  submitting.value = true
  submitError.value = ''
  try {
    const { taskId: id } = await startProvision(payload(), { silent: true })
    result.value = null
    taskId.value = id
    started.value = true
    phase.value = 'progress'
  } catch (cause) {
    submitError.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { submitting.value = false }
}
function finished(task: Task) {
  result.value = task
  void store.reloadSites()
  void store.reloadCertificates()
  store.refreshStatusSoon()
}
const running = computed(() => phase.value === 'progress' && !result.value)
const successUrl = computed(() => {
  const value = result.value?.result?.url
  return typeof value === 'string' && value ? value : `${form.httpsEnabled ? 'https' : 'http'}://${fullDomain.value}`
})
function backToForm() { phase.value = 'form'; taskId.value = null; result.value = null }
function openCredentials() {
  visible.value = false
  void router.push('/dns/cloudflare')
}

async function beforeClose(done: () => void) {
  if (submitting.value) return
  if (running.value) {
    try {
      await ElMessageBox.confirm(n('provision.closeRunning'), n('provision.title'), { type: 'info', confirmButtonText: n('provision.runInBackground'), cancelButtonText: n('common.cancel') })
    } catch { return }
  }
  done()
}
function closed() {
  if (started.value) { void store.reloadSites(); void store.reloadCertificates() }
  emit('closed')
}
function focusFirst() { body.value?.querySelector<HTMLInputElement>('#nginx-provision-sub')?.focus({ preventScroll: true }) }
onMounted(() => {
  void load()
  if (!store.certificatesState.value.loaded) void store.reloadCertificates()
})
</script>

<template>
  <el-drawer v-model="visible" class="nginx-drawer is-provision" :size="compact ? '92%' : '620px'" :direction="compact ? 'btt' : 'rtl'"
    :close-on-press-escape="!running && !submitting" :before-close="beforeClose" @opened="focusFirst" @closed="closed">
    <template #header>
      <div class="nginx-drawer-head">
        <h2><i class="i-mdi-lightning-bolt" aria-hidden="true" />{{ n('provision.title') }}</h2>
        <small>{{ n('provision.subtitle') }}</small>
      </div>
    </template>

    <div ref="body" class="nginx-drawer-body">
      <Transition name="nginx-fade" mode="out-in">
        <div v-if="loading && !context" key="loading" class="nginx-drawer-loading" role="status">
          <span v-for="row in 5" :key="row" class="nginx-skeleton is-block" aria-hidden="true" />
          <span class="nginx-visually-hidden">{{ n('common.loading') }}</span>
        </div>

        <div v-else-if="loadError && !context" key="error" class="nginx-empty" role="alert">
          <div class="nginx-empty-art is-danger" aria-hidden="true"><i class="i-mdi-cloud-alert-outline" /></div>
          <p>{{ loadError }}</p>
          <GhostBtn @click="load"><i class="i-mdi-refresh" aria-hidden="true" />{{ n('common.retry') }}</GhostBtn>
        </div>

        <div v-else-if="context && !context.cloudflareReady" key="cf" class="nginx-empty">
          <div class="nginx-empty-art is-warning" aria-hidden="true"><i class="i-mdi-key-alert-outline" /></div>
          <p>{{ n('provision.cfNotReady') }}</p>
          <small v-if="context.cloudflareProblem">{{ context.cloudflareProblem }}</small>
          <div class="nginx-empty-actions">
            <GhostBtn @click="openCredentials"><i class="i-mdi-key-outline" aria-hidden="true" />{{ n('provision.configureCf') }}</GhostBtn>
            <GhostBtn :loading="loading" @click="load"><i class="i-mdi-refresh" aria-hidden="true" />{{ n('common.retry') }}</GhostBtn>
          </div>
        </div>

        <form v-else-if="phase === 'form' && context" key="form" class="nginx-form" novalidate @submit.prevent="submit">
          <section class="nginx-form-section">
            <h3>{{ n('provision.domain') }}</h3>
            <div class="nginx-domain-field" :class="{ 'is-invalid': shown('zone') || shown('subdomain') }">
              <el-input id="nginx-provision-sub" v-model.trim="form.subdomain" class="nginx-domain-sub" placeholder="app" :aria-label="n('provision.subdomain')" autocomplete="off" spellcheck="false" />
              <span class="nginx-domain-dot" aria-hidden="true">.</span>
              <el-select v-model="form.zoneId" class="nginx-domain-zone" filterable :placeholder="n('provision.zone')" :aria-label="n('provision.zone')" :no-data-text="n('provision.noZones')" :no-match-text="n('common.noMatches')">
                <el-option v-for="entry in context.zones" :key="entry.id" :value="entry.id" :label="entry.name" />
              </el-select>
            </div>
            <small v-if="shown('zone') || shown('subdomain')" class="nginx-field-error">{{ shown('zone') || shown('subdomain') }}</small>
            <small v-else class="nginx-hint">{{ n('provision.subdomainHint') }}</small>
            <Transition name="nginx-fade">
              <div v-if="fullDomain" class="nginx-domain-preview"><i class="i-mdi-earth" aria-hidden="true" /><span class="nginx-mono">{{ form.httpsEnabled ? 'https' : 'http' }}://{{ fullDomain }}</span></div>
            </Transition>

            <label class="nginx-field">
              <span>{{ n('siteForm.targetUrl') }}</span>
              <el-input v-model.trim="form.targetUrl" class="nginx-mono-input" placeholder="http://127.0.0.1:3000" autocomplete="off" spellcheck="false" />
              <span class="nginx-chips">
                <button type="button" class="nginx-chip" @click="form.targetUrl = `http://127.0.0.1:${context.panelPort}`"><i class="i-mdi-view-dashboard-outline" aria-hidden="true" />{{ n('siteForm.panelChip', { port: context.panelPort }) }}</button>
                <button v-for="port in [3000, 8080]" :key="port" type="button" class="nginx-chip" @click="form.targetUrl = `http://127.0.0.1:${port}`">127.0.0.1:{{ port }}</button>
              </span>
              <small v-if="shown('targetUrl')" class="nginx-field-error">{{ shown('targetUrl') }}</small>
            </label>
          </section>

          <section class="nginx-form-section">
            <div class="nginx-section-head">
              <h3>{{ n('provision.dns') }}</h3>
              <el-switch v-model="form.dnsEnabled" :aria-label="n('provision.dns')" />
            </div>
            <Transition name="nginx-collapse">
              <div v-if="form.dnsEnabled" class="nginx-section-content">
                <label class="nginx-field">
                  <span>{{ n('provision.ip') }}</span>
                  <el-input v-model.trim="form.ip" class="nginx-mono-input" placeholder="203.0.113.10" />
                  <small v-if="shown('ip')" class="nginx-field-error">{{ shown('ip') }}</small>
                  <small v-else-if="context.publicIpv4" class="nginx-hint">{{ n('provision.ipHint', { ip: context.publicIpv4 }) }}</small>
                </label>
                <label class="nginx-switch-field"><el-switch v-model="form.proxied" /><span>{{ n('provision.proxied') }}</span><span class="nginx-cf-cloud" :class="{ 'is-on': form.proxied }" aria-hidden="true"><i class="i-mdi-cloud" /></span></label>
              </div>
            </Transition>
          </section>

          <section class="nginx-form-section">
            <div class="nginx-section-head">
              <h3>HTTPS</h3>
              <el-switch v-model="form.httpsEnabled" :aria-label="n('siteForm.httpsEnable')" />
            </div>
            <Transition name="nginx-collapse">
              <div v-if="form.httpsEnabled" class="nginx-section-content">
                <el-segmented v-model="form.provider" class="nginx-segmented-wrap" :options="providers.map(value => ({ value, label: n(`provision.provider.${value}`) }))" :aria-label="n('provision.certificate')" />
                <small class="nginx-hint">{{ n(`provision.providerHint.${form.provider}`) }}</small>
                <label v-if="form.provider === 'LETS_ENCRYPT'" class="nginx-check"><el-checkbox v-model="form.wildcard">{{ n('provision.wildcard', { zone: zone?.name || 'example.com' }) }}</el-checkbox></label>
                <div v-if="form.provider === 'EXISTING'" class="nginx-field">
                  <el-select v-model="form.certificateId" :placeholder="n('siteForm.certificatePlaceholder')" :no-data-text="n('siteForm.noCertificate')">
                    <el-option v-for="cert in covering" :key="cert.id" :value="cert.id" :label="`${cert.domains.join(', ')} · ${daysLabel(cert.daysLeft)}`" />
                  </el-select>
                  <small v-if="shown('certificate')" class="nginx-field-error">{{ shown('certificate') }}</small>
                </div>
                <div class="nginx-field-row">
                  <label class="nginx-switch-field"><el-switch v-model="form.forceHttps" /><span>{{ n('siteForm.forceHttps') }}</span></label>
                  <label v-if="form.proxied" class="nginx-switch-field"><el-switch v-model="form.fixSslMode" /><span>{{ n('provision.fixSslMode') }}</span></label>
                </div>
                <small v-if="form.proxied && form.fixSslMode" class="nginx-hint">{{ n('provision.fixSslModeHint') }}</small>
              </div>
            </Transition>
          </section>

          <section class="nginx-form-section">
            <div class="nginx-field-row">
              <label class="nginx-switch-field"><el-switch v-model="form.websocket" /><span>{{ n('siteForm.websocket') }}</span></label>
              <label class="nginx-switch-field"><el-switch v-model="form.cfRealIp" /><span>{{ n('siteForm.cfRealIp') }}</span></label>
            </div>
          </section>

          <section class="nginx-summary" aria-live="polite">
            <strong>{{ n('provision.willDo') }}</strong>
            <ol><li v-for="(part, index) in summary" :key="index">{{ part }}</li></ol>
          </section>
          <button type="submit" hidden />
        </form>

        <div v-else-if="phase === 'progress'" key="progress" class="nginx-provision-progress">
          <TaskTimeline :task-id="taskId" @finished="finished" />
          <Transition name="nginx-pop">
            <section v-if="result?.status === 'SUCCESS'" class="nginx-success-card">
              <i class="i-mdi-check-decagram" aria-hidden="true" />
              <div>
                <strong>{{ n('provision.successTitle') }}</strong>
                <a class="nginx-mono" :href="successUrl" target="_blank" rel="noopener noreferrer">{{ successUrl }}</a>
              </div>
              <div class="nginx-row-actions">
                <a class="nginx-link-btn" :href="successUrl" target="_blank" rel="noopener noreferrer"><i class="i-mdi-open-in-new" aria-hidden="true" />{{ n('sites.open') }}</a>
                <button type="button" class="nginx-link-btn" @click="copy(successUrl)"><i class="i-mdi-content-copy" aria-hidden="true" />{{ n('common.copy') }}</button>
              </div>
            </section>
            <section v-else-if="result?.status === 'FAILED'" class="nginx-inline-note is-error" role="alert">
              <strong>{{ n('provision.failedTitle') }}</strong>
              <span class="nginx-pre">{{ result.error || n('common.failed') }}</span>
            </section>
          </Transition>
        </div>
      </Transition>
    </div>

    <template #footer>
      <div class="nginx-drawer-foot">
        <p v-if="submitError" class="nginx-inline-note is-error" role="alert">{{ submitError }}</p>
        <template v-if="phase === 'form'">
          <GhostBtn :disabled="submitting" @click="visible = false">{{ n('common.cancel') }}</GhostBtn>
          <PrimaryBtn v-if="context?.cloudflareReady" :loading="submitting" @click="submit"><i class="i-mdi-lightning-bolt" aria-hidden="true" />{{ n('provision.start') }}</PrimaryBtn>
        </template>
        <template v-else-if="result?.status === 'FAILED'">
          <GhostBtn @click="backToForm"><i class="i-mdi-arrow-left" aria-hidden="true" />{{ n('provision.back') }}</GhostBtn>
          <PrimaryBtn :loading="submitting" @click="submit"><i class="i-mdi-refresh" aria-hidden="true" />{{ n('common.retry') }}</PrimaryBtn>
        </template>
        <template v-else-if="result?.status === 'SUCCESS'">
          <PrimaryBtn @click="visible = false">{{ n('common.done') }}</PrimaryBtn>
        </template>
        <GhostBtn v-else @click="visible = false">{{ n('provision.runInBackground') }}</GhostBtn>
      </div>
    </template>
  </el-drawer>
</template>
