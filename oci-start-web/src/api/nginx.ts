import type { AxiosRequestConfig } from 'axios'
import request from './request'
import { tenantCsrfToken, tenantGet, tenantPost, tenantPut } from './tenant'

/* Contract: tasks/nginx-api-contract.md. Every JSON endpoint answers ApiResponse
   { success, message, data, code }; request.ts rejects success=false with the body. */

// ---- Tasks -------------------------------------------------------------------
export type TaskType = 'INSTALL' | 'CERTIFICATE' | 'PROVISION'
export type TaskStatus = 'RUNNING' | 'SUCCESS' | 'FAILED'
export type TaskStepStatus = 'PENDING' | 'RUNNING' | 'SUCCESS' | 'FAILED' | 'SKIPPED' | 'WARNING'
export interface TaskStep {
  key: string
  label: string
  status: TaskStepStatus
  detail: string | null
  startedAt: string | null
  finishedAt: string | null
}
export interface Task {
  id: string
  type: TaskType
  status: TaskStatus
  title: string
  steps: TaskStep[]
  logs: string[]
  result: Record<string, unknown> | null
  error: string | null
  createdAt: string
  finishedAt: string | null
}
export const TASK_STEP_KEYS: Record<TaskType, string[]> = {
  INSTALL: ['detect', 'install', 'configure', 'start', 'verify'],
  CERTIFICATE: ['order', 'challenge', 'propagation', 'validate', 'finalize', 'deploy'],
  PROVISION: ['precheck', 'dns', 'certificate', 'sslMode', 'site', 'reload', 'verify'],
}

// ---- Runtime -----------------------------------------------------------------
export type RuntimeMode = 'HOST' | 'DOCKER'
export type RuntimeProblem = 'NOT_ROOT' | 'NOT_LINUX' | 'NO_PACKAGE_MANAGER' | 'DOCKER_CLI_MISSING'
  | 'DOCKER_DAEMON_UNREACHABLE' | 'DATA_MOUNT_UNKNOWN' | 'CONTAINER_EXITED' | 'INCLUDE_MISSING'
export interface RuntimePort { port: number; listening: boolean | null; process: string | null }
export interface RuntimeStatus {
  mode: RuntimeMode
  installed: boolean
  running: boolean
  version: string | null
  flavor: 'nginx' | 'openresty' | null
  binary: string | null
  confPath: string | null
  managedDir: string
  includeInstalled: boolean
  canInstall: boolean
  canManage: boolean
  problem: RuntimeProblem | null
  problemDetail: string | null
  ports: RuntimePort[]
  sites: number
  enabledSites: number
  certificates: number
  expiringCertificates: number
  pendingChanges: boolean
  lastApplyAt: string | null
  lastApplyError: string | null
  streamSupported: boolean
  streamProblem: string | null
}
export type RuntimeAction = 'start' | 'stop' | 'restart' | 'reload' | 'test'
export interface RuntimeActionResult { ok: boolean; output: string }
export interface ApplyResult { applied: boolean; offline: boolean; version: number | null; output: string | null }

// ---- Sites -------------------------------------------------------------------
export type CertType = 'LETS_ENCRYPT' | 'CLOUDFLARE' | 'UPLOADED'
export type CertStatus = 'PENDING' | 'VALID' | 'EXPIRING_SOON' | 'EXPIRED' | 'ERROR'
export type SiteStatus = 'APPLIED' | 'PENDING' | 'ERROR' | 'DISABLED'
export interface SiteLocation { path: string; targetUrl: string; websocket: boolean; hostHeader: string | null }
export interface SiteCertificateBrief {
  id: number; domains: string[]; status: CertStatus; expireDate: string | null; daysLeft: number | null; type: CertType
}
export type SiteType = 'PROXY' | 'STATIC' | 'REDIRECT'
export type BalanceMethod = 'ROUND_ROBIN' | 'LEAST_CONN' | 'IP_HASH'
export type RedirectCode = 301 | 302 | 307 | 308
export interface UpstreamServer {
  address: string
  weight: number
  maxFails: number
  failTimeout: number
  backup: boolean
  down: boolean
}
export interface LoadBalance { enabled: boolean; method: BalanceMethod; servers: UpstreamServer[]; keepalive: number | null }
export interface BasicAuthUser { username: string; password: string | null; hasPassword?: boolean }
export interface BasicAuth { enabled: boolean; realm: string | null; users: BasicAuthUser[] }
export interface Site {
  id: number
  siteType: SiteType
  domain: string
  aliases: string[]
  /** Required for PROXY sites only. */
  targetUrl: string | null
  staticRoot: string | null
  staticIndex: string | null
  spaFallback: boolean
  redirectUrl: string | null
  redirectCode: RedirectCode
  redirectKeepPath: boolean
  loadBalance: LoadBalance | null
  ipAllow: string[]
  ipDeny: string[]
  basicAuth: BasicAuth
  websocket: boolean
  hostHeader: string | null
  locations: SiteLocation[]
  httpsEnabled: boolean
  certificateId: number | null
  forceHttps: boolean
  hsts: boolean
  cfRealIp: boolean
  listenPort: number
  httpsPort: number
  maxBodySize: string | null
  proxyTimeout: number | null
  extraConfig: string | null
  enabled: boolean
  status: SiteStatus
  cfManaged: boolean
  cfProxied: boolean | null
  cfZoneId: string | null
  remark: string | null
  certificate: SiteCertificateBrief | null
  createTime: string | null
  updateTime: string | null
}
export type SiteInput = Omit<Site, 'id' | 'status' | 'certificate' | 'createTime' | 'updateTime' | 'cfManaged' | 'cfProxied' | 'cfZoneId'>
export interface ProbeResult { reachable: boolean; latencyMs: number | null; statusCode: number | null; error: string | null }
export type LogType = 'access' | 'error'
export interface StaticUploadResult { files: number; root: string }

// ---- Streams -----------------------------------------------------------------
export type StreamProtocol = 'TCP' | 'UDP' | 'TCP_UDP'
export interface StreamRule {
  id: number
  name: string
  protocol: StreamProtocol
  listenPort: number
  servers: UpstreamServer[]
  method: BalanceMethod
  connectTimeout: number
  proxyTimeout: number
  ipAllow: string[]
  ipDeny: string[]
  enabled: boolean
  status: SiteStatus
  remark: string | null
  createTime: string | null
  updateTime: string | null
}
export type StreamInput = Omit<StreamRule, 'id' | 'status' | 'createTime' | 'updateTime'>
export interface StreamProbeResult { address: string; reachable: boolean | null; latencyMs: number | null; error: string | null }
export interface LogResult { lines: string[]; file: string }

// ---- Certificates ------------------------------------------------------------
export type KeyType = 'EC256' | 'RSA2048'
export type IssueProvider = 'LETS_ENCRYPT' | 'CF_ORIGIN'
export interface Certificate {
  id: number
  domain: string
  domains: string[]
  type: CertType
  keyType: KeyType | null
  status: CertStatus
  issuer: string | null
  issueDate: string | null
  expireDate: string | null
  daysLeft: number | null
  autoRenew: boolean
  email: string | null
  lastError: string | null
  taskId: string | null
  usedBy: { id: number; domain: string }[]
  createTime: string | null
  updateTime: string | null
}
export interface IssueInput { domains: string[]; provider: IssueProvider; keyType: KeyType; email?: string; autoRenew: boolean }
export interface AcmeSettings { email: string | null; staging: boolean }

// ---- Provision ---------------------------------------------------------------
export interface ProvisionContext {
  cloudflareReady: boolean
  cloudflareProblem: string | null
  publicIpv4: string | null
  zones: { id: string; name: string }[]
  defaultEmail: string | null
  panelPort: number
}
export type ProvisionProvider = 'AUTO' | 'LETS_ENCRYPT' | 'CF_ORIGIN' | 'EXISTING'
export interface ProvisionInput {
  zoneId: string
  zoneName: string
  subdomain: string
  targetUrl: string
  dns: { enabled: boolean; ip: string; proxied: boolean }
  https: {
    enabled: boolean
    provider: ProvisionProvider
    certificateId: number | null
    wildcard: boolean
    forceHttps: boolean
    fixSslMode: boolean
  }
  websocket: boolean
  cfRealIp: boolean
}

// ---- Config / history / global -------------------------------------------------
export interface ConfigFile { name: string; path: string; content: string }
export interface ConfigVersion { id: number; version: number; createdAt: string; current: boolean; reason: string | null }
export interface ConfigVersionDetail {
  id: number; version: number; createdAt: string; reason: string | null
  files: { name: string; content: string }[]
  diff: string
}
export interface GlobalSettings {
  gzip: boolean
  maxBodySize: string
  serverTokens: boolean
  cfIpRanges: string[]
  cfIpUpdatedAt: string | null
  ipDeny: string[]
}

// ---- Errors ------------------------------------------------------------------
export interface NginxErrorLine { file: string | null; line: number | null; message: string }
export interface NginxValidationFailure { message: string; nginxOutput: string; errorLine: NginxErrorLine | null }

/** Recognises the shared "Nginx 配置校验失败" shape that write endpoints return. */
export function nginxValidationFailure(cause: unknown): NginxValidationFailure | null {
  if (!cause || typeof cause !== 'object') return null
  const body = cause as { success?: unknown; message?: unknown; data?: unknown }
  if (body.success !== false || !body.data || typeof body.data !== 'object') return null
  const data = body.data as { nginxOutput?: unknown; errorLine?: unknown }
  if (typeof data.nginxOutput !== 'string') return null
  const line = data.errorLine && typeof data.errorLine === 'object' ? data.errorLine as Partial<NginxErrorLine> : null
  return {
    message: typeof body.message === 'string' ? body.message : '',
    nginxOutput: data.nginxOutput,
    errorLine: line ? {
      file: typeof line.file === 'string' ? line.file : null,
      line: typeof line.line === 'number' ? line.line : null,
      message: typeof line.message === 'string' ? line.message : '',
    } : null,
  }
}

/** Human-readable message for any rejected nginx request (ApiResponse body, Axios error or Error). */
export function nginxErrorMessage(cause: unknown, fallback: string): string {
  if (!cause) return fallback
  if (typeof cause === 'string') return cause || fallback
  const value = cause as { message?: unknown; response?: { data?: { message?: unknown } } }
  const remote = value.response?.data?.message
  if (typeof remote === 'string' && remote) return remote
  if (typeof value.message === 'string' && value.message && !/^Request failed with status code/.test(value.message)) return value.message
  return fallback
}

export function isAbort(cause: unknown): boolean {
  const value = cause as { name?: unknown; code?: unknown } | null
  return !!value && (value.name === 'CanceledError' || value.name === 'AbortError' || value.code === 'ERR_CANCELED')
}

// ---- Transport ---------------------------------------------------------------
export interface CallOptions { signal?: AbortSignal; silent?: boolean; timeout?: number }
interface Envelope<T> { success?: boolean; message?: string; data: T }

function config(options: CallOptions = {}, silentByDefault = false): AxiosRequestConfig {
  return { signal: options.signal, silent: options.silent ?? silentByDefault, timeout: options.timeout ?? 30000 }
}
const unwrap = <T>(body: Envelope<T>): T => body?.data
const get = async <T>(url: string, params?: Record<string, unknown>, options?: CallOptions, silent = false) =>
  unwrap(await tenantGet<Envelope<T>>(url, params, config(options, silent)))
const post = async <T>(url: string, data?: unknown, options?: CallOptions, silent = false) =>
  unwrap(await tenantPost<Envelope<T>>(url, data, config(options, silent)))
const put = async <T>(url: string, data?: unknown, options?: CallOptions, silent = false) =>
  unwrap(await tenantPut<Envelope<T>>(url, data, config(options, silent)))

function csrfHeaders(): Record<string, string> {
  const token = tenantCsrfToken()
  const name = document.querySelector<HTMLMetaElement>('meta[name="_csrf_header"]')?.content || 'X-CSRF-TOKEN'
  return token ? { [name]: token } : {}
}
async function del<T>(url: string, options?: CallOptions): Promise<T> {
  const body: unknown = await request.delete(url, { ...config(options), headers: csrfHeaders() })
  return unwrap(body as Envelope<T>)
}

const id = (value: number | string) => encodeURIComponent(String(value))
const list = <T>(value: T[] | null | undefined): T[] => Array.isArray(value) ? value : []

function normalizeSite(site: Site): Site {
  const auth = site.basicAuth
  return {
    ...site,
    siteType: site.siteType || 'PROXY',
    aliases: list(site.aliases),
    locations: list(site.locations),
    ipAllow: list(site.ipAllow),
    ipDeny: list(site.ipDeny),
    redirectCode: site.redirectCode || 301,
    loadBalance: site.loadBalance ? { ...site.loadBalance, servers: list(site.loadBalance.servers) } : null,
    basicAuth: { enabled: !!auth?.enabled, realm: auth?.realm ?? null, users: list(auth?.users) },
  }
}
function normalizeStream(rule: StreamRule): StreamRule {
  return { ...rule, servers: list(rule.servers), ipAllow: list(rule.ipAllow), ipDeny: list(rule.ipDeny) }
}
function normalizeGlobal(settings: GlobalSettings): GlobalSettings {
  return { ...settings, cfIpRanges: list(settings.cfIpRanges), ipDeny: list(settings.ipDeny) }
}
function normalizeCertificate(cert: Certificate): Certificate {
  return { ...cert, domains: list(cert.domains).length ? cert.domains : [cert.domain], usedBy: list(cert.usedBy) }
}
function normalizeTask(task: Task): Task {
  return { ...task, steps: list(task.steps), logs: list(task.logs) }
}

// ---- Endpoints ---------------------------------------------------------------
export const fetchTask = async (taskId: string, options?: CallOptions) =>
  normalizeTask(await get<Task>(`/ssl/tasks/${id(taskId)}`, undefined, options, true))

export const fetchRuntimeStatus = async (options?: CallOptions) => {
  const status = await get<RuntimeStatus>('/ssl/runtime/status', undefined, options, true)
  return { ...status, ports: list(status.ports), streamSupported: status.streamSupported !== false, streamProblem: status.streamProblem ?? null }
}
export const installRuntime = (options?: CallOptions) => post<{ taskId: string }>('/ssl/runtime/install', undefined, options)
export const runRuntimeAction = (action: RuntimeAction, options?: CallOptions) =>
  post<RuntimeActionResult>(`/ssl/runtime/action/${action}`, undefined, { timeout: 90000, ...options })
export const applyRuntime = (options?: CallOptions) => post<ApplyResult>('/ssl/runtime/apply', undefined, { timeout: 90000, ...options })

export const fetchSites = async (options?: CallOptions) =>
  list(await get<Site[]>('/ssl/sites', undefined, options, true)).map(normalizeSite)
export const fetchSite = async (siteId: number, options?: CallOptions) =>
  normalizeSite(await get<Site>(`/ssl/sites/${id(siteId)}`, undefined, options))
export const createSite = async (input: SiteInput, options?: CallOptions) =>
  normalizeSite(await post<Site>('/ssl/sites', input, { timeout: 90000, ...options }))
export const updateSite = async (siteId: number, input: SiteInput, options?: CallOptions) =>
  normalizeSite(await put<Site>(`/ssl/sites/${id(siteId)}`, input, { timeout: 90000, ...options }))
export const deleteSite = (siteId: number, options?: CallOptions) =>
  del<unknown>(`/ssl/sites/${id(siteId)}`, { timeout: 90000, ...options })
export const toggleSite = async (siteId: number, enabled: boolean, options?: CallOptions) =>
  normalizeSite(await post<Site>(`/ssl/sites/${id(siteId)}/toggle`, { enabled }, { timeout: 90000, ...options }))
export const probeSite = (siteId: number, options?: CallOptions) =>
  post<ProbeResult>(`/ssl/sites/${id(siteId)}/probe`, undefined, options)
export const previewSite = (input: SiteInput & { id?: number }, options?: CallOptions) =>
  post<{ content: string }>('/ssl/sites/preview', input, options, true)
/** Multipart upload of a .zip (≤100MB) that replaces the static site root. */
export async function uploadStaticSite(siteId: number, file: File, onProgress?: (percent: number) => void, signal?: AbortSignal) {
  const form = new FormData()
  form.append('file', file)
  const body: unknown = await request.post(`/ssl/sites/${id(siteId)}/static-upload`, form, {
    headers: csrfHeaders(), signal, silent: true, timeout: 600000,
    onUploadProgress: event => { if (event.total) onProgress?.(Math.round(event.loaded / event.total * 100)) },
  })
  return unwrap(body as Envelope<StaticUploadResult>)
}
export const fetchSiteLogs = (siteId: number, type: LogType, lines: number, options?: CallOptions) =>
  get<LogResult>(`/ssl/sites/${id(siteId)}/logs`, { type, lines }, options, true)

export const fetchStreams = async (options?: CallOptions) =>
  list(await get<StreamRule[]>('/ssl/streams', undefined, options, true)).map(normalizeStream)
export const createStream = async (input: StreamInput, options?: CallOptions) =>
  normalizeStream(await post<StreamRule>('/ssl/streams', input, { timeout: 90000, ...options }))
export const updateStream = async (streamId: number, input: StreamInput, options?: CallOptions) =>
  normalizeStream(await put<StreamRule>(`/ssl/streams/${id(streamId)}`, input, { timeout: 90000, ...options }))
export const deleteStream = (streamId: number, options?: CallOptions) =>
  del<unknown>(`/ssl/streams/${id(streamId)}`, { timeout: 90000, ...options })
export const toggleStream = async (streamId: number, enabled: boolean, options?: CallOptions) =>
  normalizeStream(await post<StreamRule>(`/ssl/streams/${id(streamId)}/toggle`, { enabled }, { timeout: 90000, ...options }))
export const probeStream = async (streamId: number, options?: CallOptions) =>
  list((await post<{ results: StreamProbeResult[] }>(`/ssl/streams/${id(streamId)}/probe`, undefined, { timeout: 60000, ...options }))?.results)

export const fetchCertificates = async (options?: CallOptions) =>
  list(await get<Certificate[]>('/ssl/certificates', undefined, options, true)).map(normalizeCertificate)
export const fetchCertificate = async (certId: number, options?: CallOptions) =>
  normalizeCertificate(await get<Certificate>(`/ssl/certificates/${id(certId)}`, undefined, options, true))
export const issueCertificate = async (input: IssueInput, options?: CallOptions) => {
  const result = await post<{ certificate: Certificate; taskId: string }>('/ssl/certificates/issue', input, options)
  return { ...result, certificate: normalizeCertificate(result.certificate) }
}
export const uploadCertificate = async (certPem: string, keyPem: string, options?: CallOptions) =>
  normalizeCertificate(await post<Certificate>('/ssl/certificates/upload', { certPem, keyPem }, options))
export const renewCertificate = (certId: number, options?: CallOptions) =>
  post<{ taskId: string }>(`/ssl/certificates/${id(certId)}/renew`, undefined, options)
export const setCertificateAutoRenew = (certId: number, enabled: boolean, options?: CallOptions) =>
  put<unknown>(`/ssl/certificates/${id(certId)}/auto-renew`, { enabled }, options)
export const deleteCertificate = (certId: number, options?: CallOptions) =>
  del<unknown>(`/ssl/certificates/${id(certId)}`, options)
export const matchCertificates = async (domain: string, options?: CallOptions) =>
  list(await get<Certificate[]>('/ssl/certificates/match', { domain }, options, true)).map(normalizeCertificate)
export const fetchAcmeSettings = (options?: CallOptions) => get<AcmeSettings>('/ssl/certificates/settings', undefined, options, true)
export const saveAcmeSettings = (settings: AcmeSettings, options?: CallOptions) => put<unknown>('/ssl/certificates/settings', settings, options)
/** The ZIP contains the private key; the server requires a fresh export verification code. */
export const downloadCertificate = (certId: number, verifyCode: string, signal?: AbortSignal) =>
  tenantGet<Blob>(`/ssl/certificates/${id(certId)}/download`, undefined, {
    responseType: 'blob', signal, timeout: 60000, headers: { 'X-Verify-Code': verifyCode },
  })

export const fetchProvisionContext = async (options?: CallOptions) => {
  const context = await get<ProvisionContext>('/ssl/provision/context', undefined, { timeout: 45000, ...options }, true)
  return { ...context, zones: list(context.zones) }
}
export const startProvision = (input: ProvisionInput, options?: CallOptions) => post<{ taskId: string }>('/ssl/provision', input, options)

export const fetchConfigFiles = async (options?: CallOptions) => list(await get<ConfigFile[]>('/ssl/config/files', undefined, options, true))
export const fetchConfigHistory = async (options?: CallOptions) => list(await get<ConfigVersion[]>('/ssl/config/history', undefined, options, true))
export const fetchConfigVersion = async (versionId: number, options?: CallOptions) => {
  const detail = await get<ConfigVersionDetail>(`/ssl/config/history/${id(versionId)}`, undefined, options, true)
  return { ...detail, files: list(detail.files), diff: detail.diff || '' }
}
export const fetchGlobalSettings = async (options?: CallOptions) =>
  normalizeGlobal(await get<GlobalSettings>('/ssl/config/global', undefined, options, true))
export const saveGlobalSettings = (settings: GlobalSettings, options?: CallOptions) =>
  put<GlobalSettings | null>('/ssl/config/global', settings, { timeout: 90000, ...options })
export const refreshCloudflareIps = async (options?: CallOptions) =>
  normalizeGlobal(await post<GlobalSettings>('/ssl/config/global/refresh-cf-ips', undefined, { timeout: 45000, ...options }))
export const fetchGlobalLogs = (type: LogType, lines: number, options?: CallOptions) =>
  get<LogResult>('/ssl/logs', { type, lines }, options, true)

// ---- Client-side validation (mirrors contract rules) ---------------------------
const DOMAIN_RE = /^(\*\.)?(?!-)[a-z0-9-]{1,63}(?<!-)(\.(?!-)[a-z0-9-]{1,63}(?<!-))+$/i
export const isValidDomain = (value: string) => value.length <= 253 && DOMAIN_RE.test(value.trim())
export const isValidTargetUrl = (value: string) => /^https?:\/\/[^\s/:?#]+(:\d{1,5})?(\/[^\s]*)?$/i.test(value.trim())
export const isValidUpstreamAddress = (value: string) => /^(\[[0-9a-f:.]+\]|[a-z0-9.-]+):\d{1,5}$/i.test(value.trim())
/** IPv4/IPv6 address or CIDR, as accepted by nginx allow/deny. */
export function isValidIpOrCidr(value: string): boolean {
  const [ip, mask, extra] = value.trim().split('/')
  if (extra !== undefined || !ip) return false
  if (isValidIpv4(ip)) return mask === undefined || (/^\d{1,2}$/.test(mask) && Number(mask) <= 32)
  if (!/^[0-9a-f:.]+$/i.test(ip) || !ip.includes(':')) return false
  return mask === undefined || (/^\d{1,3}$/.test(mask) && Number(mask) <= 128)
}
export const isValidIpv4 = (value: string) => /^(25[0-5]|2[0-4]\d|1?\d?\d)(\.(25[0-5]|2[0-4]\d|1?\d?\d)){3}$/.test(value.trim())
/** Wildcards cover exactly one label: *.example.com covers a.example.com but not example.com. */
export function certificateCovers(domains: string[], domain: string): boolean {
  const target = domain.trim().toLowerCase()
  return domains.some(entry => {
    const value = entry.toLowerCase()
    if (value === target) return true
    if (!value.startsWith('*.')) return false
    const suffix = value.slice(1)
    return target.endsWith(suffix) && !target.slice(0, -suffix.length).includes('.') && target.length > suffix.length
  })
}
