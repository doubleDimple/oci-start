import { tenantGet, tenantPost } from './tenant'

export interface OciMonitoringAlarmItem {
  id: string
  displayName: string
  compartmentId: string
  namespace: string
  query: string
  severity: string
  isEnabled: boolean
  lifecycleState: string
  status: string
  timestampTriggered: string | null
  alarmSummary: string | null
  destinations: string[]
  suppressed: boolean
  suppressFrom?: string | null
  suppressUntil?: string | null
  suppressDescription?: string | null
}

export interface OciMonitoringInstanceOption {
  id: string
  displayName: string
  shape: string
  state: string
  compartmentId?: string
  monitoringDisabled?: boolean
}

export interface OciMonitoringOverview {
  tenancyId: string
  region: string
  summary: {
    totalAlarms: number
    firingCount: number
    okCount: number
    disabledCount: number
    suppressedCount: number
    instanceCount: number
  }
  alarms: OciMonitoringAlarmItem[]
  instances: OciMonitoringInstanceOption[]
}

export interface OciMetricPoint {
  timestamp: string
  value: number
}

export interface OciMetricSeries {
  name: string
  label: string
  resourceId: string | null
  unit: string | null
  dimensions: Record<string, string>
  latest: number | null
  avg: number | null
  max: number | null
  points: OciMetricPoint[]
}

export interface OciMetricsQueryResult {
  namespace: string
  query: string
  interval: string
  hours: number
  startTime: string
  endTime: string
  series: OciMetricSeries[]
}

export interface OciAlarmHistoryEntry {
  summary: string | null
  alarmSummary: string | null
  timestamp: string | null
  timestampTriggered: string | null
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

export async function getOciMonitoringOverview(tenantId: string | number): Promise<OciMonitoringOverview> {
  const res = await tenantGet<ApiEnvelope<OciMonitoringOverview>>('/api/oci/monitoring/overview', { tenantId })
  return unwrap(res, '加载云监控与告警总览失败')
}

export async function queryOciMetrics(payload: {
  tenantId: string | number
  namespace?: string
  metricName?: string
  statistic?: string
  interval?: string
  resourceId?: string
  compartmentId?: string
  hours?: number
  customQuery?: string
}): Promise<OciMetricsQueryResult> {
  const res = await tenantPost<ApiEnvelope<OciMetricsQueryResult>>('/api/oci/monitoring/metrics/query', payload)
  return unwrap(res, '查询云监控指标失败')
}

export async function createOciAlarm(payload: {
  tenantId: string | number
  displayName: string
  namespace: string
  query: string
  severity: string
  pendingDuration?: string
  body?: string
  destinations: string[]
  isEnabled?: boolean
}): Promise<{ id: string; displayName: string }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; displayName: string }>>('/api/oci/monitoring/alarm/create', payload)
  return unwrap(res, '创建告警规则失败')
}

export async function toggleOciAlarm(payload: {
  tenantId: string | number
  alarmId: string
  isEnabled: boolean
}): Promise<{ id: string; isEnabled: boolean }> {
  const res = await tenantPost<ApiEnvelope<{ id: string; isEnabled: boolean }>>('/api/oci/monitoring/alarm/toggle', payload)
  return unwrap(res, '切换告警状态失败')
}

export async function suppressOciAlarm(payload: {
  tenantId: string | number
  alarmId: string
  durationMinutes: number
  description?: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/monitoring/alarm/suppress', payload)
  unwrap(res, '静默告警失败')
}

export async function unsuppressOciAlarm(payload: {
  tenantId: string | number
  alarmId: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/monitoring/alarm/unsuppress', payload)
  unwrap(res, '解除静默失败')
}

export async function getOciAlarmHistory(
  tenantId: string | number,
  alarmId: string,
): Promise<{ alarmId: string; isEnabled: boolean; entries: OciAlarmHistoryEntry[] }> {
  const res = await tenantGet<ApiEnvelope<{ alarmId: string; isEnabled: boolean; entries: OciAlarmHistoryEntry[] }>>(
    '/api/oci/monitoring/alarm/history',
    { tenantId, alarmId },
  )
  return unwrap(res, '加载告警历史失败')
}

export async function deleteOciAlarm(payload: {
  tenantId: string | number
  alarmId: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>('/api/oci/monitoring/alarm/delete', payload)
  unwrap(res, '删除告警规则失败')
}
