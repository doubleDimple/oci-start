import { tenantCsrfToken } from './tenant'
import { checkSession, handleSessionResponse } from '@/utils/session'
import type { MigrationImportReceipt } from './migration'

export type CloudProviderId =
  | 'r2' | 'aws_s3' | 'oci_s3' | 'aliyun_oss' | 'tencent_cos' | 'huawei_obs'
  | 'qiniu_kodo' | 'backblaze_b2' | 'minio' | 'rustfs' | 'garage' | 'seaweedfs'
  | 'custom_s3' | 'webdav'

export interface CloudProviderPreset {
  id: CloudProviderId
  protocol: 's3' | 'webdav'
  labelZh: string
  labelEn: string
  group: 'cloud' | 'opensource' | 'other'
  defaultRegion: string
  defaultPathStyle: boolean
  defaultAllowPrivate: boolean
  endpointPlaceholder: string
  bucketPlaceholder: string
}

export const CLOUD_PROVIDER_PRESETS: CloudProviderPreset[] = [
  { id: 'r2', protocol: 's3', labelZh: 'Cloudflare R2', labelEn: 'Cloudflare R2', group: 'cloud', defaultRegion: 'auto', defaultPathStyle: true, defaultAllowPrivate: false, endpointPlaceholder: 'https://<account-id>.r2.cloudflarestorage.com', bucketPlaceholder: 'oci-start-backups' },
  { id: 'oci_s3', protocol: 's3', labelZh: 'OCI 对象存储 (S3 兼容)', labelEn: 'OCI Object Storage (S3)', group: 'cloud', defaultRegion: 'us-phoenix-1', defaultPathStyle: true, defaultAllowPrivate: false, endpointPlaceholder: 'https://<namespace>.compat.objectstorage.<region>.oraclecloud.com', bucketPlaceholder: 'oci-start-backups' },
  { id: 'aws_s3', protocol: 's3', labelZh: 'AWS S3', labelEn: 'AWS S3', group: 'cloud', defaultRegion: 'us-east-1', defaultPathStyle: false, defaultAllowPrivate: false, endpointPlaceholder: 'https://s3.us-east-1.amazonaws.com', bucketPlaceholder: 'my-backup-bucket' },
  { id: 'aliyun_oss', protocol: 's3', labelZh: '阿里云 OSS (S3 兼容)', labelEn: 'Alibaba Cloud OSS (S3)', group: 'cloud', defaultRegion: 'oss-cn-hangzhou', defaultPathStyle: false, defaultAllowPrivate: false, endpointPlaceholder: 'https://oss-cn-hangzhou.aliyuncs.com', bucketPlaceholder: 'my-oss-bucket' },
  { id: 'tencent_cos', protocol: 's3', labelZh: '腾讯云 COS (S3 兼容)', labelEn: 'Tencent Cloud COS (S3)', group: 'cloud', defaultRegion: 'ap-shanghai', defaultPathStyle: false, defaultAllowPrivate: false, endpointPlaceholder: 'https://cos.ap-shanghai.myqcloud.com', bucketPlaceholder: 'my-bucket-1250000000' },
  { id: 'huawei_obs', protocol: 's3', labelZh: '华为云 OBS (S3 兼容)', labelEn: 'Huawei Cloud OBS (S3)', group: 'cloud', defaultRegion: 'cn-east-3', defaultPathStyle: false, defaultAllowPrivate: false, endpointPlaceholder: 'https://obs.cn-east-3.myhuaweicloud.com', bucketPlaceholder: 'my-obs-bucket' },
  { id: 'qiniu_kodo', protocol: 's3', labelZh: '七牛云 Kodo (S3 兼容)', labelEn: 'Qiniu Kodo (S3)', group: 'cloud', defaultRegion: 'cn-east-1', defaultPathStyle: false, defaultAllowPrivate: false, endpointPlaceholder: 'https://s3.cn-east-1.qiniucs.com', bucketPlaceholder: 'my-kodo-bucket' },
  { id: 'backblaze_b2', protocol: 's3', labelZh: 'Backblaze B2', labelEn: 'Backblaze B2', group: 'cloud', defaultRegion: 'us-west-004', defaultPathStyle: true, defaultAllowPrivate: false, endpointPlaceholder: 'https://s3.us-west-004.backblazeb2.com', bucketPlaceholder: 'my-b2-bucket' },
  { id: 'minio', protocol: 's3', labelZh: 'MinIO (开源自建)', labelEn: 'MinIO (Self-hosted)', group: 'opensource', defaultRegion: 'us-east-1', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'http://192.168.1.10:9000', bucketPlaceholder: 'oci-start' },
  { id: 'rustfs', protocol: 's3', labelZh: 'RustFS (开源自建)', labelEn: 'RustFS (Self-hosted)', group: 'opensource', defaultRegion: 'us-east-1', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'http://192.168.1.10:9000', bucketPlaceholder: 'oci-start' },
  { id: 'garage', protocol: 's3', labelZh: 'Garage (开源自建)', labelEn: 'Garage (Self-hosted)', group: 'opensource', defaultRegion: 'garage', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'http://192.168.1.10:3900', bucketPlaceholder: 'oci-start' },
  { id: 'seaweedfs', protocol: 's3', labelZh: 'SeaweedFS (开源自建)', labelEn: 'SeaweedFS (Self-hosted)', group: 'opensource', defaultRegion: 'us-east-1', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'http://192.168.1.10:8333', bucketPlaceholder: 'oci-start' },
  { id: 'custom_s3', protocol: 's3', labelZh: '自定义 S3 / 开源对象存储', labelEn: 'Custom S3 / Open-Source S3', group: 'opensource', defaultRegion: 'us-east-1', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'https://s3.example.com', bucketPlaceholder: 'backups' },
  { id: 'webdav', protocol: 'webdav', labelZh: 'WebDAV (坚果云 / Nextcloud / Alist / NAS)', labelEn: 'WebDAV (Nextcloud / Alist / NAS)', group: 'other', defaultRegion: '', defaultPathStyle: true, defaultAllowPrivate: true, endpointPlaceholder: 'https://dav.jianguoyun.com/dav', bucketPlaceholder: 'oci-start（可选根目录）' },
]

export interface CloudStorageProfile {
  id: string
  name: string
  provider: string
  protocol: 's3' | 'webdav'
  endpoint: string
  region: string
  bucket: string
  prefix: string
  accessKey: string
  secretKeySet: boolean
  pathStyle: boolean
  allowPrivateNetwork: boolean
  passphraseSet: boolean
  autoBackupEnabled: boolean
  scheduleType: 'daily' | 'weekly'
  scheduleHour: number
  scheduleDayOfWeek: number
  maxRetain: number
  lastBackupAt?: string
  lastBackupStatus?: string
  lastBackupMessage?: string
  lastBackupObjectKey?: string
  updatedAt?: string
}

export interface CloudStorageProfileInput {
  id?: string
  name: string
  provider: string
  protocol: 's3' | 'webdav'
  endpoint: string
  region: string
  bucket: string
  prefix: string
  accessKey: string
  secretKey?: string
  pathStyle: boolean
  allowPrivateNetwork: boolean
  backupPassphrase?: string
  autoBackupEnabled: boolean
  scheduleType: 'daily' | 'weekly'
  scheduleHour: number
  scheduleDayOfWeek: number
  maxRetain: number
}

export interface RemoteBackupObject {
  key: string
  name: string
  size: number
  lastModified?: string
  etag?: string
}

export interface CloudUploadReceipt {
  key: string
  name: string
  size: number
  pruned: number
  uploadedAt: string
}

export class CloudBackupApiError extends Error {
  constructor(public code: string, message: string, public outcome?: string) {
    super(message || code)
    this.name = 'CloudBackupApiError'
  }
}

const BASE = '/migration/cloud'

function buildHeaders(accept = 'application/json', hasJsonBody = false): Headers {
  const h = new Headers({ Accept: accept, 'X-Requested-With': 'XMLHttpRequest' })
  if (hasJsonBody) h.set('Content-Type', 'application/json')
  const token = tenantCsrfToken()
  if (token) h.set(document.querySelector<HTMLMetaElement>('meta[name="_csrf_header"]')?.content || 'X-CSRF-TOKEN', token)
  return h
}

async function requestJson<T>(path: string, init: RequestInit = {}): Promise<T> {
  const response = await fetch(BASE + path, {
    credentials: 'same-origin',
    redirect: 'manual',
    cache: 'no-store',
    ...init,
    headers: buildHeaders('application/json', Boolean(init.body)),
  })
  handleSessionResponse({ status: response.status, url: response.url })
  if (response.type === 'opaqueredirect') {
    void checkSession()
    throw new CloudBackupApiError('unauthorized', '登录已过期，请重新登录')
  }
  let body: Record<string, unknown> = {}
  try {
    body = (await response.json()) as Record<string, unknown>
  } catch {
    if (!response.ok) throw new CloudBackupApiError('requestFailed', `请求失败 (HTTP ${response.status})`)
    throw new CloudBackupApiError('invalidResponse', '服务端返回格式异常')
  }
  handleSessionResponse({ body })
  if (response.ok && body.success === true) return body as T
  const code = typeof body.error === 'string' ? body.error : 'requestFailed'
  const message = typeof body.message === 'string' && body.message ? body.message : code
  const outcome = typeof body.outcome === 'string' ? body.outcome : undefined
  throw new CloudBackupApiError(code, message, outcome)
}

export async function listCloudProfiles(): Promise<CloudStorageProfile[]> {
  const res = await requestJson<{ profiles: CloudStorageProfile[] }>('/profiles', { method: 'GET' })
  return Array.isArray(res.profiles) ? res.profiles : []
}

export async function saveCloudProfile(input: CloudStorageProfileInput): Promise<CloudStorageProfile> {
  const res = await requestJson<{ profile: CloudStorageProfile }>('/profiles', {
    method: 'POST',
    body: JSON.stringify(input),
  })
  return res.profile
}

export async function deleteCloudProfile(id: string): Promise<void> {
  await requestJson(`/profiles/${encodeURIComponent(id)}`, { method: 'DELETE' })
}

export async function testCloudProfile(input: CloudStorageProfileInput): Promise<void> {
  await requestJson('/profiles/test', {
    method: 'POST',
    body: JSON.stringify(input),
  })
}

export async function uploadCloudBackupNow(profileId: string, passphrase?: string): Promise<CloudUploadReceipt> {
  const res = await requestJson<{ backup: CloudUploadReceipt }>('/backup', {
    method: 'POST',
    body: JSON.stringify({ profileId, passphrase: passphrase || '' }),
  })
  return res.backup
}

export async function listCloudObjects(profileId: string): Promise<RemoteBackupObject[]> {
  const res = await requestJson<{ objects: RemoteBackupObject[] }>(
    `/objects?profileId=${encodeURIComponent(profileId)}`,
    { method: 'GET' },
  )
  return Array.isArray(res.objects) ? res.objects : []
}

export async function downloadCloudObject(profileId: string, key: string): Promise<{ blob: Blob; filename: string }> {
  const response = await fetch(
    `${BASE}/download?profileId=${encodeURIComponent(profileId)}&key=${encodeURIComponent(key)}`,
    {
      method: 'GET',
      credentials: 'same-origin',
      redirect: 'manual',
      cache: 'no-store',
      headers: buildHeaders('application/octet-stream', false),
    },
  )
  handleSessionResponse({ status: response.status, url: response.url })
  if (!response.ok) {
    const text = await response.text().catch(() => '')
    throw new CloudBackupApiError('downloadFailed', text || `下载失败 (HTTP ${response.status})`)
  }
  const blob = await response.blob()
  const filename = key.split('/').pop() || 'oci-start_backup.enc'
  return { blob, filename }
}

export async function restoreCloudObject(
  profileId: string,
  key: string,
  passphrase?: string,
): Promise<MigrationImportReceipt> {
  return await requestJson<MigrationImportReceipt>('/restore', {
    method: 'POST',
    body: JSON.stringify({ profileId, key, passphrase: passphrase || '' }),
  })
}

export async function deleteCloudObject(profileId: string, key: string): Promise<void> {
  await requestJson(
    `/objects?profileId=${encodeURIComponent(profileId)}&key=${encodeURIComponent(key)}`,
    { method: 'DELETE' },
  )
}
