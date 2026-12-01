import { tenantGet, tenantPost } from './tenant'

export interface OciLimitsSubscribedRegion {
  regionName: string
  regionKey?: string
  regionLabel: string
  isHomeRegion: boolean
  status: string
}

export interface OciLimitsIncreaseSummaryItem {
  id: string
  displayName: string
  lifecycleState: string
  itemsInRequest: number | null
  justification: string | null
  timeCreated: string | null
}

export interface OciLimitsIncreaseOverview {
  tenancyId: string
  homeRegion: string
  homeRegionLabel: string
  canManage: boolean
  subscribedRegions: OciLimitsSubscribedRegion[]
  summary: {
    subscribedRegionCount: number
    currentRegionLimit: number | null
    totalRequests: number
    inProgressCount: number
    succeededCount: number
    failedCount: number
    canceledCount: number
  }
  requests: OciLimitsIncreaseSummaryItem[]
  warning?: string | null
}

export interface OciLimitsIncreaseQuestion {
  id: string
  service: string
  limitName: string
  questionText: string
  questionType: string
  options: Record<string, string>
  isRequired: boolean
}

export interface OciLimitsIncreaseDetailItem {
  id: string
  serviceName: string
  limitName: string
  region: string
  scope: string | null
  currentValue: number | null
  value: number | null
  lifecycleState: string
  timeCreated: string | null
  timeResolution: string | null
}

export interface OciLimitsIncreaseComment {
  message: string
  senderType: string | null
  timeCreated: string | null
}

export interface OciLimitsIncreaseDetail {
  id: string
  displayName: string
  compartmentId: string
  lifecycleState: string
  justification: string | null
  timeCreated: string | null
  timeUpdated: string | null
  timeResolution: string | null
  items: OciLimitsIncreaseDetailItem[]
  comments: OciLimitsIncreaseComment[]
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

export async function getOciLimitsIncreaseOverview(
  tenantId: string | number,
  signal?: AbortSignal,
): Promise<OciLimitsIncreaseOverview> {
  const res = await tenantGet<ApiEnvelope<OciLimitsIncreaseOverview> | OciLimitsIncreaseOverview>(
    '/api/oci/limits-increase/overview',
    { tenantId },
    { signal, timeout: 60000 },
  )
  return unwrap(res, '加载配额提额与扩区信息失败')
}

export async function getOciLimitsIncreaseQuestions(
  tenantId: string | number,
  serviceName: string,
  limitName?: string,
): Promise<{ questions: OciLimitsIncreaseQuestion[] }> {
  const res = await tenantGet<ApiEnvelope<{ questions: OciLimitsIncreaseQuestion[] }> | { questions: OciLimitsIncreaseQuestion[] }>(
    '/api/oci/limits-increase/questions',
    { tenantId, serviceName, ...(limitName ? { limitName } : {}) },
    { timeout: 30000 },
  )
  return unwrap(res, '加载官方问卷失败')
}

export async function getOciLimitsIncreaseDetail(
  tenantId: string | number,
  requestId: string,
): Promise<OciLimitsIncreaseDetail> {
  const res = await tenantGet<ApiEnvelope<OciLimitsIncreaseDetail> | OciLimitsIncreaseDetail>(
    '/api/oci/limits-increase/detail',
    { tenantId, requestId },
    { timeout: 30000 },
  )
  return unwrap(res, '加载提额申请详情失败')
}

export async function createOciLimitsIncreaseRequest(payload: {
  tenantId: string | number
  displayName?: string
  serviceName: string
  limitName: string
  region?: string
  scope?: string
  value: number
  justification: string
  questionnaireResponses?: Array<{ id: string; answer: string }>
}): Promise<OciLimitsIncreaseDetail> {
  const res = await tenantPost<ApiEnvelope<OciLimitsIncreaseDetail> | OciLimitsIncreaseDetail>(
    '/api/oci/limits-increase/create',
    payload,
    { timeout: 60000 },
  )
  return unwrap(res, '提交配额提额申请失败')
}

export async function cancelOciLimitsIncreaseRequest(payload: {
  tenantId: string | number
  requestId: string
}): Promise<{ id: string; lifecycleState: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; lifecycleState: string }> | { id: string; lifecycleState: string }>(
    '/api/oci/limits-increase/cancel',
    payload,
    { timeout: 30000 },
  )
  return unwrap(res, '撤销配额提额申请失败')
}
