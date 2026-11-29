import { computed, inject, onBeforeUnmount, onMounted, provide, ref, shallowRef, type InjectionKey } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage } from 'element-plus'
import {
  fetchCertificates, fetchProvisionContext, fetchRuntimeStatus, fetchSites, fetchStreams,
  isAbort, nginxErrorMessage,
  type CertStatus, type Certificate, type ProvisionContext, type RuntimeStatus, type Site, type SiteStatus, type SiteType, type StreamRule,
} from '@/api/nginx'

export type NginxTab = 'sites' | 'certs' | 'streams' | 'service'
export const NGINX_TABS: NginxTab[] = ['sites', 'certs', 'streams', 'service']
export type Tone = 'success' | 'warning' | 'danger' | 'neutral' | 'info'

export function mobileTone(tone: Tone): Exclude<Tone, 'info'> { return tone === 'info' ? 'neutral' : tone }

export interface SiteDrawerRequest { site: Site | null; initialType?: SiteType }
export interface CertificateDialogRequest { domains: string[]; provider?: 'LETS_ENCRYPT' | 'CF_ORIGIN' | 'UPLOAD' }

const STATUS_INTERVAL = 15000
let cachedStatus: RuntimeStatus | null = null

/** Page-wide state for the Nginx module; created by NginxView and injected by its panels. */
export function createNginxStore() {
  const status = shallowRef<RuntimeStatus | null>(cachedStatus)
  const statusLoading = ref(false)
  const statusError = ref('')
  const sites = ref<Site[]>([])
  const sitesState = ref({ loading: false, loaded: false, error: '' })
  const certificates = ref<Certificate[]>([])
  const certificatesState = ref({ loading: false, loaded: false, error: '' })
  const streams = ref<StreamRule[]>([])
  const streamsState = ref({ loading: false, loaded: false, error: '' })
  const provisionContext = shallowRef<ProvisionContext | null>(null)

  // Overlays (drawers/dialogs) pause background refreshes.
  const siteDrawer = shallowRef<SiteDrawerRequest | null>(null)
  const provisionOpen = ref(false)
  const certificateDialog = shallowRef<CertificateDialogRequest | null>(null)
  const streamDrawer = shallowRef<{ rule: StreamRule | null } | null>(null)
  const siteLogs = shallowRef<Site | null>(null)
  const extraOverlays = ref(0)
  const overlayOpen = computed(() => !!siteDrawer.value || provisionOpen.value || !!certificateDialog.value
    || !!streamDrawer.value || !!siteLogs.value || extraOverlays.value > 0)

  const controllers = new Map<string, AbortController>()
  function begin(key: string) {
    controllers.get(key)?.abort()
    const controller = new AbortController()
    controllers.set(key, controller)
    return controller
  }
  function end(key: string, controller: AbortController) {
    if (controllers.get(key) === controller) controllers.delete(key)
  }

  async function refreshStatus() {
    const controller = begin('status')
    statusLoading.value = true
    try {
      const next = await fetchRuntimeStatus({ signal: controller.signal })
      status.value = next
      cachedStatus = next
      statusError.value = ''
    } catch (cause) {
      if (!isAbort(cause)) statusError.value = nginxErrorMessage(cause, 'error')
    } finally {
      if (controllers.get('status') === controller) statusLoading.value = false
      end('status', controller)
    }
  }

  async function loadList<T>(key: string, state: typeof sitesState, target: { value: T[] }, fetcher: (signal: AbortSignal) => Promise<T[]>) {
    const controller = begin(key)
    state.value = { ...state.value, loading: true, error: '' }
    try {
      target.value = await fetcher(controller.signal)
      state.value = { loading: false, loaded: true, error: '' }
    } catch (cause) {
      if (isAbort(cause)) return
      state.value = { ...state.value, loading: false, error: nginxErrorMessage(cause, 'error') }
    } finally {
      end(key, controller)
    }
  }
  const reloadSites = () => loadList('sites', sitesState, sites, signal => fetchSites({ signal }))
  const reloadCertificates = () => loadList('certs', certificatesState, certificates, signal => fetchCertificates({ signal }))
  const reloadStreams = () => loadList('streams', streamsState, streams, signal => fetchStreams({ signal }))

  async function loadProvisionContext(force = false) {
    if (provisionContext.value && !force) return provisionContext.value
    const controller = begin('provision')
    try {
      provisionContext.value = await fetchProvisionContext({ signal: controller.signal })
    } finally { end('provision', controller) }
    return provisionContext.value
  }

  function upsert<T extends { id: number }>(target: { value: T[] }, item: T, prepend = true) {
    const index = target.value.findIndex(entry => entry.id === item.id)
    if (index >= 0) target.value.splice(index, 1, item)
    else if (prepend) target.value.unshift(item)
    else target.value.push(item)
  }
  function remove<T extends { id: number }>(target: { value: T[] }, id: number) {
    target.value = target.value.filter(entry => entry.id !== id)
  }

  // Coalesce status refreshes after bursts of local mutations.
  let statusSoon: ReturnType<typeof setTimeout> | undefined
  function refreshStatusSoon() {
    if (statusSoon) clearTimeout(statusSoon)
    statusSoon = setTimeout(() => { statusSoon = undefined; void refreshStatus() }, 400)
  }

  const store = {
    status, statusLoading, statusError, sites, sitesState, certificates, certificatesState, streams, streamsState,
    provisionContext, siteDrawer, provisionOpen, certificateDialog, streamDrawer, siteLogs, extraOverlays, overlayOpen,
    refreshStatus, refreshStatusSoon, reloadSites, reloadCertificates, reloadStreams, loadProvisionContext,
    upsertSite: (site: Site) => { upsert(sites, site); refreshStatusSoon() },
    removeSite: (id: number) => { remove(sites, id); refreshStatusSoon() },
    upsertCertificate: (cert: Certificate) => { upsert(certificates, cert); refreshStatusSoon() },
    removeCertificate: (id: number) => { remove(certificates, id); refreshStatusSoon() },
    upsertStream: (rule: StreamRule) => { upsert(streams, rule, false); refreshStatusSoon() },
    removeStream: (id: number) => { remove(streams, id); refreshStatusSoon() },
    openSite: (site: Site | null = null, initialType?: SiteType) => { siteDrawer.value = { site, initialType } },
    openProvision: () => { provisionOpen.value = true },
    openCertificate: (request: CertificateDialogRequest = { domains: [] }) => { certificateDialog.value = request },
    openStream: (rule: StreamRule | null = null) => { streamDrawer.value = { rule } },
    openSiteLogs: (site: Site) => { siteLogs.value = site },
  }

  // Status heartbeat: every 15s while the page is visible and nothing modal is open.
  let heartbeat: ReturnType<typeof setInterval> | undefined
  onMounted(() => {
    heartbeat = setInterval(() => {
      if (document.visibilityState === 'visible' && !overlayOpen.value && !statusLoading.value) void refreshStatus()
    }, STATUS_INTERVAL)
  })
  onBeforeUnmount(() => {
    if (heartbeat) clearInterval(heartbeat)
    if (statusSoon) clearTimeout(statusSoon)
    controllers.forEach(controller => controller.abort())
    controllers.clear()
  })

  return store
}

export type NginxStore = ReturnType<typeof createNginxStore>
const key: InjectionKey<NginxStore> = Symbol('nginx-store')
export function provideNginx(store: NginxStore) { provide(key, store) }
export function useNginx(): NginxStore {
  const store = inject(key)
  if (!store) throw new Error('Nginx store is not provided')
  return store
}

/** Shared translation + formatting helpers for the module. */
export function useNginxText() {
  const { t, te, locale } = useI18n()
  const n = (path: string, params: Record<string, unknown> = {}) => t(`nginxManagement.${path}`, params)
  const has = (path: string) => te(`nginxManagement.${path}`)
  const text = (value: string | null | undefined) => value?.trim() ? value : '—'
  const number = (value: number) => new Intl.NumberFormat(locale.value).format(value)
  function siteTone(value: SiteStatus): Tone {
    return value === 'APPLIED' ? 'success' : value === 'ERROR' ? 'danger' : value === 'PENDING' ? 'warning' : 'neutral'
  }
  function certTone(value: CertStatus): Tone {
    return value === 'VALID' ? 'success' : value === 'EXPIRING_SOON' ? 'warning' : value === 'PENDING' ? 'info' : 'danger'
  }
  function daysTone(days: number | null): Tone {
    if (days == null) return 'neutral'
    return days <= 0 ? 'danger' : days < 15 ? 'danger' : days < 30 ? 'warning' : 'success'
  }
  function daysLabel(days: number | null) {
    if (days == null) return '—'
    return days <= 0 ? n('certs.expired') : n('certs.daysLeft', { days })
  }
  function enumLabel(group: string, value: string | null | undefined) {
    if (!value) return '—'
    return has(`${group}.${value}`) ? n(`${group}.${value}`) : value
  }
  async function copy(value: string) {
    try {
      await navigator.clipboard.writeText(value)
      ElMessage.success(n('common.copied'))
    } catch {
      ElMessage.error(n('common.copyFailed'))
    }
  }
  return { t, n, has, text, number, siteTone, certTone, daysTone, daysLabel, enumLabel, copy, locale }
}

/** Parse the contract's "yyyy-MM-dd HH:mm:ss" (server local time) into epoch millis. */
export function parseTime(value: string | null | undefined): number | null {
  if (!value) return null
  const time = Date.parse(value.includes('T') ? value : value.replace(' ', 'T'))
  return Number.isNaN(time) ? null : time
}
export function formatDuration(ms: number): string {
  const seconds = Math.max(0, Math.round(ms / 1000))
  if (seconds < 60) return `${seconds}s`
  const minutes = Math.floor(seconds / 60)
  return `${minutes}m ${String(seconds % 60).padStart(2, '0')}s`
}
export function debounce<A extends unknown[]>(fn: (...args: A) => void, wait: number) {
  let timer: ReturnType<typeof setTimeout> | undefined
  const run = (...args: A) => {
    if (timer) clearTimeout(timer)
    timer = setTimeout(() => { timer = undefined; fn(...args) }, wait)
  }
  run.cancel = () => { if (timer) clearTimeout(timer); timer = undefined }
  return run
}
