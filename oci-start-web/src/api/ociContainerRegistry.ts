import { tenantGet, tenantPost } from './tenant'

export interface OciContainerRegistrySummary {
  repositoryCount: number
  publicCount: number
  privateCount: number
  imageCount: number
  layerCount: number
  layersSizeInBytes: number
  billableSizeInGBs: number
  freeLimitGBs: number
}

export interface OciContainerRepositoryItem {
  id: string
  displayName: string
  namespace: string
  compartmentId: string
  isPublic: boolean
  isImmutable?: boolean
  imageCount: number
  layerCount: number
  layersSizeInBytes: number
  billableSizeInGBs: number
  lifecycleState: string
  timeCreated: string
  timeLastPushed?: string | null
  fullPath: string
}

export interface OciContainerRegistryOverview {
  tenancyId: string
  region: string
  regionKey: string
  registryEndpoint: string
  namespace: string | null
  isRepositoryCreatedOnFirstPush: boolean
  summary: OciContainerRegistrySummary
  repositories: OciContainerRepositoryItem[]
}

export interface OciContainerImageItem {
  id: string
  displayName: string
  version: string | null
  digest: string
  repositoryId: string
  repositoryName: string
  lifecycleState: string
  timeCreated: string
  pullReference: string
}

export interface OciContainerImageLayer {
  digest: string
  sizeInBytes: number | null
  timeCreated: string | null
}

export interface OciContainerImageDetail {
  id: string
  displayName: string
  version: string | null
  digest: string
  repositoryId: string
  repositoryName: string
  layersSizeInBytes: number | null
  manifestSizeInBytes: number | null
  pullCount: number | null
  lifecycleState: string
  timeCreated: string | null
  timeLastPulled: string | null
  layers: OciContainerImageLayer[]
  versions: Array<{ version: string; timeCreated: string | null }>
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

export async function getOciContainerRegistryOverview(
  tenantId: string | number,
  signal?: AbortSignal,
): Promise<OciContainerRegistryOverview> {
  const res = await tenantGet<ApiEnvelope<OciContainerRegistryOverview>>(
    '/api/oci/container-registry/overview',
    { tenantId },
    { signal },
  )
  return unwrap(res, '加载容器镜像仓库总览失败')
}

export async function listOciContainerImages(
  params: {
    tenantId: string | number
    repositoryId?: string
    repositoryName?: string
    namespace?: string | null
  },
  signal?: AbortSignal,
): Promise<{ totalCount: number; items: OciContainerImageItem[] }> {
  const res = await tenantGet<ApiEnvelope<{ totalCount: number; items: OciContainerImageItem[] }>>(
    '/api/oci/container-registry/images',
    params,
    { signal },
  )
  return unwrap(res, '加载容器镜像列表失败')
}

export async function getOciContainerImageDetail(
  tenantId: string | number,
  imageId: string,
): Promise<OciContainerImageDetail> {
  const res = await tenantGet<ApiEnvelope<OciContainerImageDetail>>(
    '/api/oci/container-registry/image/detail',
    { tenantId, imageId },
  )
  return unwrap(res, '加载镜像详情失败')
}

export async function createOciContainerRepository(payload: {
  tenantId: string | number
  displayName: string
  isPublic: boolean
  isImmutable?: boolean
  readmeContent?: string
}): Promise<OciContainerRepositoryItem> {
  const res = await tenantPost<ApiEnvelope<OciContainerRepositoryItem>>(
    '/api/oci/container-registry/repository/create',
    payload,
  )
  return unwrap(res, '创建容器镜像仓库失败')
}

export async function updateOciContainerRepository(payload: {
  tenantId: string | number
  repositoryId: string
  isPublic?: boolean
  isImmutable?: boolean
  readmeContent?: string
}): Promise<OciContainerRepositoryItem> {
  const res = await tenantPost<ApiEnvelope<OciContainerRepositoryItem>>(
    '/api/oci/container-registry/repository/update',
    payload,
  )
  return unwrap(res, '更新容器镜像仓库失败')
}

export async function deleteOciContainerRepository(payload: {
  tenantId: string | number
  repositoryId: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>(
    '/api/oci/container-registry/repository/delete',
    payload,
  )
  unwrap(res, '删除容器镜像仓库失败')
}

export async function deleteOciContainerImage(payload: {
  tenantId: string | number
  imageId: string
}): Promise<void> {
  const res = await tenantPost<ApiEnvelope<unknown>>(
    '/api/oci/container-registry/image/delete',
    payload,
  )
  unwrap(res, '删除容器镜像失败')
}

export async function updateOciContainerRegistryConfig(payload: {
  tenantId: string | number
  isRepositoryCreatedOnFirstPush: boolean
}): Promise<{ namespace: string | null; isRepositoryCreatedOnFirstPush: boolean }> {
  const res = await tenantPost<ApiEnvelope<{ namespace: string | null; isRepositoryCreatedOnFirstPush: boolean }>>(
    '/api/oci/container-registry/config/update',
    payload,
  )
  return unwrap(res, '更新容器仓库全局配置失败')
}
