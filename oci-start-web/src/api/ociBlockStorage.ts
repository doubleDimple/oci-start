import { tenantGet, tenantPost } from './tenant'

export interface OciBlockStorageSummary {
  blockVolumeCount: number
  attachedBlockVolumeCount: number
  blockVolumeTotalGb: number
  bootVolumeCount: number
  unattachedBootVolumeCount: number
  bootVolumeTotalGb: number
  totalStorageGb: number
  freeStorageLimitGb: number
  bootBackupCount: number
  volumeBackupCount: number
  totalBackupCount: number
  freeBackupLimit: number
  totalBackupUniqueGb: number
}

export interface OciSubscribedRegionOption {
  regionName: string
  regionLabel: string
  isHomeRegion: boolean
}

export interface OciAttachableInstance {
  id: string
  displayName: string
  availabilityDomain: string
  compartmentId: string
  lifecycleState: string
  shape: string
}

export interface OciBlockVolumeItem {
  id: string
  displayName: string
  compartmentId: string
  availabilityDomain: string
  sizeInGBs: number
  vpusPerGB: number
  vpusLabel: string
  lifecycleState: string
  isAutoTuneEnabled: boolean
  timeCreated: string
  attached: boolean
  attachmentId: string
  attachedInstanceId: string
  attachedInstanceName: string
  attachmentState: string
  device: string
  isReadOnly: boolean
}

export interface OciBootVolumeItem {
  id: string
  displayName: string
  compartmentId: string
  availabilityDomain: string
  sizeInGBs: number
  vpusPerGB: number
  vpusLabel: string
  lifecycleState: string
  timeCreated: string
  attached: boolean
  attachmentId: string
  attachedInstanceId: string
  attachedInstanceName: string
  attachmentState: string
}

export interface OciBootVolumeBackupItem {
  id: string
  displayName: string
  bootVolumeId: string
  bootVolumeName: string
  compartmentId: string
  sizeInGBs: number
  uniqueSizeInGBs: number
  type: string
  sourceType: string
  lifecycleState: string
  timeCreated: string
}

export interface OciVolumeBackupItem {
  id: string
  displayName: string
  volumeId: string
  volumeName: string
  compartmentId: string
  sizeInGBs: number
  uniqueSizeInGBs: number
  type: string
  sourceType: string
  lifecycleState: string
  timeCreated: string
}

export interface OciBlockStorageOverview {
  tenantId: number | string
  tenantName: string
  region: string
  regionLabel: string
  rootCompartmentId: string
  canManage: boolean
  canDeleteBootVolume: boolean
  availabilityDomains: string[]
  subscribedRegions: OciSubscribedRegionOption[]
  instances: OciAttachableInstance[]
  blockVolumes: OciBlockVolumeItem[]
  bootVolumes: OciBootVolumeItem[]
  bootVolumeBackups: OciBootVolumeBackupItem[]
  volumeBackups: OciVolumeBackupItem[]
  summary: OciBlockStorageSummary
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

export async function getOciBlockStorageOverview(
  tenantId: string | number,
  signal?: AbortSignal,
): Promise<OciBlockStorageOverview> {
  const res = await tenantGet<ApiEnvelope<OciBlockStorageOverview> | OciBlockStorageOverview>(
    '/api/oci/block-storage/overview',
    { tenantId },
    { signal, timeout: 60000 },
  )
  return unwrap(res, '加载块存储与快照总览失败')
}

export async function createOciBlockVolume(payload: {
  tenantId: string | number
  compartmentId?: string
  availabilityDomain: string
  displayName: string
  sizeInGBs: number
  vpusPerGB: number
  volumeBackupId?: string
}): Promise<OciBlockVolumeItem> {
  const res = await tenantPost<ApiEnvelope<OciBlockVolumeItem> | OciBlockVolumeItem>(
    '/api/oci/block-storage/volume/create',
    payload,
  )
  return unwrap(res, '创建数据盘失败')
}

export async function updateOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
  displayName?: string
  sizeInGBs?: number
  vpusPerGB?: number
}): Promise<OciBlockVolumeItem> {
  const res = await tenantPost<ApiEnvelope<OciBlockVolumeItem> | OciBlockVolumeItem>(
    '/api/oci/block-storage/volume/update',
    payload,
  )
  return unwrap(res, '更新数据盘失败')
}

export async function deleteOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
}): Promise<string> {
  const res = await tenantPost<ApiEnvelope<string> | string>(
    '/api/oci/block-storage/volume/delete',
    payload,
  )
  return unwrap(res, '删除数据盘失败')
}

export async function attachOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
  instanceId: string
  displayName?: string
  isReadOnly?: boolean
  isShareable?: boolean
}): Promise<Record<string, unknown>> {
  const res = await tenantPost<ApiEnvelope<Record<string, unknown>> | Record<string, unknown>>(
    '/api/oci/block-storage/volume/attach',
    payload,
  )
  return unwrap(res, '挂载数据盘失败')
}

export async function detachOciBlockVolume(payload: {
  tenantId: string | number
  attachmentId: string
}): Promise<string> {
  const res = await tenantPost<ApiEnvelope<string> | string>(
    '/api/oci/block-storage/volume/detach',
    payload,
  )
  return unwrap(res, '卸载数据盘失败')
}

export async function createOciVolumeBackup(payload: {
  tenantId: string | number
  volumeId: string
  displayName: string
  type: 'FULL' | 'INCREMENTAL'
}): Promise<OciVolumeBackupItem> {
  const res = await tenantPost<ApiEnvelope<OciVolumeBackupItem> | OciVolumeBackupItem>(
    '/api/oci/block-storage/volume-backup/create',
    payload,
  )
  return unwrap(res, '创建数据盘快照失败')
}

export async function deleteOciVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
}): Promise<string> {
  const res = await tenantPost<ApiEnvelope<string> | string>(
    '/api/oci/block-storage/volume-backup/delete',
    payload,
  )
  return unwrap(res, '删除数据盘快照失败')
}

export async function copyOciVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
  destinationRegion: string
  displayName?: string
}): Promise<OciVolumeBackupItem> {
  const res = await tenantPost<ApiEnvelope<OciVolumeBackupItem> | OciVolumeBackupItem>(
    '/api/oci/block-storage/volume-backup/copy',
    payload,
  )
  return unwrap(res, '跨区域复制快照失败')
}

export async function updateOciBootVolume(payload: {
  tenantId: string | number
  bootVolumeId: string
  displayName?: string
  sizeInGBs?: number
  vpusPerGB?: number
}): Promise<OciBootVolumeItem> {
  const res = await tenantPost<ApiEnvelope<OciBootVolumeItem> | OciBootVolumeItem>(
    '/api/oci/block-storage/boot-volume/update',
    payload,
  )
  return unwrap(res, '更新引导卷失败')
}

export async function deleteOciBootVolume(payload: {
  tenantId: string | number
  bootVolumeId: string
}): Promise<string> {
  const res = await tenantPost<ApiEnvelope<string> | string>(
    '/api/oci/block-storage/boot-volume/delete',
    payload,
  )
  return unwrap(res, '删除引导卷失败')
}

export async function createOciBootVolumeBackup(payload: {
  tenantId: string | number
  bootVolumeId: string
  displayName: string
  type: 'FULL' | 'INCREMENTAL'
}): Promise<OciBootVolumeBackupItem> {
  const res = await tenantPost<ApiEnvelope<OciBootVolumeBackupItem> | OciBootVolumeBackupItem>(
    '/api/oci/block-storage/boot-backup/create',
    payload,
  )
  return unwrap(res, '创建引导卷快照失败')
}

export async function deleteOciBootVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
}): Promise<string> {
  const res = await tenantPost<ApiEnvelope<string> | string>(
    '/api/oci/block-storage/boot-backup/delete',
    payload,
  )
  return unwrap(res, '删除引导卷快照失败')
}

export async function copyOciBootVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
  destinationRegion: string
  displayName?: string
}): Promise<OciBootVolumeBackupItem> {
  const res = await tenantPost<ApiEnvelope<OciBootVolumeBackupItem> | OciBootVolumeBackupItem>(
    '/api/oci/block-storage/boot-backup/copy',
    payload,
  )
  return unwrap(res, '跨区域复制引导卷快照失败')
}
