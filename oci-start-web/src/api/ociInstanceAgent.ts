import { tenantGet, tenantPost } from './tenant'

export interface InstanceAgentPluginItem {
  name: string
  desiredState: string
  enabled: boolean
  runtimeStatus: string
  timeLastUpdated: string
}

export interface InstanceAgentConfig {
  instanceId: string
  instanceOcid: string
  instanceName: string
  instanceState: string
  monitoringEnabled: boolean
  monitoringRuntimeStatus: string
  managementEnabled: boolean
  allPluginsDisabled: boolean
  canManage: boolean
  plugins: InstanceAgentPluginItem[]
  warning?: string | null
}

interface ApiEnvelope<T> {
  success?: boolean
  message?: string
  data?: T
}

function unwrap<T>(res: unknown): T {
  const env = res as ApiEnvelope<T> | null | undefined
  if (!env || env.success !== true || env.data === undefined) {
    throw new Error(env?.message || '云端代理配置请求失败')
  }
  return env.data
}

export async function getInstanceAgentConfig(
  instanceId: string,
  signal?: AbortSignal,
): Promise<InstanceAgentConfig> {
  const res = await tenantGet<ApiEnvelope<InstanceAgentConfig>>(
    `/api/oci/instances/${encodeURIComponent(instanceId)}/agent-config`,
    undefined,
    { signal, timeout: 60000 },
  )
  return unwrap<InstanceAgentConfig>(res)
}

export async function toggleInstanceMonitoring(
  instanceId: string,
  enabled: boolean,
): Promise<{ data: InstanceAgentConfig; message: string }> {
  const res = await tenantPost<ApiEnvelope<InstanceAgentConfig>>(
    `/api/oci/instances/${encodeURIComponent(instanceId)}/monitoring`,
    { enabled },
    { timeout: 60000 },
  )
  const data = unwrap<InstanceAgentConfig>(res)
  return {
    data,
    message: res?.message || (enabled ? '已开启实例监控' : '已关闭实例监控'),
  }
}

export async function updateInstanceAgentConfig(
  instanceId: string,
  payload: {
    monitoringEnabled?: boolean
    managementEnabled?: boolean
    allPluginsDisabled?: boolean
    pluginName?: string
    pluginEnabled?: boolean
  },
): Promise<{ data: InstanceAgentConfig; message: string }> {
  const res = await tenantPost<ApiEnvelope<InstanceAgentConfig>>(
    `/api/oci/instances/${encodeURIComponent(instanceId)}/agent-config`,
    payload,
    { timeout: 60000 },
  )
  const data = unwrap<InstanceAgentConfig>(res)
  return {
    data,
    message: res?.message || '实例监控与代理配置已更新',
  }
}
