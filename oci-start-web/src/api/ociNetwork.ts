import { tenantGet, tenantPost } from './tenant'

export interface OciNetworkSummary {
  vcnCount: number
  subnetCount: number
  routeTableCount: number
  securityListCount: number
  internetGatewayCount: number
  natGatewayCount: number
  serviceGatewayCount: number
  gatewayCount: number
  nsgCount: number
  publicIpCount: number
}

export interface OciVcnItem {
  id: string
  displayName: string
  compartmentId: string
  cidrBlock: string
  cidrBlocks: string[]
  ipv6CidrBlocks: string[]
  dnsLabel: string
  vcnDomainName: string
  defaultRouteTableId: string
  defaultSecurityListId: string
  defaultDhcpOptionsId: string
  lifecycleState: string
  timeCreated: string
  subnetCount?: number
  routeTableCount?: number
  securityListCount?: number
  internetGatewayCount?: number
  natGatewayCount?: number
  serviceGatewayCount?: number
  gatewayCount?: number
  nsgCount?: number
}

export interface OciPublicIpItem {
  id: string
  displayName: string
  ipAddress: string
  lifetime: string
  scope: string
  lifecycleState: string
  assignedEntityType: string
  assignedEntityId: string
  compartmentId: string
  timeCreated: string
}

export interface OciNetworkOverview {
  tenantId: string
  tenancyName: string
  region: string
  rootCompartmentId: string
  canManage: boolean
  summary: OciNetworkSummary
  vcns: OciVcnItem[]
  publicIps: OciPublicIpItem[]
}

export interface OciSubnetItem {
  id: string
  displayName: string
  compartmentId: string
  vcnId: string
  cidrBlock: string
  ipv6CidrBlock: string
  ipv6CidrBlocks: string[]
  availabilityDomain: string
  accessType: 'PUBLIC' | 'PRIVATE'
  prohibitPublicIpOnVnic: boolean
  prohibitInternetIngress: boolean
  routeTableId: string
  routeTableName: string
  securityListIds: string[]
  securityListNames: string[]
  dhcpOptionsId: string
  dnsLabel: string
  subnetDomainName: string
  virtualRouterIp: string
  lifecycleState: string
  timeCreated: string
}

export interface OciRouteRuleItem {
  index: number
  destination: string
  destinationType: string
  networkEntityId: string
  networkEntityType: string
  networkEntityName: string
  description: string
}

export interface OciRouteTableItem {
  id: string
  displayName: string
  compartmentId: string
  isDefault: boolean
  lifecycleState: string
  timeCreated: string
  routeRules: OciRouteRuleItem[]
}

export interface OciSecurityRuleItem {
  index?: number
  id?: string
  direction?: string
  source?: string
  sourceType?: string
  destination?: string
  destinationType?: string
  protocol: string
  protocolLabel: string
  isStateless: boolean
  portRange: string
  icmpInfo: string
  description: string
}

export interface OciSecurityListItem {
  id: string
  displayName: string
  compartmentId: string
  isDefault: boolean
  lifecycleState: string
  timeCreated: string
  ingressSecurityRules: OciSecurityRuleItem[]
  egressSecurityRules: OciSecurityRuleItem[]
}

export interface OciInternetGatewayItem {
  id: string
  displayName: string
  isEnabled: boolean
  lifecycleState: string
  timeCreated: string
}

export interface OciNatGatewayItem {
  id: string
  displayName: string
  natIp: string
  blockTraffic: boolean
  lifecycleState: string
  timeCreated: string
}

export interface OciServiceGatewayItem {
  id: string
  displayName: string
  blockTraffic: boolean
  services: string[]
  lifecycleState: string
  timeCreated: string
}

export interface OciNsgItem {
  id: string
  displayName: string
  lifecycleState: string
  timeCreated: string
  ruleCount: number
  rules: OciSecurityRuleItem[]
}

export interface OciDhcpOptionsItem {
  id: string
  displayName: string
  isDefault: boolean
  lifecycleState: string
  timeCreated: string
  options: string[]
}

export interface OciVcnDetail {
  canManage: boolean
  vcn: OciVcnItem
  subnets: OciSubnetItem[]
  routeTables: OciRouteTableItem[]
  securityLists: OciSecurityListItem[]
  internetGateways: OciInternetGatewayItem[]
  natGateways: OciNatGatewayItem[]
  serviceGateways: OciServiceGatewayItem[]
  nsgs: OciNsgItem[]
  dhcpOptions: OciDhcpOptionsItem[]
}

interface ApiEnvelope<T> {
  success?: boolean
  data?: T
  error?: string
  message?: string
}

function unwrap<T>(res: ApiEnvelope<T>, fallback: string): T {
  if (!res || res.success !== true) {
    throw new Error(res?.error || res?.message || fallback)
  }
  return res.data as T
}

export async function getOciNetworkOverview(tenantId: string, signal?: AbortSignal): Promise<OciNetworkOverview> {
  const res = await tenantGet<ApiEnvelope<OciNetworkOverview>>(
    '/api/oci/network/overview',
    { tenantId },
    { signal, timeout: 60000 },
  )
  return unwrap(res, 'Failed to load network overview')
}

export async function getOciVcnDetail(
  tenantId: string,
  vcnId: string,
  compartmentId?: string,
  signal?: AbortSignal,
): Promise<OciVcnDetail> {
  const res = await tenantGet<ApiEnvelope<OciVcnDetail>>(
    '/api/oci/network/vcn-detail',
    { tenantId, vcnId, compartmentId: compartmentId || undefined },
    { signal, timeout: 60000 },
  )
  return unwrap(res, 'Failed to load VCN detail')
}

export async function createOciVcn(payload: {
  tenantId: string
  displayName: string
  cidrBlock: string
  dnsLabel?: string
  isIpv6Enabled?: boolean
  quickSetup?: boolean
}): Promise<OciVcnItem> {
  const res = await tenantPost<ApiEnvelope<OciVcnItem>>('/api/oci/network/vcn/create', payload, { timeout: 60000 })
  return unwrap(res, 'Failed to create VCN')
}

export async function deleteOciVcn(tenantId: string, vcnId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/vcn/delete', { tenantId, vcnId }, { timeout: 45000 })
  unwrap(res, 'Failed to delete VCN')
}

export async function createOciSubnet(payload: {
  tenantId: string
  vcnId: string
  compartmentId?: string
  displayName: string
  cidrBlock: string
  prohibitPublicIpOnVnic: boolean
  routeTableId?: string
  securityListId?: string
  dnsLabel?: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/subnet/create', payload, { timeout: 45000 })
  unwrap(res, 'Failed to create subnet')
}

export async function deleteOciSubnet(tenantId: string, subnetId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/subnet/delete', { tenantId, subnetId }, { timeout: 45000 })
  unwrap(res, 'Failed to delete subnet')
}

export async function mutateOciRouteRule(payload: {
  tenantId: string
  routeTableId: string
  action: 'add' | 'delete'
  destination?: string
  destinationType?: string
  networkEntityId?: string
  description?: string
  ruleIndex?: number
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/route-table/rules', payload, { timeout: 45000 })
  unwrap(res, 'Failed to update route table')
}

export async function mutateOciSecurityRule(payload: {
  tenantId: string
  securityListId: string
  direction: 'ingress' | 'egress'
  action: 'add' | 'delete'
  cidr?: string
  protocol?: string
  portMin?: number | null
  portMax?: number | null
  isStateless?: boolean
  description?: string
  ruleIndex?: number
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/security-list/rules', payload, { timeout: 45000 })
  unwrap(res, 'Failed to update security list')
}

export async function mutateOciInternetGateway(payload: {
  tenantId: string
  vcnId?: string
  compartmentId?: string
  gatewayId?: string
  action: 'create' | 'toggle' | 'delete'
  displayName?: string
  isEnabled?: boolean
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/internet-gateway/action', payload, { timeout: 45000 })
  unwrap(res, 'Failed to update internet gateway')
}

export async function mutateOciNatGateway(payload: {
  tenantId: string
  vcnId?: string
  compartmentId?: string
  gatewayId?: string
  action: 'create' | 'delete'
  displayName?: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/nat-gateway/action', payload, { timeout: 45000 })
  unwrap(res, 'Failed to update NAT gateway')
}

export async function createOciReservedPublicIp(payload: {
  tenantId: string
  compartmentId?: string
  displayName?: string
  privateIpId?: string
}): Promise<OciPublicIpItem> {
  const res = await tenantPost<ApiEnvelope<OciPublicIpItem>>('/api/oci/network/public-ip/create', payload, { timeout: 45000 })
  return unwrap(res, 'Failed to create reserved public IP')
}

export async function updateOciReservedPublicIp(payload: {
  tenantId: string
  publicIpId: string
  displayName?: string
  privateIpId?: string
  unassign?: boolean
}): Promise<OciPublicIpItem> {
  const res = await tenantPost<ApiEnvelope<OciPublicIpItem>>('/api/oci/network/public-ip/update', payload, { timeout: 45000 })
  return unwrap(res, 'Failed to update reserved public IP')
}

export async function deleteOciReservedPublicIp(tenantId: string, publicIpId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/network/public-ip/delete', { tenantId, publicIpId }, { timeout: 45000 })
  unwrap(res, 'Failed to delete reserved public IP')
}
