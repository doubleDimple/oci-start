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

export interface HealthGuardTenantOption {
  id: string
  label: string
  region: string
  isHomeRegion: boolean
}

export interface OciBudgetAlertRuleItem {
  id: string
  budgetId: string
  displayName: string
  type: string
  threshold: number
  thresholdType: string
  recipients: string | null
  message: string | null
  lifecycleState: string | null
  timeCreated: string | null
}

export interface OciBudgetItem {
  id: string
  displayName: string
  description: string | null
  compartmentId: string
  targetType: string
  targets: string[]
  amount: number
  actualSpend: number
  forecastedSpend: number
  usagePercent: number
  forecastPercent: number
  status: 'HEALTHY' | 'WARNING' | 'EXCEEDED' | string
  resetPeriod: string
  processingPeriodType: string | null
  budgetProcessingPeriodStartOffset: number | null
  lifecycleState: string | null
  alertRuleCount: number
  alertRules: OciBudgetAlertRuleItem[]
  timeSpendComputed: string | null
  timeCreated: string | null
}

export interface OciBudgetOverview {
  tenancyId: string
  region: string
  homeRegion: string
  summary: {
    totalBudgets: number
    activeBudgets: number
    alertRuleCount: number
    exceededCount: number
    warningCount: number
    totalBudgetAmount: number
    totalActualSpend: number
    totalForecastedSpend: number
    protected: boolean
  }
  budgets: OciBudgetItem[]
  warnings: string[]
}

export interface OciIdleFindingItem {
  category: 'UNATTACHED_BLOCK_VOLUME' | 'UNATTACHED_BOOT_VOLUME' | 'UNASSIGNED_RESERVED_IP' | 'STOPPED_INSTANCE' | string
  severity: 'HIGH' | 'MEDIUM' | 'LOW' | string
  resourceType: string
  identifier: string
  displayName: string
  compartmentId: string | null
  availabilityDomain: string | null
  lifecycleState: string | null
  sizeInGBs?: number | null
  vpusPerGB?: number | null
  ipAddress?: string | null
  detail: string
  timeCreated: string | null
}

export interface OciResourceTypeCount {
  resourceType: string
  count: number
}

export interface OciResourceAuditResult {
  tenancyId: string
  region: string
  summary: {
    totalResources: number
    resourceTypeCount: number
    idleTotalCount: number
    unattachedBlockVolumeCount: number
    unattachedBootVolumeCount: number
    unattachedStorageGb: number
    unassignedPublicIpCount: number
    stoppedInstanceCount: number
    compartmentCount: number
    truncated: boolean
    hasPartialErrors: boolean
  }
  typeCounts: OciResourceTypeCount[]
  idleFindings: OciIdleFindingItem[]
  warnings: string[]
}

export interface OciSearchedResourceItem {
  identifier: string
  resourceType: string
  displayName: string
  compartmentId: string | null
  availabilityDomain: string | null
  lifecycleState: string | null
  timeCreated: string | null
  freeformTags: Record<string, string>
}

export interface OciResourceSearchResult {
  tenancyId: string
  region: string
  mode: string
  query: string
  count: number
  nextPage: string | null
  items: OciSearchedResourceItem[]
}

export interface OciAdvisorCategoryItem {
  id: string
  name: string
  description: string | null
  estimatedCostSaving: number
  pendingRecommendations: number
  pendingResources: number
}

export interface OciAdvisorRecommendationItem {
  id: string
  categoryId: string
  categoryName: string
  name: string
  description: string | null
  importance: string
  status: string
  estimatedCostSaving: number
  pendingResourceCount: number
  dismissedResourceCount: number
  postponedResourceCount: number
  implementedResourceCount: number
  timeStatusEnd: string | null
  timeUpdated: string | null
}

export interface OciAdvisorOverview {
  tenancyId: string
  region: string
  homeRegion: string
  summary: {
    totalCategories: number
    totalRecommendations: number
    pendingRecommendations: number
    totalPendingResources: number
    estimatedMonthlySaving: number
    criticalCount: number
    highCount: number
  }
  categories: OciAdvisorCategoryItem[]
  recommendations: OciAdvisorRecommendationItem[]
  warnings: string[]
}

export interface OciAdvisorResourceActionItem {
  id: string
  recommendationId: string
  resourceId: string
  name: string
  resourceType: string
  compartmentId: string | null
  compartmentName: string | null
  estimatedCostSaving: number
  status: string
  actionType: string | null
  actionDescription: string | null
  actionUrl: string | null
  metadata: Record<string, string>
  timeStatusEnd: string | null
  timeUpdated: string | null
}

export async function listHealthGuardTenants(): Promise<HealthGuardTenantOption[]> {
  const parents = await tenantGet<unknown>('/tenants/listParentTenants')
  if (!Array.isArray(parents)) return []
  const options: HealthGuardTenantOption[] = []
  const seen = new Set<string>()
  for (const row of parents) {
    if (!row || typeof row !== 'object') continue
    const rec = row as Record<string, unknown>
    const id = rec.id != null ? String(rec.id) : ''
    if (!id || seen.has(id)) continue
    seen.add(id)
    const name = String(rec.tenancyName || rec.userName || rec.defName || `#${id}`).trim()
    const region = String(rec.region || '').trim()
    options.push({
      id,
      label: region ? `${name} (${region})` : name,
      region,
      isHomeRegion: rec.isHomeRegion !== false,
    })
  }
  return options
}

export async function listTenantRegionOptions(parentId: string | number): Promise<HealthGuardTenantOption[]> {
  const body = await tenantGet<unknown>('/tenants/listRegions', { parentId })
  const rows = Array.isArray(body)
    ? body
    : (body && typeof body === 'object' && Array.isArray((body as Record<string, unknown>).data))
      ? ((body as Record<string, unknown>).data as unknown[])
      : []
  const options: HealthGuardTenantOption[] = []
  for (const row of rows) {
    if (!row || typeof row !== 'object') continue
    const rec = row as Record<string, unknown>
    const id = rec.id != null ? String(rec.id) : ''
    if (!id) continue
    const region = String(rec.region || '').trim()
    const name = String(rec.tenancyName || rec.userName || `#${id}`).trim()
    options.push({
      id,
      label: region ? `${name} · ${region}` : name,
      region,
      isHomeRegion: Boolean(rec.isHomeRegion),
    })
  }
  return options
}

// --- Budgets ---
export async function getOciBudgetOverview(tenantId: string | number): Promise<OciBudgetOverview> {
  const res = await tenantGet<ApiEnvelope<OciBudgetOverview>>('/api/oci/budgets/overview', { tenantId })
  return unwrap(res, '加载预算总览失败')
}

export async function createOciBudget(payload: {
  tenantId: string | number
  displayName: string
  description?: string
  amount: number
  budgetProcessingPeriodStartOffset?: number | null
  targetCompartmentId?: string
  alertType?: string
  thresholdType?: string
  alertThreshold?: number | null
  alertRecipients?: string
  alertMessage?: string
}): Promise<{ id: string; displayName: string; alertRuleId?: string; alertRuleWarning?: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string; alertRuleId?: string; alertRuleWarning?: string }>>(
    '/api/oci/budgets/create',
    payload,
  )
  return unwrap(res, '创建预算失败')
}

export async function updateOciBudget(payload: {
  tenantId: string | number
  budgetId: string
  displayName?: string
  description?: string
  amount?: number
  budgetProcessingPeriodStartOffset?: number | null
}): Promise<{ id: string; displayName: string; amount: number }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string; amount: number }>>(
    '/api/oci/budgets/update',
    payload,
  )
  return unwrap(res, '更新预算失败')
}

export async function deleteOciBudget(payload: { tenantId: string | number; budgetId: string }): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/budgets/delete', payload)
  unwrap(res, '删除预算失败')
}

export async function createOciBudgetAlertRule(payload: {
  tenantId: string | number
  budgetId: string
  displayName?: string
  alertType: string
  thresholdType: string
  threshold: number
  recipients: string
  message?: string
}): Promise<{ id: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string }>>('/api/oci/budgets/alert-rule/create', payload)
  return unwrap(res, '创建预算预警规则失败')
}

export async function deleteOciBudgetAlertRule(payload: {
  tenantId: string | number
  budgetId: string
  alertRuleId: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/budgets/alert-rule/delete', payload)
  unwrap(res, '删除预算预警规则失败')
}

// --- Resource Search ---
export async function auditOciResources(tenantId: string | number): Promise<OciResourceAuditResult> {
  const res = await tenantGet<ApiEnvelope<OciResourceAuditResult>>('/api/oci/resource-search/audit', { tenantId }, { timeout: 60000 })
  return unwrap(res, '资源体检失败')
}

export async function queryOciResources(payload: {
  tenantId: string | number
  mode?: 'STRUCTURED' | 'FREETEXT'
  keyword?: string
  resourceType?: string
  lifecycleState?: string
  customQuery?: string
  limit?: number
  page?: string
}): Promise<OciResourceSearchResult> {
  const res = await tenantPost<ApiEnvelope<OciResourceSearchResult>>('/api/oci/resource-search/query', payload, { timeout: 45000 })
  return unwrap(res, '全局资源检索失败')
}

export async function listOciResourceTypes(tenantId: string | number): Promise<string[]> {
  const res = await tenantGet<ApiEnvelope<string[]>>('/api/oci/resource-search/types', { tenantId })
  return unwrap(res, '加载资源类型失败')
}

// --- Cloud Advisor ---
export async function getOciAdvisorOverview(
  tenantId: string | number,
  status?: string,
): Promise<OciAdvisorOverview> {
  const params: Record<string, unknown> = { tenantId }
  if (status && status !== 'ALL') params.status = status
  const res = await tenantGet<ApiEnvelope<OciAdvisorOverview>>('/api/oci/advisor/overview', params, { timeout: 60000 })
  return unwrap(res, '加载 Cloud Advisor 建议失败')
}

export async function listOciAdvisorActions(
  tenantId: string | number,
  recommendationId: string,
  status?: string,
): Promise<{ recommendationId: string; count: number; actions: OciAdvisorResourceActionItem[] }> {
  const params: Record<string, unknown> = { tenantId, recommendationId }
  if (status && status !== 'ALL') params.status = status
  const res = await tenantGet<ApiEnvelope<{ recommendationId: string; count: number; actions: OciAdvisorResourceActionItem[] }>>(
    '/api/oci/advisor/actions',
    params,
  )
  return unwrap(res, '加载受影响资源清单失败')
}

export async function updateOciAdvisorRecommendationStatus(payload: {
  tenantId: string | number
  recommendationId: string
  status: 'PENDING' | 'DISMISSED' | 'POSTPONED'
  postponeDays?: number
}): Promise<{ id: string; status: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; status: string }>>('/api/oci/advisor/recommendation/status', payload)
  return unwrap(res, '更新优化建议状态失败')
}

export async function updateOciAdvisorActionStatus(payload: {
  tenantId: string | number
  resourceActionId: string
  status: 'PENDING' | 'DISMISSED' | 'POSTPONED'
  postponeDays?: number
}): Promise<{ id: string; status: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; status: string }>>('/api/oci/advisor/action/status', payload)
  return unwrap(res, '更新资源建议状态失败')
}
