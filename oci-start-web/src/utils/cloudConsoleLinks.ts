export interface CloudTenantLinkSource {
  region?: string
  regionEn?: string
  regionCode?: string
  tenancyName?: string
  emailAddress?: string
  userName?: string
  registerDetail?: {
    emailAddress?: string
  } | null
}

export const CLOUD_CONSOLE_BASE_URL = 'https://cloud.oracle.com/'
export const CLOUD_SUPPORT_PORTAL_URL = 'https://support.oracle.com/'

const OCI_REGION_CODE_RE = /^[a-z]{2}-[a-z0-9]+-\d+$/

/** Maps RegionEnum Chinese short/full city labels back to canonical region codes. */
const ZH_REGION_TO_CODE: ReadonlyArray<readonly [string, string]> = [
  ['约翰内斯堡', 'af-johannesburg-1'],
  ['卡萨布兰卡', 'af-casablanca-1'],
  ['春川', 'ap-chuncheon-1'],
  ['海得拉巴', 'ap-hyderabad-1'],
  ['墨尔本', 'ap-melbourne-1'],
  ['孟买', 'ap-mumbai-1'],
  ['大阪', 'ap-osaka-1'],
  ['首尔', 'ap-seoul-1'],
  ['古来', 'ap-kulai-2'],
  ['新加坡西', 'ap-singapore-2'],
  ['新加坡', 'ap-singapore-1'],
  ['巴淡', 'ap-batam-1'],
  ['悉尼', 'ap-sydney-1'],
  ['东京', 'ap-tokyo-1'],
  ['蒙特利尔', 'ca-montreal-1'],
  ['多伦多', 'ca-toronto-1'],
  ['阿姆斯特丹', 'eu-amsterdam-1'],
  ['法兰克福', 'eu-frankfurt-1'],
  ['乔万诺瓦茨', 'eu-jovanovac-1'],
  ['马德里-3', 'eu-madrid-3'],
  ['马德里-1', 'eu-madrid-1'],
  ['马德里', 'eu-madrid-1'],
  ['马赛', 'eu-marseille-1'],
  ['米兰', 'eu-milan-1'],
  ['都灵', 'eu-turin-1'],
  ['巴黎', 'eu-paris-1'],
  ['斯德哥尔摩', 'eu-stockholm-1'],
  ['苏黎世', 'eu-zurich-1'],
  ['耶路撒冷', 'il-jerusalem-1'],
  ['阿布扎比', 'me-abudhabi-1'],
  ['迪拜', 'me-dubai-1'],
  ['吉达', 'me-jeddah-1'],
  ['利雅得', 'me-riyadh-1'],
  ['蒙特雷', 'mx-monterrey-1'],
  ['克雷塔罗', 'mx-queretaro-1'],
  ['波哥大', 'sa-bogota-1'],
  ['圣地亚哥', 'sa-santiago-1'],
  ['圣保罗', 'sa-saopaulo-1'],
  ['维涅杜', 'sa-vinhedo-1'],
  ['瓦尔帕莱索', 'sa-valparaiso-1'],
  ['加的夫', 'uk-cardiff-1'],
  ['伦敦', 'uk-london-1'],
  ['阿什本', 'us-ashburn-1'],
  ['芝加哥', 'us-chicago-1'],
  ['凤凰城', 'us-phoenix-1'],
  ['圣何塞', 'us-sanjose-1'],
]

export function resolveOciRegionCode(source?: CloudTenantLinkSource | null): string {
  if (!source) return ''
  const candidates = [source.regionEn, source.regionCode, source.region]
  for (const candidate of candidates) {
    const trimmed = typeof candidate === 'string' ? candidate.trim().toLowerCase() : ''
    if (trimmed && OCI_REGION_CODE_RE.test(trimmed)) return trimmed
  }
  const rawLabel = String(source.region || source.regionEn || '').trim()
  if (!rawLabel) return ''
  for (const [label, code] of ZH_REGION_TO_CODE) {
    if (rawLabel === label || rawLabel.includes(label)) return code
  }
  return ''
}

export function resolveTenantLoginEmail(source?: CloudTenantLinkSource | null): string {
  if (!source) return ''
  const fromRegister = typeof source.registerDetail?.emailAddress === 'string'
    ? source.registerDetail.emailAddress.trim()
    : ''
  if (fromRegister) return fromRegister
  const fromTenant = typeof source.emailAddress === 'string' ? source.emailAddress.trim() : ''
  if (fromTenant) return fromTenant
  const fromUser = typeof source.userName === 'string' ? source.userName.trim() : ''
  if (fromUser.includes('@')) return fromUser
  return ''
}

function buildConsolePathUrl(path: string, source?: CloudTenantLinkSource | null): string {
  const params = new URLSearchParams()
  const region = resolveOciRegionCode(source)
  const tenant = typeof source?.tenancyName === 'string' ? source.tenancyName.trim() : ''
  const username = resolveTenantLoginEmail(source)

  if (region) params.set('region', region)
  if (tenant) params.set('tenant', tenant)
  if (username) params.set('username', username)

  const normalized = path.replace(/^\/+/, '')
  const base = normalized ? `${CLOUD_CONSOLE_BASE_URL}${normalized}` : CLOUD_CONSOLE_BASE_URL
  const query = params.toString()
  return query ? `${base}?${query}` : base
}

export function buildCloudConsoleSignInUrl(source?: CloudTenantLinkSource | null): string {
  return buildConsolePathUrl('', source)
}

export function buildCloudPaymentMethodsUrl(source?: CloudTenantLinkSource | null): string {
  return buildConsolePathUrl('billing/payment-methods', source)
}

export function buildCloudSubscriptionsUrl(source?: CloudTenantLinkSource | null): string {
  return buildConsolePathUrl('billing/subscriptions', source)
}

export function buildCloudAnnouncementsUrl(source?: CloudTenantLinkSource | null): string {
  return buildConsolePathUrl('announcements', source)
}
