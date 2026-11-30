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

export async function getOciBlockStorageOverview(
  tenantId: string | number,
  signal?: AbortSignal,
): Promise<OciBlockStorageOverview> {
  return tenantGet<OciBlockStorageOverview>('/api/oci/block-storage/overview', {
    params: { tenantId },
    signal,
    timeout: 60000,
  })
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
  return tenantPost<OciBlockVolumeItem>('/api/oci/block-storage/volume/create', payload)
}

export async function updateOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
  displayName?: string
  sizeInGBs?: number
  vpusPerGB?: number
}): Promise<OciBlockVolumeItem> {
  return tenantPost<OciBlockVolumeItem>('/api/oci/block-storage/volume/update', payload)
}

export async function deleteOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/block-storage/volume/delete', payload)
}

export async function attachOciBlockVolume(payload: {
  tenantId: string | number
  volumeId: string
  instanceId: string
  displayName?: string
  isReadOnly?: boolean
  isShareable?: boolean
}): Promise<Record<string, unknown>> {
  return tenantPost<Record<string, unknown>>('/api/oci/block-storage/volume/attach', payload)
}

export async function detachOciBlockVolume(payload: {
  tenantId: string | number
  attachmentId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/block-storage/volume/detach', payload)
}

export async function createOciVolumeBackup(payload: {
  tenantId: string | number
  volumeId: string
  displayName: string
  type: 'FULL' | 'INCREMENTAL'
}): Promise<OciVolumeBackupItem> {
  return tenantPost<OciVolumeBackupItem>('/api/oci/block-storage/volume-backup/create', payload)
}

export async function deleteOciVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/block-storage/volume-backup/delete', payload)
}

export async function copyOciVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
  destinationRegion: string
  displayName?: string
}): Promise<OciVolumeBackupItem> {
  return tenantPost<OciVolumeBackupItem>('/api/oci/block-storage/volume-backup/copy', payload)
}

export async function updateOciBootVolume(payload: {
  tenantId: string | number
  bootVolumeId: string
  displayName?: string
  sizeInGBs?: number
  vpusPerGB?: number
}): Promise<OciBootVolumeItem> {
  return tenantPost<OciBootVolumeItem>('/api/oci/block-storage/boot-volume/update', payload)
}

export async function deleteOciBootVolume(payload: {
  tenantId: string | number
  bootVolumeId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/block-storage/boot-volume/delete', payload)
}

export async function createOciBootVolumeBackup(payload: {
  tenantId: string | number
  bootVolumeId: string
  displayName: string
  type: 'FULL' | 'INCREMENTAL'
}): Promise<OciBootVolumeBackupItem> {
  return tenantPost<OciBootVolumeBackupItem>('/api/oci/block-storage/boot-backup/create', payload)
}

export async function deleteOciBootVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
}): Promise<string> {
  return tenantPost<string>('/api/oci/block-storage/boot-backup/delete', payload)
}

export async function copyOciBootVolumeBackup(payload: {
  tenantId: string | number
  backupId: string
  destinationRegion: string
  displayName?: string
}): Promise<OciBootVolumeBackupItem> {
  return tenantPost<OciBootVolumeBackupItem>('/api/oci/block-storage/boot-backup/copy', payload)
}
