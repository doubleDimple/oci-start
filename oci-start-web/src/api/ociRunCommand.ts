import { tenantGet, tenantPost } from './tenant'

export interface OciRunCommandExecution {
  commandId: string
  instanceId: string
  displayName: string
  deliveryState: string
  lifecycleState: string
  exitCode: number | null
  message: string
  outputText: string
  timeCreated: string
  timeUpdated: string
}

export interface OciRunCommandListResp {
  instanceDbId: number | string
  instanceId: string
  instanceName: string
  instanceState: string
  canExecute: boolean
  executions: OciRunCommandExecution[]
}

export interface OciRunCommandCreateResp {
  commandId: string
  displayName: string
  compartmentId: string
  executionTimeOutInSeconds: number
  timeCreated: string
  instanceId: string
}

export async function listOciRunCommandExecutions(
  instanceId: string | number,
  limit = 20,
  signal?: AbortSignal,
): Promise<OciRunCommandListResp> {
  return tenantGet<OciRunCommandListResp>('/api/oci/run-command/executions', {
    params: { instanceId, limit },
    signal,
    timeout: 45000,
  })
}

export async function getOciRunCommandExecution(
  instanceId: string | number,
  commandId: string,
  signal?: AbortSignal,
): Promise<OciRunCommandExecution> {
  return tenantGet<OciRunCommandExecution>('/api/oci/run-command/execution', {
    params: { instanceId, commandId },
    signal,
    timeout: 30000,
  })
}

export async function executeOciRunCommand(payload: {
  instanceId: string | number
  displayName: string
  scriptText: string
  timeoutSeconds?: number
}): Promise<OciRunCommandCreateResp> {
  return tenantPost<OciRunCommandCreateResp>('/api/oci/run-command/execute', payload)
}

export async function cancelOciRunCommand(payload: {
  instanceId: string | number
  commandId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/run-command/cancel', payload)
}
