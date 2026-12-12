import { tenantGet, tenantPost } from './tenant'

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

// ---- 1. Flexible Load Balancer ----

export interface OciLbIpAddress {
  ipAddress: string
  isPublic: boolean
}

export interface OciLbListener {
  name: string
  port: number
  protocol: string
  defaultBackendSetName: string
}

export interface OciLbBackend {
  name: string
  ipAddress: string
  port: number
  weight: number
  offline: boolean
  drain: boolean
}

export interface OciLbBackendSet {
  name: string
  policy: string
  healthProtocol?: string
  healthPort?: number
  healthUrlPath?: string
  backends: OciLbBackend[]
}

export interface OciLoadBalancerItem {
  id: string
  displayName: string
  lifecycleState: string
  healthStatus: string
  shapeName: string
  isPrivate: boolean
  isFreeTierEligible: boolean
  minBandwidthMbps: number | null
  maxBandwidthMbps: number | null
  ipAddresses: OciLbIpAddress[]
  subnetIds: string[]
  listeners: OciLbListener[]
  backendSets: OciLbBackendSet[]
  timeCreated: string | null
}

export interface OciCandidateSubnet {
  id: string
  displayName: string
  cidrBlock: string
  isPublic: boolean
}

export interface OciLoadBalancerOverview {
  tenantId: number
  region: string
  totalCount: number
  activeCount: number
  healthyCount: number
  freeTierCount: number
  loadBalancers: OciLoadBalancerItem[]
  candidateSubnets: OciCandidateSubnet[]
  warnings: string[]
}

export async function getOciLoadBalancerOverview(tenantId: string | number): Promise<OciLoadBalancerOverview> {
  const res = await tenantGet<ApiEnvelope<OciLoadBalancerOverview>>('/api/oci/load-balancer/overview', { tenantId })
  return unwrap(res, 'Failed to load Flexible Load Balancers')
}

export async function createOciLoadBalancer(payload: {
  tenantId: string | number
  displayName: string
  subnetIds: string[]
  isPrivate: boolean
  minBandwidthMbps: number
  maxBandwidthMbps: number
  listenerPort: number
  listenerProtocol: string
  backendIp?: string
  backendPort?: number | null
  healthCheckPath?: string
}): Promise<{ displayName: string; workRequestId: string | null }> {
  const res = await tenantPost<ApiEnvelope<{ displayName: string; workRequestId: string | null }>>(
    '/api/oci/load-balancer/create',
    payload,
  )
  return unwrap(res, 'Failed to create Flexible Load Balancer')
}

export async function addOciLbBackend(payload: {
  tenantId: string | number
  loadBalancerId: string
  backendSetName: string
  ipAddress: string
  port: number
  weight?: number
}): Promise<{ backendName: string; workRequestId: string | null }> {
  const res = await tenantPost<ApiEnvelope<{ backendName: string; workRequestId: string | null }>>(
    '/api/oci/load-balancer/backend/add',
    payload,
  )
  return unwrap(res, 'Failed to add backend server')
}

export async function removeOciLbBackend(payload: {
  tenantId: string | number
  loadBalancerId: string
  backendSetName: string
  backendName: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/load-balancer/backend/remove', payload)
  unwrap(res, 'Failed to remove backend server')
}

export async function deleteOciLoadBalancer(tenantId: string | number, loadBalancerId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/load-balancer/delete', { tenantId, loadBalancerId })
  unwrap(res, 'Failed to delete load balancer')
}

// ---- 2. OCI DNS ----

export interface OciDnsZoneItem {
  id: string
  name: string
  zoneType: string
  scope: string
  lifecycleState: string
  serial: number | null
  version: string | null
  isProtected: boolean
  timeCreated: string | null
}

export interface OciDnsZonesOverview {
  tenantId: number
  region: string
  totalCount: number
  activeCount: number
  zones: OciDnsZoneItem[]
}

export interface OciDnsRecordItem {
  domain: string
  rtype: string
  ttl: number
  rdata: string
  recordHash: string
  rrsetVersion: string | null
  isProtected: boolean
}

export interface OciDnsZoneRecordsResponse {
  zoneId: string
  zoneName: string
  nameservers: string[]
  totalRecords: number
  records: OciDnsRecordItem[]
}

export async function listOciDnsZones(tenantId: string | number): Promise<OciDnsZonesOverview> {
  const res = await tenantGet<ApiEnvelope<OciDnsZonesOverview>>('/api/oci/dns/zones', { tenantId })
  return unwrap(res, 'Failed to load OCI DNS zones')
}

export async function getOciDnsZoneRecords(
  tenantId: string | number,
  zoneNameOrId: string,
  rtype = 'ALL',
  keyword = '',
): Promise<OciDnsZoneRecordsResponse> {
  const res = await tenantGet<ApiEnvelope<OciDnsZoneRecordsResponse>>('/api/oci/dns/records', {
    tenantId,
    zoneNameOrId,
    rtype,
    keyword: keyword || undefined,
  })
  return unwrap(res, 'Failed to load DNS records')
}

export async function createOciDnsZone(
  tenantId: string | number,
  zoneName: string,
): Promise<{ id: string; name: string; nameservers: string[] }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; name: string; nameservers: string[] }>>(
    '/api/oci/dns/zone/create',
    { tenantId, zoneName },
  )
  return unwrap(res, 'Failed to create DNS zone')
}

export async function deleteOciDnsZone(tenantId: string | number, zoneNameOrId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/dns/zone/delete', { tenantId, zoneNameOrId })
  unwrap(res, 'Failed to delete DNS zone')
}

export async function addOciDnsRecord(payload: {
  tenantId: string | number
  zoneNameOrId: string
  zoneName: string
  domain: string
  rtype: string
  ttl: number
  rdata: string
}): Promise<{ domain: string; rtype: string; ttl: number; rdata: string }> {
  const res = await tenantPost<ApiEnvelope<{ domain: string; rtype: string; ttl: number; rdata: string }>>(
    '/api/oci/dns/record/add',
    payload,
  )
  return unwrap(res, 'Failed to add DNS record')
}

export async function deleteOciDnsRecord(payload: {
  tenantId: string | number
  zoneNameOrId: string
  domain: string
  rtype: string
  rdata: string
  recordHash?: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/dns/record/delete', payload)
  unwrap(res, 'Failed to delete DNS record')
}

// ---- 3. Autonomous Database (Always Free) ----

export interface OciAutonomousDbItem {
  id: string
  displayName: string
  dbName: string
  dbWorkload: string
  dbVersion: string
  lifecycleState: string
  lifecycleDetails: string
  isFreeTier: boolean
  computeModel: string
  computeCount: number | null
  dataStorageSizeInGBs: number | null
  usedDataStorageSizeInGBs: number | null
  isMtlsConnectionRequired: boolean
  serviceConsoleUrl: string | null
  sqlDevWebUrl?: string | null
  apexUrl?: string | null
  ordsUrl?: string | null
  mongoDbUrl?: string | null
  connectionStrings: Record<string, string>
  timeReclamationOfFreeAutonomousDatabase: string | null
  timeDeletionOfFreeAutonomousDatabase: string | null
  timeCreated: string | null
}

export interface OciAutonomousDbOverview {
  tenantId: number
  region: string
  totalCount: number
  availableCount: number
  stoppedCount: number
  freeTierCount: number
  databases: OciAutonomousDbItem[]
}

export async function getOciAdbOverview(tenantId: string | number): Promise<OciAutonomousDbOverview> {
  const res = await tenantGet<ApiEnvelope<OciAutonomousDbOverview>>('/api/oci/adb/overview', { tenantId })
  return unwrap(res, 'Failed to load Autonomous Databases')
}

export async function createOciAdb(payload: {
  tenantId: string | number
  displayName: string
  dbName: string
  dbWorkload: string
  adminPassword: string
  isFreeTier: boolean
  isMtlsConnectionRequired: boolean
  dbVersion?: string
}): Promise<{ id: string; displayName: string; dbName: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string; dbName: string }>>(
    '/api/oci/adb/create',
    payload,
  )
  return unwrap(res, 'Failed to create Autonomous Database')
}

export async function startOciAdb(tenantId: string | number, autonomousDatabaseId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/adb/start', { tenantId, autonomousDatabaseId })
  unwrap(res, 'Failed to start Autonomous Database')
}

export async function stopOciAdb(tenantId: string | number, autonomousDatabaseId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/adb/stop', { tenantId, autonomousDatabaseId })
  unwrap(res, 'Failed to stop Autonomous Database')
}

export async function restartOciAdb(tenantId: string | number, autonomousDatabaseId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/adb/restart', { tenantId, autonomousDatabaseId })
  unwrap(res, 'Failed to restart Autonomous Database')
}

export async function deleteOciAdb(tenantId: string | number, autonomousDatabaseId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/adb/delete', { tenantId, autonomousDatabaseId })
  unwrap(res, 'Failed to terminate Autonomous Database')
}
