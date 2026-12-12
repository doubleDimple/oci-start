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

// ---- 1. Support Management (CIMS) ----

export interface OciSupportIncidentItem {
  key: string
  ticketNumber: string
  title: string
  severity: string
  problemType: string
  lifecycleState: string
  lifecycleDetails: string | null
  timeCreated: string | null
  timeUpdated: string | null
  isWritePermitted: boolean | null
}

export interface OciSupportActivityItem {
  id: string | null
  comments: string
  activityType: string | null
  activityAuthor: string | null
  timeCreated: string | null
}

export interface OciSupportIncidentDetail extends OciSupportIncidentItem {
  description: string
  activities: OciSupportActivityItem[]
}

export interface OciSupportOverview {
  tenancyId: string
  region: string
  homeRegion: string
  problemType: string
  summary: {
    totalIncidents: number
    activeCount: number
    closedCount: number
  }
  incidents: OciSupportIncidentItem[]
  warnings: string[]
}

export interface OciSupportIssueType {
  key: string
  name: string
}

export interface OciSupportSubCategory {
  key: string
  name: string
  issueTypes: OciSupportIssueType[]
}

export interface OciSupportCategory {
  key: string
  name: string
  description: string | null
  subCategories: OciSupportSubCategory[]
}

export async function getOciSupportOverview(
  tenantId: string | number,
  problemType = 'TECH',
  lifecycleState = 'ALL',
): Promise<OciSupportOverview> {
  const res = await tenantGet<ApiEnvelope<OciSupportOverview>>('/api/oci/support/overview', {
    tenantId,
    problemType,
    lifecycleState,
  })
  return unwrap(res, 'Failed to load support tickets')
}

export async function getOciSupportDetail(
  tenantId: string | number,
  incidentKey: string,
  problemType = 'TECH',
): Promise<OciSupportIncidentDetail> {
  const res = await tenantGet<ApiEnvelope<OciSupportIncidentDetail>>('/api/oci/support/detail', {
    tenantId,
    incidentKey,
    problemType,
  })
  return unwrap(res, 'Failed to load ticket details')
}

export async function listOciSupportCategories(
  tenantId: string | number,
  problemType = 'TECH',
): Promise<OciSupportCategory[]> {
  const res = await tenantGet<ApiEnvelope<OciSupportCategory[]>>('/api/oci/support/categories', {
    tenantId,
    problemType,
  })
  return unwrap(res, 'Failed to load support categories') || []
}

export async function createOciSupportIncident(payload: {
  tenantId: string | number
  problemType: string
  severity: string
  title: string
  description: string
  categoryKey: string
  subCategoryKey: string
  issueTypeKey: string
}): Promise<{ key: string; ticketNumber: string; title: string }> {
  const res = await tenantPost<ApiEnvelope<{ key: string; ticketNumber: string; title: string }>>(
    '/api/oci/support/create',
    payload,
  )
  return unwrap(res, 'Failed to create support ticket')
}

export async function updateOciSupportIncident(payload: {
  tenantId: string | number
  incidentKey: string
  problemType: string
  actionType: 'NOTES' | 'CLOSE' | 'REOPEN'
  comments: string
}): Promise<{ key: string; lifecycleState: string | null }> {
  const res = await tenantPost<ApiEnvelope<{ key: string; lifecycleState: string | null }>>(
    '/api/oci/support/comment',
    payload,
  )
  return unwrap(res, 'Failed to update support ticket')
}

// ---- 2. Network Path Analyzer (VnMonitoring) ----

export interface OciPathRoutingAction {
  action: string
  actionType: string | null
  evaluatedVcnRouteTableId?: string
  evaluatedDrgRouteTableId?: string
}

export interface OciPathSecurityAction {
  action: string
  actionType: string | null
  evaluatedSecurityListIds?: string[]
  evaluatedNsgIds?: string[]
}

export interface OciPathTrafficNode {
  hopIndex: number
  direction: 'FORWARD' | 'RETURN'
  visible: boolean
  entityId: string
  entityType: string
  transformationDescription: string
  routingAction: OciPathRoutingAction | null
  ingressSecurityAction: OciPathSecurityAction | null
  egressSecurityAction: OciPathSecurityAction | null
  zprIngressSecurityAction?: OciPathSecurityAction | null
  zprEgressSecurityAction?: OciPathSecurityAction | null
  blocked: boolean
  blockReasons: string[]
}

export interface OciPathTrafficRoute {
  direction: 'FORWARD' | 'RETURN'
  reachabilityStatus: string
  description: string
  hopCount: number
  nodes: OciPathTrafficNode[]
}

export interface OciPathAnalysisResult {
  tenantId: number
  region: string
  workRequestId: string
  workRequestStatus: string
  percentComplete: number
  protocol: string
  protocolNumber: number
  biDirectional: boolean
  sourceSummary: string
  destinationSummary: string
  analyzedAt: string
  summaryStatus: string
  overallReachable: boolean
  paths: Array<{
    forwardRoute: OciPathTrafficRoute | null
    returnRoute: OciPathTrafficRoute | null
  }>
  blockingHops: OciPathTrafficNode[]
}

export interface OciSavedPathTest {
  id: string
  displayName: string
  protocolNumber: number
  protocol: string
  sourceSummary: string
  destinationSummary: string
  sourceEndpoint: { type: string; address?: string; vnicId?: string }
  destinationEndpoint: { type: string; address?: string; vnicId?: string }
  protocolParameters: { sourcePort?: number; destPort?: number; icmpType?: number; icmpCode?: number }
  biDirectional: boolean
  lifecycleState: string
  timeCreated: string | null
}

export interface OciSavedPathTestsOverview {
  tenantId: number
  region: string
  totalCount: number
  tests: OciSavedPathTest[]
}

export async function runOciNetworkPathAnalysis(payload: {
  tenantId: string | number
  sourceType: 'IP' | 'VNIC'
  sourceAddress?: string
  sourceVnicId?: string
  destType: 'IP' | 'VNIC'
  destAddress?: string
  destVnicId?: string
  protocol: 'TCP' | 'UDP' | 'ICMP'
  sourcePort?: number | null
  destPort?: number | null
  icmpType?: number | null
  icmpCode?: number | null
  biDirectional: boolean
}): Promise<OciPathAnalysisResult> {
  const res = await tenantPost<ApiEnvelope<OciPathAnalysisResult>>('/api/oci/network-path/analyze', payload)
  return unwrap(res, 'Network path analysis failed')
}

export async function listOciSavedPathTests(tenantId: string | number): Promise<OciSavedPathTestsOverview> {
  const res = await tenantGet<ApiEnvelope<OciSavedPathTestsOverview>>('/api/oci/network-path/tests', { tenantId })
  return unwrap(res, 'Failed to load saved path tests')
}

export async function saveOciPathTest(payload: {
  tenantId: string | number
  displayName: string
  sourceType: 'IP' | 'VNIC'
  sourceAddress?: string
  sourceVnicId?: string
  destType: 'IP' | 'VNIC'
  destAddress?: string
  destVnicId?: string
  protocol: 'TCP' | 'UDP' | 'ICMP'
  sourcePort?: number | null
  destPort?: number | null
  icmpType?: number | null
  icmpCode?: number | null
  biDirectional: boolean
}): Promise<{ id: string; displayName: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string }>>(
    '/api/oci/network-path/test/save',
    payload,
  )
  return unwrap(res, 'Failed to save path test')
}

export async function deleteOciPathTest(tenantId: string | number, testId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/network-path/test/delete', { tenantId, testId })
  unwrap(res, 'Failed to delete path test')
}

// ---- 3. Resource Scheduler ----

export interface OciScheduleItem {
  id: string
  displayName: string
  description: string
  action: string
  recurrenceType: string
  recurrenceDetails: string
  localTimeZone: string
  lifecycleState: string
  lastRunStatus: string | null
  timeLastRun: string | null
  timeNextRun: string | null
  timeCreated: string | null
  resourceIds: string[]
  resourceCount: number
}

export interface OciCandidateInstance {
  id: string
  displayName: string
  shape: string
  lifecycleState: string
}

export interface OciSchedulerOverview {
  tenantId: number
  tenantName: string | null
  region: string
  totalCount: number
  activeCount: number
  inactiveCount: number
  startActionCount: number
  stopActionCount: number
  schedules: OciScheduleItem[]
  candidateInstances: OciCandidateInstance[]
  warnings: string[]
}

export async function getOciSchedulerOverview(tenantId: string | number): Promise<OciSchedulerOverview> {
  const res = await tenantGet<ApiEnvelope<OciSchedulerOverview>>('/api/oci/scheduler/overview', { tenantId })
  return unwrap(res, 'Failed to load resource schedules')
}

export async function createOciSchedule(payload: {
  tenantId: string | number
  displayName: string
  description?: string
  action: 'START_RESOURCE' | 'STOP_RESOURCE' | 'BACKUP_RESOURCE'
  recurrenceType: 'CRON' | 'ICAL'
  recurrenceDetails: string
  resourceIds: string[]
  localTimeZone: string
}): Promise<{ id: string; displayName: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string }>>(
    '/api/oci/scheduler/create',
    payload,
  )
  return unwrap(res, 'Failed to create schedule')
}

export async function activateOciSchedule(tenantId: string | number, scheduleId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/scheduler/activate', { tenantId, scheduleId })
  unwrap(res, 'Failed to activate schedule')
}

export async function deactivateOciSchedule(tenantId: string | number, scheduleId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/scheduler/deactivate', { tenantId, scheduleId })
  unwrap(res, 'Failed to deactivate schedule')
}

export async function deleteOciSchedule(tenantId: string | number, scheduleId: string): Promise<void> {
  const res = await tenantPost<ApiEnvelope<string>>('/api/oci/scheduler/delete', { tenantId, scheduleId })
  unwrap(res, 'Failed to delete schedule')
}

// ---- 4. Email Delivery HTTPS Submission ----

export interface OciApprovedSenderItem {
  id: string
  emailAddress: string
  lifecycleState: string
  timeCreated: string | null
}

export interface OciEmailHttpSendersOverview {
  tenantId: number
  tenantName: string | null
  region: string
  totalSenders: number
  activeSenders: number
  senders: OciApprovedSenderItem[]
  httpSubmitEndpoint: string | null
  smtpSubmitEndpoint: string | null
  warnings: string[]
}

export interface OciEmailHttpReceipt {
  messageId: string | null
  envelopeId: string | null
  opcRequestId: string | null
  suppressedRecipients: string[]
  httpSubmitEndpoint: string | null
  recipientCount: number
  submittedAt: string
}

export async function listOciEmailHttpSenders(tenantId: string | number): Promise<OciEmailHttpSendersOverview> {
  const res = await tenantGet<ApiEnvelope<OciEmailHttpSendersOverview>>('/api/oci/email-http/senders', { tenantId })
  return unwrap(res, 'Failed to load approved senders')
}

export async function submitOciEmailHttp(payload: {
  tenantId: string | number
  fromEmail: string
  fromName?: string
  toEmails: string[]
  ccEmails?: string[]
  bccEmails?: string[]
  subject: string
  bodyText?: string
  bodyHtml?: string
  replyTo?: string
}): Promise<OciEmailHttpReceipt> {
  const res = await tenantPost<ApiEnvelope<OciEmailHttpReceipt>>('/api/oci/email-http/send', payload)
  return unwrap(res, 'Failed to submit email via HTTPS')
}
