import { tenantGet, tenantPost } from './tenant'

export interface OciAnnouncementSummary {
  id: string
  referenceTicketNumber: string
  summary: string
  announcementType: string
  lifecycleState: string
  isBanner: boolean
  timeOneTitle: string
  timeOneType: string
  timeOneValue: string
  timeTwoTitle: string
  timeTwoType: string
  timeTwoValue: string
  timeCreated: string
  timeUpdated: string
  environmentName: string
  platformType: string
  chainId: string
  services: string[]
  affectedRegions: string[]
  acknowledged: boolean
  timeAcknowledged: string
}

export interface OciAnnouncementAffectedResource {
  resourceId: string
  resourceName: string
  region: string
  additionalProperties: string[]
}

export interface OciAnnouncementDetail extends OciAnnouncementSummary {
  description: string
  additionalInformation: string
  affectedResources: OciAnnouncementAffectedResource[]
}

export interface OciAnnouncementSubscription {
  id: string
  displayName: string
  description: string
  lifecycleState: string
  onsTopicId: string
  preferredLanguage: string
  preferredTimeZone: string
  timeCreated: string
  timeUpdated: string
  filterGroupsCount: number
}

export interface OciAnnouncementsSummaryStats {
  total: number
  activeCount: number
  actionRequiredCount: number
  emergencyCount: number
  unreadCount: number
  bannerCount: number
  subscriptionCount: number
}

export interface OciAnnouncementsResponse {
  tenantId: string
  tenancyName: string
  region: string
  summary: OciAnnouncementsSummaryStats
  announcements: OciAnnouncementSummary[]
  subscriptions: OciAnnouncementSubscription[]
  announcementsWarning?: string
  subscriptionsWarning?: string
}

interface ApiEnvelope<T> {
  success?: boolean
  code?: number
  message?: string
  data?: T
}

function unwrapEnvelope<T>(payload: ApiEnvelope<T> | T): T {
  if (payload && typeof payload === 'object' && 'data' in payload && payload.data !== undefined) {
    return payload.data
  }
  return payload as T
}

export async function listOciAnnouncements(
  tenantId: string,
  opts: {
    announcementType?: string
    lifecycleState?: string
    isBanner?: boolean
    search?: string
  } = {},
  signal?: AbortSignal,
): Promise<OciAnnouncementsResponse> {
  const params: Record<string, unknown> = { tenantId }
  if (opts.announcementType && opts.announcementType !== 'ALL') {
    params.announcementType = opts.announcementType
  }
  if (opts.lifecycleState && opts.lifecycleState !== 'ALL') {
    params.lifecycleState = opts.lifecycleState
  }
  if (typeof opts.isBanner === 'boolean') {
    params.isBanner = opts.isBanner
  }
  if (opts.search && opts.search.trim()) {
    params.search = opts.search.trim()
  }
  const res = await tenantGet<ApiEnvelope<OciAnnouncementsResponse>>(
    '/api/announcements/list',
    params,
    { signal, timeout: 60000 },
  )
  return unwrapEnvelope(res)
}

export async function getOciAnnouncementDetail(
  tenantId: string,
  announcementId: string,
  signal?: AbortSignal,
): Promise<OciAnnouncementDetail> {
  const res = await tenantGet<ApiEnvelope<OciAnnouncementDetail>>(
    '/api/announcements/detail',
    { tenantId, announcementId },
    { signal, timeout: 45000 },
  )
  return unwrapEnvelope(res)
}

export async function acknowledgeOciAnnouncement(
  tenantId: string,
  announcementId: string,
): Promise<{ announcementId: string; acknowledged: boolean; timeAcknowledged: string }> {
  const res = await tenantPost<ApiEnvelope<{ announcementId: string; acknowledged: boolean; timeAcknowledged: string }>>(
    '/api/announcements/acknowledge',
    { tenantId, announcementId },
    { timeout: 30000 },
  )
  return unwrapEnvelope(res)
}
