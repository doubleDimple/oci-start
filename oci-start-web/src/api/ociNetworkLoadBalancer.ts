import { tenantGet, tenantPost } from './tenant'

export interface OciNlbIpAddress {
  ipAddress: string
  isPublic: boolean
  ipVersion: string
  reservedIpId: string | null
}

export interface OciNlbListener {
  name: string
  port: number
  protocol: string
  defaultBackendSetName: string
}

export interface OciNlbHealthChecker {
  protocol: string
  port: number
  urlPath: string | null
  intervalInMillis: number | null
  timeoutInMillis: number | null
  retries: number | null
}

export interface OciNlbBackend {
  name: string
  ipAddress: string | null
  targetId: string | null
  port: number
  weight: number
  isDrain: boolean
  isBackup: boolean
  isOffline: boolean
}

export interface OciNlbBackendSet {
  name: string
  policy: string
  isPreserveSource: boolean
  healthChecker?: OciNlbHealthChecker | null
  backends: OciNlbBackend[]
}

export interface OciNlbItem {
  id: string
  displayName: string
  lifecycleState: string
  healthStatus: string | null
  isPrivate: boolean
  isPreserveSourceDestination: boolean
  subnetId: string
  ipAddresses: OciNlbIpAddress[]
  listeners: OciNlbListener[]
  backendSets: OciNlbBackendSet[]
  listenerCount: number
  backendSetCount: number
  backendCount?: number
  timeCreated: string | null
}

export interface OciNlbSubnetOption {
  id: string
  displayName: string
  cidrBlock: string
  isPublic: boolean
}

export interface OciNlbReservedIpOption {
  id: string
  ipAddress: string
  displayName: string
}

export interface OciNlbInstanceTarget {
  instanceId: string
  displayName: string
  privateIp: string
  publicIp: string | null
  state: string
}

export interface OciNlbOverview {
  tenancyId: string
  region: string
  canManage: boolean
  summary: {
    totalCount: number
    activeCount: number
    publicCount: number
    privateCount: number
    freeLimit: number
  }
  nlbs: OciNlbItem[]
  subnets: OciNlbSubnetOption[]
  reservedIps: OciNlbReservedIpOption[]
  instanceTargets: OciNlbInstanceTarget[]
}

interface ApiEnvelope<T> {
  success?: boolean
  data?: T
  message?: string
  msg?: string
}

function unwrap<T>(res: ApiEnvelope<T> | T, fallback: string): T {
  if (res && typeof res === 'object' && 'success' in res) {
    const env = res as ApiEnvelope<T>
    if (env.success === false) {
      throw new Error(env.message || env.msg || fallback)
    }
    return env.data as T
  }
  return res as T
}

export async function getOciNlbOverview(tenantId: string | number): Promise<OciNlbOverview> {
  const res = await tenantGet<ApiEnvelope<OciNlbOverview>>('/api/oci/nlb/overview', { tenantId })
  return unwrap(res, '加载网络负载均衡器总览失败')
}

export async function getOciNlbDetail(tenantId: string | number, nlbId: string): Promise<OciNlbItem> {
  const res = await tenantGet<ApiEnvelope<OciNlbItem>>('/api/oci/nlb/detail', { tenantId, nlbId })
  return unwrap(res, '加载负载均衡器详情失败')
}

export async function createOciNlb(payload: {
  tenantId: string | number
  displayName: string
  subnetId: string
  isPrivate: boolean
  reservedIpId?: string
  isPreserveSourceDestination?: boolean
}): Promise<OciNlbItem> {
  const res = await tenantPost<ApiEnvelope<OciNlbItem>>('/api/oci/nlb/create', payload)
  return unwrap(res, '创建网络负载均衡器失败')
}

export async function deleteOciNlb(payload: { tenantId: string | number; nlbId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/delete', payload)
  unwrap(res, '删除网络负载均衡器失败')
}

export async function createOciNlbBackendSet(payload: {
  tenantId: string | number
  nlbId: string
  name: string
  policy: string
  isPreserveSource: boolean
  healthProtocol: string
  healthPort: number
  healthUrlPath?: string
  intervalInMillis?: number
  timeoutInMillis?: number
  retries?: number
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/backend-set/create', payload)
  unwrap(res, '创建后端集失败')
}

export async function deleteOciNlbBackendSet(payload: {
  tenantId: string | number
  nlbId: string
  backendSetName: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/backend-set/delete', payload)
  unwrap(res, '删除后端集失败')
}

export async function createOciNlbListener(payload: {
  tenantId: string | number
  nlbId: string
  name: string
  defaultBackendSetName: string
  port: number
  protocol: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/listener/create', payload)
  unwrap(res, '创建监听器失败')
}

export async function deleteOciNlbListener(payload: {
  tenantId: string | number
  nlbId: string
  listenerName: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/listener/delete', payload)
  unwrap(res, '删除监听器失败')
}

export async function createOciNlbBackend(payload: {
  tenantId: string | number
  nlbId: string
  backendSetName: string
  ipAddress?: string
  targetId?: string
  port: number
  weight: number
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/backend/create', payload)
  unwrap(res, '添加后端节点失败')
}

export async function deleteOciNlbBackend(payload: {
  tenantId: string | number
  nlbId: string
  backendSetName: string
  backendName: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/nlb/backend/delete', payload)
  unwrap(res, '移除后端节点失败')
}
