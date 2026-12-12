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

export interface OciCloudGuardProblemItem {
  id: string
  detectorRuleId: string
  detectorId: string | null
  riskLevel: string
  riskScore: number | null
  resourceId: string | null
  resourceName: string
  resourceType: string | null
  compartmentId: string | null
  region: string | null
  lifecycleState: string | null
  lifecycleDetail: string
  labels: string[]
  timeFirstDetected: string | null
  timeLastDetected: string | null
}

export interface OciCloudGuardProblemDetail extends OciCloudGuardProblemItem {
  description: string | null
  recommendation: string | null
  additionalDetails: Record<string, string>
}

export interface OciCloudGuardOverview {
  tenancyId: string
  region: string
  homeRegion: string
  reportingRegion: string
  summary: {
    enabled: boolean
    securityScore: number | null
    securityRating: string | null
    totalProblems: number
    openCount: number
    criticalCount: number
    highCount: number
    mediumCount: number
    lowCount: number
  }
  problems: OciCloudGuardProblemItem[]
  warnings: string[]
}

export interface OciOnsSubscriptionItem {
  id: string
  topicId: string
  protocol: string
  endpoint: string
  lifecycleState: string | null
  createdTime: string | null
}

export interface OciOnsTopicItem {
  topicId: string
  name: string
  description: string | null
  compartmentId: string | null
  apiEndpoint: string | null
  lifecycleState: string | null
  timeCreated: string | null
  subscriptionCount: number
  subscriptions: OciOnsSubscriptionItem[]
}

export interface OciOnsOverview {
  tenancyId: string
  region: string
  summary: {
    totalTopics: number
    activeSubscriptions: number
    pendingSubscriptions: number
    totalSubscriptions: number
  }
  topics: OciOnsTopicItem[]
  warnings: string[]
}

export interface OciEventTemplateItem {
  key: string
  labelZh: string
  labelEn: string
  descZh: string
  descEn: string
  condition: string
}

export interface OciEventActionItem {
  id: string
  actionType: string
  isEnabled: boolean | null
  description: string | null
  topicId?: string
}

export interface OciEventRuleItem {
  id: string
  displayName: string
  description: string | null
  compartmentId: string | null
  condition: string
  isEnabled: boolean
  lifecycleState: string | null
  timeCreated: string | null
  actions: OciEventActionItem[]
}

export interface OciEventsOverview {
  tenancyId: string
  region: string
  summary: {
    totalRules: number
    enabledRules: number
    disabledRules: number
  }
  rules: OciEventRuleItem[]
  templates: OciEventTemplateItem[]
  warnings: string[]
}

// --- Cloud Guard ---
export async function getOciCloudGuardOverview(
  tenantId: string | number,
  params?: { riskLevel?: string; lifecycleDetail?: string },
): Promise<OciCloudGuardOverview> {
  const query: Record<string, unknown> = { tenantId }
  if (params?.riskLevel && params.riskLevel !== 'ALL') query.riskLevel = params.riskLevel
  if (params?.lifecycleDetail && params.lifecycleDetail !== 'ALL') query.lifecycleDetail = params.lifecycleDetail
  const res = await tenantGet<ApiEnvelope<OciCloudGuardOverview>>('/api/oci/cloud-guard/overview', query, { timeout: 60000 })
  return unwrap(res, '加载 Cloud Guard 安全态势失败')
}

export async function getOciCloudGuardProblem(
  tenantId: string | number,
  problemId: string,
): Promise<OciCloudGuardProblemDetail> {
  const res = await tenantGet<ApiEnvelope<OciCloudGuardProblemDetail>>('/api/oci/cloud-guard/problem', { tenantId, problemId })
  return unwrap(res, '加载安全风险详情失败')
}

export async function updateOciCloudGuardProblemStatus(payload: {
  tenantId: string | number
  problemId: string
  status: 'OPEN' | 'RESOLVED' | 'DISMISSED'
  comment?: string
}): Promise<{ id: string; lifecycleDetail: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; lifecycleDetail: string }>>('/api/oci/cloud-guard/problem/status', payload)
  return unwrap(res, '更新风险状态失败')
}

// --- ONS ---
export async function getOciOnsOverview(tenantId: string | number): Promise<OciOnsOverview> {
  const res = await tenantGet<ApiEnvelope<OciOnsOverview>>('/api/oci/ons/overview', { tenantId })
  return unwrap(res, '加载 ONS 通知主题失败')
}

export async function createOciOnsTopic(payload: {
  tenantId: string | number
  name: string
  description?: string
}): Promise<{ topicId: string; name: string }> {
  const res = await tenantPost<ApiEnvelope<{ topicId: string; name: string }>>('/api/oci/ons/topic/create', payload)
  return unwrap(res, '创建通知主题失败')
}

export async function deleteOciOnsTopic(payload: { tenantId: string | number; topicId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/ons/topic/delete', payload)
  unwrap(res, '删除通知主题失败')
}

export async function createOciOnsSubscription(payload: {
  tenantId: string | number
  topicId: string
  protocol: string
  endpoint: string
}): Promise<{ id: string; lifecycleState: string | null }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; lifecycleState: string | null }>>('/api/oci/ons/subscription/create', payload)
  return unwrap(res, '创建订阅失败')
}

export async function resendOciOnsSubscription(payload: { tenantId: string | number; subscriptionId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/ons/subscription/resend', payload)
  unwrap(res, '重发订阅确认失败')
}

export async function deleteOciOnsSubscription(payload: { tenantId: string | number; subscriptionId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/ons/subscription/delete', payload)
  unwrap(res, '删除订阅失败')
}

export async function publishOciOnsMessage(payload: {
  tenantId: string | number
  topicId: string
  title?: string
  body: string
}): Promise<{ messageId: string | null }> {
  const res = await tenantPost<ApiEnvelope<{ messageId: string | null }>>('/api/oci/ons/topic/publish', payload)
  return unwrap(res, '发送测试消息失败')
}

// --- Events ---
export async function getOciEventsOverview(tenantId: string | number): Promise<OciEventsOverview> {
  const res = await tenantGet<ApiEnvelope<OciEventsOverview>>('/api/oci/events/overview', { tenantId })
  return unwrap(res, '加载云事件规则失败')
}

export async function createOciEventRule(payload: {
  tenantId: string | number
  displayName: string
  description?: string
  templateKey?: string
  condition?: string
  topicId: string
  isEnabled?: boolean
}): Promise<{ id: string; displayName: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string }>>('/api/oci/events/rule/create', payload)
  return unwrap(res, '创建云事件规则失败')
}

export async function toggleOciEventRule(payload: {
  tenantId: string | number
  ruleId: string
  isEnabled: boolean
}): Promise<{ id: string; isEnabled: boolean }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; isEnabled: boolean }>>('/api/oci/events/rule/toggle', payload)
  return unwrap(res, '切换事件规则状态失败')
}

export async function deleteOciEventRule(payload: { tenantId: string | number; ruleId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/events/rule/delete', payload)
  unwrap(res, '删除云事件规则失败')
}
