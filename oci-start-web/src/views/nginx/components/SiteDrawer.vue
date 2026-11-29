<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { ElMessage } from 'element-plus'
import {
  createSite, isValidDomain, isValidIpOrCidr, isValidTargetUrl, isValidUpstreamAddress, matchCertificates, nginxErrorMessage,
  nginxValidationFailure, previewSite, updateSite, uploadStaticSite, isAbort,
  type BalanceMethod, type Certificate, type LoadBalance, type NginxValidationFailure, type RedirectCode, type Site, type SiteInput, type SiteType,
} from '@/api/nginx'
import GhostBtn from '@/components/GhostBtn.vue'
import PrimaryBtn from '@/components/PrimaryBtn.vue'
import CodeView from './CodeView.vue'
import TagInput from './TagInput.vue'
import UpstreamServersEditor from './UpstreamServersEditor.vue'
import ValidationPanel from './ValidationPanel.vue'
import { debounce, useNginx, useNginxText } from '../useNginx'

type SiteForm = Omit<SiteInput, 'loadBalance'> & { loadBalance: LoadBalance }

const props = defineProps<{ site: Site | null; initialType?: SiteType; compact: boolean }>()
const emit = defineEmits<{ closed: [] }>()
const { n, daysLabel, enumLabel } = useNginxText()
const store = useNginx()
const visible = ref(true)
const current = shallowRef<Site | null>(props.site)
const view = ref<'form' | 'preview'>('form')
const saving = ref(false)
const attempted = ref(false)
const failure = shallowRef<NginxValidationFailure | null>(null)
const error = ref('')
const advancedOpen = ref(false)
const body = ref<HTMLElement | null>(null)
const createdStatic = ref(false)

function initial(site: Site | null): SiteForm {
  return {
    siteType: site?.siteType ?? props.initialType ?? 'PROXY',
    domain: site?.domain ?? '',
    aliases: [...(site?.aliases ?? [])],
    targetUrl: site?.targetUrl ?? 'http://127.0.0.1:',
    websocket: site?.websocket ?? true,
    hostHeader: site?.hostHeader ?? null,
    locations: (site?.locations ?? []).map(location => ({ ...location })),
    httpsEnabled: site?.httpsEnabled ?? false,
    certificateId: site?.certificateId ?? null,
    forceHttps: site?.forceHttps ?? true,
    hsts: site?.hsts ?? false,
    cfRealIp: site?.cfRealIp ?? false,
    listenPort: site?.listenPort ?? 80,
    httpsPort: site?.httpsPort ?? 443,
    maxBodySize: site?.maxBodySize ?? null,
    proxyTimeout: site?.proxyTimeout ?? null,
    extraConfig: site?.extraConfig ?? null,
    enabled: site?.enabled ?? true,
    remark: site?.remark ?? null,
    staticRoot: site?.staticRoot ?? null,
    staticIndex: site?.staticIndex ?? 'index.html index.htm',
    spaFallback: site?.spaFallback ?? false,
    redirectUrl: site?.redirectUrl ?? null,
    redirectCode: site?.redirectCode ?? 301,
    redirectKeepPath: site?.redirectKeepPath ?? true,
    loadBalance: site?.loadBalance
      ? { ...site.loadBalance, servers: site.loadBalance.servers.map(server => ({ ...server })) }
      : { enabled: false, method: 'ROUND_ROBIN', servers: [], keepalive: null },
    ipAllow: [...(site?.ipAllow ?? [])],
    ipDeny: [...(site?.ipDeny ?? [])],
    basicAuth: {
      enabled: site?.basicAuth.enabled ?? false,
      realm: site?.basicAuth.realm ?? null,
      users: (site?.basicAuth.users ?? []).map(user => ({ ...user, password: null })),
    },
  }
}
const form = reactive<SiteForm>(initial(props.site))
const isProxy = computed(() => form.siteType === 'PROXY')
const hostMode = computed(() => store.status.value?.mode === 'HOST')
const panelPort = computed(() => store.provisionContext.value?.panelPort ?? null)
const siteTypes: SiteType[] = ['PROXY', 'STATIC', 'REDIRECT']
const methods: BalanceMethod[] = ['ROUND_ROBIN', 'LEAST_CONN', 'IP_HASH']
const redirectCodes: RedirectCode[] = [301, 302, 307, 308]
const typeIcon = { PROXY: 'i-mdi-swap-horizontal', STATIC: 'i-mdi-folder-outline', REDIRECT: 'i-mdi-arrow-top-right' } as const
const segIcon = (item: unknown) => {
  const value = (item as { value?: SiteType })?.value
  return value ? typeIcon[value] : ''
}
const segLabel = (item: unknown) => (item as { label?: string })?.label ?? ''

const blank = (value: string | null | undefined) => !value || !value.trim()
const trimOrNull = (value: string | null | undefined) => blank(value) ? null : value!.trim()

// ---- Validation (mirrors the contract) -----------------------------------------
const errors = computed(() => {
  const result: Record<string, string> = {}
  if (!isValidDomain(form.domain)) result.domain = n('validation.domain')
  if (form.aliases.includes(form.domain.trim().toLowerCase())) result.aliases = n('validation.aliasDuplicate')
  if (isProxy.value) {
    if (!isValidTargetUrl(form.targetUrl || '')) result.targetUrl = n('validation.targetUrl')
    if (form.loadBalance.enabled) {
      if (!form.loadBalance.servers.length) result.servers = n('validation.serversRequired')
      else if (form.loadBalance.servers.some(server => !isValidUpstreamAddress(server.address))) result.servers = n('validation.serverAddress')
    }
    form.locations.forEach((location, index) => {
      if (!location.path.startsWith('/') || location.path === '/' || !isValidTargetUrl(location.targetUrl)) result[`location${index}`] = n('validation.location')
    })
  }
  if (form.siteType === 'REDIRECT' && !isValidTargetUrl(form.redirectUrl || '')) result.redirectUrl = n('validation.redirectUrl')
  if (form.siteType === 'STATIC' && hostMode.value && !blank(form.staticRoot) && !form.staticRoot!.trim().startsWith('/')) result.staticRoot = n('validation.absolutePath')
  if (form.httpsEnabled && form.certificateId == null) result.certificate = n('validation.certificate')
  for (const key of ['listenPort', 'httpsPort'] as const) {
    if (!Number.isInteger(form[key]) || form[key] < 1 || form[key] > 65535) result[key] = n('validation.port')
  }
  if (!blank(form.maxBodySize) && !/^\d+[kmg]?$/i.test(form.maxBodySize!.trim())) result.maxBodySize = n('validation.size')
  if (form.basicAuth.enabled) {
    if (!form.basicAuth.users.length) result.users = n('validation.usersRequired')
    else if (form.basicAuth.users.some(user => blank(user.username) || (!user.hasPassword && blank(user.password)))) result.users = n('validation.userIncomplete')
  }
  return result
})
const shown = (key: string) => attempted.value ? errors.value[key] : ''

function payload(): SiteInput {
  const proxy = isProxy.value
  return {
    ...form,
    domain: form.domain.trim().toLowerCase(),
    targetUrl: proxy ? (form.targetUrl || '').trim() : null,
    hostHeader: proxy ? trimOrNull(form.hostHeader) : null,
    locations: proxy ? form.locations.map(location => ({ ...location, path: location.path.trim(), targetUrl: location.targetUrl.trim(), hostHeader: trimOrNull(location.hostHeader) })) : [],
    certificateId: form.httpsEnabled ? form.certificateId : null,
    maxBodySize: trimOrNull(form.maxBodySize),
    extraConfig: trimOrNull(form.extraConfig),
    remark: trimOrNull(form.remark),
    staticRoot: hostMode.value ? trimOrNull(form.staticRoot) : (current.value?.staticRoot ?? null),
    staticIndex: trimOrNull(form.staticIndex),
    redirectUrl: form.siteType === 'REDIRECT' ? trimOrNull(form.redirectUrl) : null,
    loadBalance: proxy ? { ...form.loadBalance, servers: form.loadBalance.servers.map(server => ({ ...server })) } : null,
    basicAuth: {
      enabled: form.basicAuth.enabled,
      realm: trimOrNull(form.basicAuth.realm),
      users: form.basicAuth.users.map(user => ({ username: user.username.trim(), password: blank(user.password) ? null : user.password })),
    },
  }
}

// ---- Certificates covering the domain (debounced refetch) ------------------------
const matches = ref<Certificate[]>([])
const matching = ref(false)
let matchController: AbortController | undefined
const refetchMatches = debounce(async () => {
  matchController?.abort()
  const domain = form.domain.trim().toLowerCase()
  if (!isValidDomain(domain)) { matches.value = []; return }
  const active = new AbortController()
  matchController = active
  matching.value = true
  try {
    matches.value = await matchCertificates(domain, { signal: active.signal })
  } catch (cause) {
    if (!isAbort(cause)) matches.value = []
  } finally {
    if (matchController === active) matching.value = false
  }
}, 400)
watch(() => form.domain, () => refetchMatches(), { immediate: true })
watch(() => store.certificateDialog.value, (value, previous) => { if (!value && previous) refetchMatches() })
const certificateOptions = computed(() => {
  const options = matches.value.map(cert => ({ id: cert.id, label: `${cert.domains.join(', ')} · ${enumLabel('certType', cert.type)} · ${daysLabel(cert.daysLeft)}` }))
  const brief = current.value?.certificate
  if (brief && !options.some(option => option.id === brief.id)) {
    options.unshift({ id: brief.id, label: `${brief.domains.join(', ')} · ${enumLabel('certStatus', brief.status)}` })
  }
  return options
})
// Auto-pick the only covering certificate when HTTPS is switched on.
watch(() => [form.httpsEnabled, matches.value] as const, ([enabled, list]) => {
  if (enabled && form.certificateId == null && list.length) form.certificateId = list[0]!.id
})
function requestCertificate() {
  const domains = [form.domain.trim().toLowerCase(), ...form.aliases].filter(isValidDomain)
  store.openCertificate({ domains })
}

// ---- Load balancing --------------------------------------------------------------
watch(() => form.loadBalance.enabled, enabled => {
  if (!enabled || form.loadBalance.servers.length) return
  const match = /^https?:\/\/([^/]+)/i.exec(form.targetUrl || '')
  const host = match?.[1] ?? ''
  const address = /:\d+$/.test(host) ? host : host ? `${host}:${(form.targetUrl || '').startsWith('https') ? 443 : 80}` : ''
  form.loadBalance.servers = [{ address, weight: 1, maxFails: 1, failTimeout: 10, backup: false, down: false }]
})

// ---- Live preview ------------------------------------------------------------------
const preview = ref('')
const previewBusy = ref(false)
const previewError = ref('')
let previewController: AbortController | undefined
const refreshPreview = debounce(async () => {
  if (view.value !== 'preview') return
  previewController?.abort()
  const active = new AbortController()
  previewController = active
  previewBusy.value = true
  try {
    const input = payload()
    preview.value = (await previewSite(current.value ? { ...input, id: current.value.id } : input, { signal: active.signal })).content || ''
    previewError.value = ''
  } catch (cause) {
    if (!isAbort(cause)) previewError.value = nginxErrorMessage(cause, n('siteForm.previewFailed'))
  } finally {
    if (previewController === active) previewBusy.value = false
  }
}, 400)
watch(view, value => { if (value === 'preview') refreshPreview() })
watch(form, () => refreshPreview(), { deep: true })
const errorLine = computed(() => {
  const line = failure.value?.errorLine
  return line?.line != null && (!line.file || /site-/.test(line.file)) ? line.line : null
})

// ---- Static upload -------------------------------------------------------------------
const uploadProgress = ref<number | null>(null)
const dragging = ref(false)
const fileInput = ref<HTMLInputElement | null>(null)
let uploadController: AbortController | undefined
async function upload(file: File | undefined) {
  if (!file || !current.value || uploadProgress.value != null) return
  if (!/\.zip$/i.test(file.name)) { ElMessage.warning(n('siteForm.static.zipOnly')); return }
  if (file.size > 100 * 1024 * 1024) { ElMessage.warning(n('siteForm.static.tooLarge')); return }
  uploadController = new AbortController()
  uploadProgress.value = 0
  try {
    const result = await uploadStaticSite(current.value.id, file, percent => { uploadProgress.value = percent }, uploadController.signal)
    form.staticRoot = result.root || form.staticRoot
    ElMessage.success(n('siteForm.static.uploaded', { count: result.files, root: result.root }))
    createdStatic.value = false
  } catch (cause) {
    if (!isAbort(cause)) ElMessage.error(nginxErrorMessage(cause, n('siteForm.static.uploadFailed')))
  } finally {
    uploadProgress.value = null
    uploadController = undefined
    if (fileInput.value) fileInput.value.value = ''
  }
}
function drop(event: DragEvent) {
  dragging.value = false
  void upload(event.dataTransfer?.files?.[0])
}

// ---- Save -------------------------------------------------------------------------------
async function scrollToFirstError() {
  await nextTick()
  body.value?.querySelector<HTMLElement>('.nginx-field-error, .nginx-validation')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
}
async function save() {
  if (saving.value) return
  attempted.value = true
  view.value = 'form'
  if (Object.keys(errors.value).length) {
    if (Object.keys(errors.value).some(key => ['listenPort', 'httpsPort', 'maxBodySize'].includes(key) || key.startsWith('location'))) advancedOpen.value = true
    await scrollToFirstError()
    return
  }
  saving.value = true
  failure.value = null
  error.value = ''
  try {
    const input = payload()
    const saved = current.value ? await updateSite(current.value.id, input, { silent: true }) : await createSite(input, { silent: true })
    const isNew = !current.value
    store.upsertSite(saved)
    current.value = saved
    const offline = !store.status.value?.running
    if (isNew && saved.siteType === 'STATIC') {
      // Offer the upload right away; the drawer stays open on the new site.
      createdStatic.value = true
      form.staticRoot = saved.staticRoot
      ElMessage.success(n('siteForm.static.created'))
      await nextTick()
      body.value?.querySelector('.nginx-dropzone')?.scrollIntoView({ block: 'center', behavior: 'smooth' })
      return
    }
    ElMessage.success(n(offline ? 'siteForm.savedOffline' : 'siteForm.saved'))
    visible.value = false
  } catch (cause) {
    const validation = nginxValidationFailure(cause)
    if (validation) {
      failure.value = validation
      await nextTick()
      body.value?.scrollTo({ top: 0, behavior: 'smooth' })
    } else error.value = nginxErrorMessage(cause, n('common.failed'))
  } finally { saving.value = false }
}

function beforeClose(done: () => void) {
  if (saving.value || uploadProgress.value != null) return
  done()
}
function focusFirst() {
  body.value?.querySelector<HTMLInputElement>('#nginx-site-domain')?.focus({ preventScroll: true })
}
onMounted(() => { void store.loadProvisionContext().catch(() => undefined) })
onBeforeUnmount(() => {
  matchController?.abort(); previewController?.abort(); uploadController?.abort()
  refetchMatches.cancel(); refreshPreview.cancel()
})
</script>

<template>
  <el-drawer v-model="visible" class="nginx-drawer" :size="compact ? '92%' : '680px'" :direction="compact ? 'btt' : 'rtl'"
    :close-on-press-escape="!saving" :before-close="beforeClose" @opened="focusFirst" @closed="emit('closed')">
    <template #header>
      <div class="nginx-drawer-head">
        <h2>{{ current ? n('siteForm.editTitle') : n('siteForm.createTitle') }}</h2>
        <small v-if="current">{{ current.domain }}</small>
      </div>
    </template>

    <div ref="body" class="nginx-drawer-body">
      <div class="nginx-drawer-switches">
        <el-segmented v-model="form.siteType" :options="siteTypes.map(value => ({ value, label: n(`siteType.${value}`) }))" :aria-label="n('sites.type')">
          <template #default="{ item }"><span class="nginx-seg-item"><i :class="segIcon(item)" aria-hidden="true" />{{ segLabel(item) }}</span></template>
        </el-segmented>
        <el-segmented v-model="view" :options="[{ value: 'form', label: n('siteForm.viewForm') }, { value: 'preview', label: n('siteForm.viewPreview') }]" :aria-label="n('siteForm.viewPreview')" />
      </div>

      <Transition name="nginx-fade"><ValidationPanel v-if="failure" :failure="failure" @dismiss="failure = null" /></Transition>

      <Transition name="nginx-fade" mode="out-in">
        <div v-if="view === 'preview'" key="preview" class="nginx-preview">
          <p class="nginx-hint">{{ n('siteForm.previewHint') }}</p>
          <p v-if="previewError" class="nginx-inline-note is-error" role="alert">{{ previewError }}</p>
          <CodeView :code="preview" :busy="previewBusy" :title="current ? `site-${current.id}.conf` : 'site-new.conf'" :highlight-line="errorLine" max-height="calc(100dvh - 300px)" :empty-text="previewBusy ? n('common.loading') : n('siteForm.previewEmpty')" />
        </div>

        <form v-else key="form" class="nginx-form" novalidate @submit.prevent="save">
          <!-- Basic -->
          <section class="nginx-form-section">
            <h3>{{ n('siteForm.basic') }}</h3>
            <label class="nginx-field">
              <span>{{ n('siteForm.domain') }}</span>
              <el-input id="nginx-site-domain" v-model.trim="form.domain" :placeholder="n('siteForm.domainPlaceholder')" autocomplete="off" spellcheck="false" />
              <small v-if="shown('domain')" class="nginx-field-error">{{ shown('domain') }}</small>
            </label>
            <div class="nginx-field">
              <span>{{ n('siteForm.aliases') }}</span>
              <TagInput v-model="form.aliases" lowercase :validate="isValidDomain" :invalid-text="n('validation.domainIgnored')" :placeholder="n('siteForm.aliasesPlaceholder')" :aria-label="n('siteForm.aliases')" />
              <small v-if="shown('aliases')" class="nginx-field-error">{{ shown('aliases') }}</small>
            </div>

            <template v-if="isProxy">
              <label class="nginx-field">
                <span>{{ n('siteForm.targetUrl') }}</span>
                <el-input v-model.trim="form.targetUrl" class="nginx-mono-input" placeholder="http://127.0.0.1:3000" autocomplete="off" spellcheck="false" />
                <span class="nginx-chips">
                  <button v-if="panelPort" type="button" class="nginx-chip" @click="form.targetUrl = `http://127.0.0.1:${panelPort}`"><i class="i-mdi-view-dashboard-outline" aria-hidden="true" />{{ n('siteForm.panelChip', { port: panelPort }) }}</button>
                  <button v-for="port in [3000, 8080]" :key="port" type="button" class="nginx-chip" @click="form.targetUrl = `http://127.0.0.1:${port}`">127.0.0.1:{{ port }}</button>
                </span>
                <small v-if="shown('targetUrl')" class="nginx-field-error">{{ shown('targetUrl') }}</small>
                <small v-else-if="form.loadBalance.enabled" class="nginx-hint">{{ n('siteForm.lb.targetHint') }}</small>
              </label>
              <div class="nginx-field-row">
                <label class="nginx-switch-field"><el-switch v-model="form.websocket" /><span>{{ n('siteForm.websocket') }}</span></label>
              </div>
              <label class="nginx-field">
                <span>{{ n('siteForm.hostHeader') }}</span>
                <el-input v-model="form.hostHeader" class="nginx-mono-input" placeholder="$host" autocomplete="off" spellcheck="false" />
                <small class="nginx-hint">{{ n('siteForm.hostHeaderHint') }}</small>
              </label>
            </template>

            <template v-else-if="form.siteType === 'STATIC'">
              <label class="nginx-field">
                <span>{{ n('siteForm.static.root') }}</span>
                <el-input v-model="form.staticRoot" class="nginx-mono-input" :readonly="!hostMode" :placeholder="n(hostMode ? 'siteForm.static.rootPlaceholderHost' : 'siteForm.static.rootPlaceholder')" />
                <small v-if="shown('staticRoot')" class="nginx-field-error">{{ shown('staticRoot') }}</small>
                <small v-else class="nginx-hint">{{ n(hostMode ? 'siteForm.static.rootHintHost' : 'siteForm.static.rootHintDocker') }}</small>
              </label>
              <label class="nginx-field">
                <span>{{ n('siteForm.static.index') }}</span>
                <el-input v-model="form.staticIndex" class="nginx-mono-input" placeholder="index.html index.htm" />
              </label>
              <label class="nginx-switch-field"><el-switch v-model="form.spaFallback" /><span>{{ n('siteForm.static.spa') }}</span><small class="nginx-hint">{{ n('siteForm.static.spaHint') }}</small></label>
              <div class="nginx-field">
                <span>{{ n('siteForm.static.upload') }}</span>
                <div v-if="current" class="nginx-dropzone" :class="{ 'is-dragging': dragging, 'is-busy': uploadProgress != null, 'is-highlight': createdStatic }"
                  role="button" tabindex="0" :aria-label="n('siteForm.static.drop')" @click="fileInput?.click()" @keydown.enter.prevent="fileInput?.click()" @keydown.space.prevent="fileInput?.click()"
                  @dragover.prevent="dragging = true" @dragleave.prevent="dragging = false" @drop.prevent="drop">
                  <i class="i-mdi-folder-zip-outline" aria-hidden="true" />
                  <template v-if="uploadProgress == null">
                    <strong>{{ n('siteForm.static.drop') }}</strong>
                    <small>{{ n('siteForm.static.dropHint') }}</small>
                  </template>
                  <el-progress v-else :percentage="uploadProgress" :stroke-width="8" class="nginx-dropzone-progress" />
                  <input ref="fileInput" type="file" accept=".zip,application/zip" hidden @change="upload(($event.target as HTMLInputElement).files?.[0])">
                </div>
                <p v-else class="nginx-inline-note">{{ n('siteForm.static.saveFirst') }}</p>
              </div>
            </template>

            <template v-else>
              <label class="nginx-field">
                <span>{{ n('siteForm.redirect.url') }}</span>
                <el-input v-model.trim="form.redirectUrl" class="nginx-mono-input" placeholder="https://example.com" autocomplete="off" spellcheck="false" />
                <small v-if="shown('redirectUrl')" class="nginx-field-error">{{ shown('redirectUrl') }}</small>
              </label>
              <div class="nginx-field-grid">
                <label class="nginx-field">
                  <span>{{ n('siteForm.redirect.code') }}</span>
                  <el-select v-model="form.redirectCode"><el-option v-for="code in redirectCodes" :key="code" :value="code" :label="n(`siteForm.redirect.codes.${code}`)" /></el-select>
                </label>
                <label class="nginx-switch-field"><el-switch v-model="form.redirectKeepPath" /><span>{{ n('siteForm.redirect.keepPath') }}</span></label>
              </div>
            </template>
          </section>

          <!-- Load balancing -->
          <section v-if="isProxy" class="nginx-form-section">
            <div class="nginx-section-head">
              <h3>{{ n('siteForm.lb.title') }}</h3>
              <el-switch v-model="form.loadBalance.enabled" :aria-label="n('siteForm.lb.title')" />
            </div>
            <Transition name="nginx-collapse">
              <div v-if="form.loadBalance.enabled" class="nginx-section-content">
                <div class="nginx-field-grid">
                  <label class="nginx-field">
                    <span>{{ n('siteForm.lb.method') }}</span>
                    <el-select v-model="form.loadBalance.method"><el-option v-for="method in methods" :key="method" :value="method" :label="n(`method.${method}`)" /></el-select>
                  </label>
                  <label class="nginx-field">
                    <span>{{ n('siteForm.lb.keepalive') }}</span>
                    <el-input-number v-model="form.loadBalance.keepalive" :min="0" :max="1024" :value-on-clear="null" controls-position="right" :placeholder="n('common.optional')" />
                  </label>
                </div>
                <UpstreamServersEditor v-model="form.loadBalance.servers" :show-validation="attempted" />
                <small v-if="shown('servers')" class="nginx-field-error">{{ shown('servers') }}</small>
                <p class="nginx-hint"><i class="i-mdi-information-outline" aria-hidden="true" /> {{ n('siteForm.lb.healthHint') }}</p>
              </div>
            </Transition>
          </section>

          <!-- HTTPS -->
          <section class="nginx-form-section">
            <div class="nginx-section-head">
              <h3>HTTPS</h3>
              <el-switch v-model="form.httpsEnabled" :aria-label="n('siteForm.httpsEnable')" />
            </div>
            <Transition name="nginx-collapse">
              <div v-if="form.httpsEnabled" class="nginx-section-content">
                <div class="nginx-field">
                  <span class="nginx-field-label-row">{{ n('siteForm.certificate') }}<button type="button" class="nginx-link-btn" @click="requestCertificate"><i class="i-mdi-plus" aria-hidden="true" />{{ n('toolbar.issueCert') }}</button></span>
                  <el-select v-model="form.certificateId" :loading="matching" filterable clearable :placeholder="n('siteForm.certificatePlaceholder')" :no-data-text="n('siteForm.noCertificate')">
                    <el-option v-for="option in certificateOptions" :key="option.id" :value="option.id" :label="option.label" />
                  </el-select>
                  <small v-if="shown('certificate')" class="nginx-field-error">{{ shown('certificate') }}</small>
                  <small v-else-if="!matching && !matches.length" class="nginx-hint">{{ n('siteForm.noCertificateHint') }}</small>
                </div>
                <div class="nginx-field-row">
                  <label class="nginx-switch-field"><el-switch v-model="form.forceHttps" /><span>{{ n('siteForm.forceHttps') }}</span></label>
                  <label class="nginx-switch-field"><el-switch v-model="form.hsts" /><span>HSTS</span></label>
                </div>
              </div>
            </Transition>
          </section>

          <!-- Cloudflare -->
          <section class="nginx-form-section">
            <div class="nginx-section-head">
              <h3>Cloudflare</h3>
            </div>
            <label class="nginx-switch-field"><el-switch v-model="form.cfRealIp" /><span>{{ n('siteForm.cfRealIp') }}</span></label>
            <small class="nginx-hint">{{ n('siteForm.cfRealIpHint') }}</small>
          </section>

          <!-- Access control -->
          <section class="nginx-form-section">
            <h3>{{ n('access.title') }}</h3>
            <div class="nginx-field-grid">
              <div class="nginx-field">
                <span>{{ n('access.allow') }}</span>
                <TagInput v-model="form.ipAllow" :validate="isValidIpOrCidr" :invalid-text="n('validation.ipIgnored')" :placeholder="n('access.ipPlaceholder')" :aria-label="n('access.allow')" />
              </div>
              <div class="nginx-field">
                <span>{{ n('access.deny') }}</span>
                <TagInput v-model="form.ipDeny" :validate="isValidIpOrCidr" :invalid-text="n('validation.ipIgnored')" :placeholder="n('access.ipPlaceholder')" :aria-label="n('access.deny')" />
              </div>
            </div>
            <small class="nginx-hint">{{ n('access.hint') }}</small>
            <div class="nginx-section-head is-sub">
              <span>{{ n('access.basicAuth') }}</span>
              <el-switch v-model="form.basicAuth.enabled" :aria-label="n('access.basicAuth')" />
            </div>
            <Transition name="nginx-collapse">
              <div v-if="form.basicAuth.enabled" class="nginx-section-content">
                <label class="nginx-field">
                  <span>{{ n('access.realm') }}</span>
                  <el-input v-model="form.basicAuth.realm" placeholder="Restricted" />
                </label>
                <div v-for="(user, index) in form.basicAuth.users" :key="index" class="nginx-auth-user">
                  <el-input v-model.trim="user.username" :placeholder="n('access.username')" :aria-label="n('access.username')" autocomplete="off" />
                  <el-input v-model="user.password" type="password" show-password autocomplete="new-password" :aria-label="n('access.password')"
                    :placeholder="user.hasPassword ? n('access.keepPassword') : n('access.password')" />
                  <button type="button" class="nginx-icon-btn is-danger" :title="n('common.delete')" :aria-label="n('common.delete')" @click="form.basicAuth.users.splice(index, 1)"><i class="i-mdi-trash-can-outline" aria-hidden="true" /></button>
                </div>
                <button type="button" class="nginx-add-row" @click="form.basicAuth.users.push({ username: '', password: '' })"><i class="i-mdi-account-plus-outline" aria-hidden="true" />{{ n('access.addUser') }}</button>
                <small v-if="shown('users')" class="nginx-field-error">{{ shown('users') }}</small>
              </div>
            </Transition>
          </section>

          <!-- Advanced -->
          <section class="nginx-form-section">
            <button type="button" class="nginx-disclosure" :aria-expanded="advancedOpen" @click="advancedOpen = !advancedOpen">
              <i :class="advancedOpen ? 'i-mdi-chevron-down' : 'i-mdi-chevron-right'" aria-hidden="true" />{{ n('siteForm.advanced') }}
            </button>
            <Transition name="nginx-collapse">
              <div v-if="advancedOpen" class="nginx-section-content">
                <div class="nginx-field-grid is-3">
                  <label class="nginx-field">
                    <span>{{ n('siteForm.listenPort') }}</span>
                    <el-input-number v-model="form.listenPort" :min="1" :max="65535" controls-position="right" />
                    <small v-if="shown('listenPort')" class="nginx-field-error">{{ shown('listenPort') }}</small>
                  </label>
                  <label class="nginx-field">
                    <span>{{ n('siteForm.httpsPort') }}</span>
                    <el-input-number v-model="form.httpsPort" :min="1" :max="65535" controls-position="right" />
                    <small v-if="shown('httpsPort')" class="nginx-field-error">{{ shown('httpsPort') }}</small>
                  </label>
                  <label class="nginx-field">
                    <span>{{ n('siteForm.maxBodySize') }}</span>
                    <el-input v-model="form.maxBodySize" class="nginx-mono-input" :placeholder="n('siteForm.inheritGlobal')" />
                    <small v-if="shown('maxBodySize')" class="nginx-field-error">{{ shown('maxBodySize') }}</small>
                  </label>
                  <label v-if="isProxy" class="nginx-field">
                    <span>{{ n('siteForm.proxyTimeout') }}</span>
                    <el-input-number v-model="form.proxyTimeout" :min="1" :max="86400" :value-on-clear="null" controls-position="right" :placeholder="n('siteForm.defaultTimeout')" />
                  </label>
                </div>
                <div v-if="isProxy" class="nginx-field">
                  <span>{{ n('siteForm.locations') }}</span>
                  <div v-for="(location, index) in form.locations" :key="index" class="nginx-location">
                    <el-input v-model.trim="location.path" class="nginx-mono-input" placeholder="/api" :aria-label="n('siteForm.locationPath')" />
                    <el-input v-model.trim="location.targetUrl" class="nginx-mono-input" placeholder="http://127.0.0.1:8080" :aria-label="n('siteForm.targetUrl')" />
                    <el-input v-model="location.hostHeader" class="nginx-mono-input" placeholder="$host" :aria-label="n('siteForm.hostHeader')" />
                    <label class="nginx-check"><el-switch v-model="location.websocket" size="small" />WS</label>
                    <button type="button" class="nginx-icon-btn is-danger" :title="n('common.delete')" :aria-label="n('common.delete')" @click="form.locations.splice(index, 1)"><i class="i-mdi-trash-can-outline" aria-hidden="true" /></button>
                    <small v-if="shown(`location${index}`)" class="nginx-field-error">{{ shown(`location${index}`) }}</small>
                  </div>
                  <button type="button" class="nginx-add-row" @click="form.locations.push({ path: '/', targetUrl: 'http://127.0.0.1:', websocket: false, hostHeader: null })"><i class="i-mdi-plus" aria-hidden="true" />{{ n('siteForm.addLocation') }}</button>
                </div>
                <label class="nginx-field">
                  <span>{{ n('siteForm.extraConfig') }}</span>
                  <el-input v-model="form.extraConfig" type="textarea" :autosize="{ minRows: 3, maxRows: 12 }" class="nginx-mono-input" placeholder="add_header X-Frame-Options SAMEORIGIN;" spellcheck="false" />
                  <small class="nginx-hint">{{ n('siteForm.extraConfigHint') }}</small>
                </label>
              </div>
            </Transition>
          </section>

          <section class="nginx-form-section">
            <label class="nginx-field">
              <span>{{ n('siteForm.remark') }}</span>
              <el-input v-model="form.remark" :placeholder="n('common.optional')" maxlength="200" />
            </label>
          </section>
          <button type="submit" hidden />
        </form>
      </Transition>
    </div>

    <template #footer>
      <div class="nginx-drawer-foot">
        <p v-if="error" class="nginx-inline-note is-error" role="alert">{{ error }}</p>
        <GhostBtn :disabled="saving" @click="visible = false">{{ n(createdStatic ? 'common.done' : 'common.cancel') }}</GhostBtn>
        <PrimaryBtn :loading="saving" @click="save"><i class="i-mdi-check" aria-hidden="true" />{{ n('siteForm.save') }}</PrimaryBtn>
      </div>
    </template>
  </el-drawer>
</template>
