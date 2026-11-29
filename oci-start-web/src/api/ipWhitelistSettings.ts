export interface IpWhitelistEntry {
  id?: string
  cidr: string
  remark: string
  createdAt?: string
}

export interface IpWhitelistSummary {
  enabled: boolean
  effectiveEnabled: boolean
  emergencyBypass: boolean
  ruleCount: number
}

export interface IpWhitelistStatus {
  enabled: boolean
  effectiveEnabled: boolean
  emergencyBypass: boolean
  allowLoopback: boolean
  entries: IpWhitelistEntry[]
  ruleCount: number
  maxEntries: number
  updatedAt: string | null
  currentClientIp: string
  currentIsLoopback: boolean
  currentIpAllowed: boolean
  currentMatchedCidr: string | null
  currentMatchType: string
  serverPort?: number
}

export interface IpWhitelistMatchResult {
  allowed: boolean
  matchType: string
  matchedCidr: string | null
  matchedRemark: string | null
  clientIp: string
}

export type CidrValidationError = 'empty' | 'invalid' | 'wildcard' | null

function isValidIpv4(ip: string): boolean {
  const parts = ip.split('.')
  if (parts.length !== 4) return false
  for (const part of parts) {
    if (!/^(0|[1-9]\d{0,2})$/.test(part)) return false
    const num = Number(part)
    if (num < 0 || num > 255) return false
  }
  return true
}

function isValidIpv6(ip: string): boolean {
  if (!ip.includes(':') || ip.includes('%') || ip.includes('[') || ip.includes(']')) return false
  // Handle optional IPv4-mapped suffix like ::ffff:192.0.2.1
  let work = ip
  let ipv4Groups = 0
  const lastColon = ip.lastIndexOf(':')
  const tail = ip.slice(lastColon + 1)
  if (tail.includes('.')) {
    if (!isValidIpv4(tail)) return false
    work = ip.slice(0, lastColon)
    ipv4Groups = 2
  }
  const doubleColonParts = work.split('::')
  if (doubleColonParts.length > 2) return false
  const left = doubleColonParts[0] ? doubleColonParts[0].split(':') : []
  const right = doubleColonParts.length === 2 && doubleColonParts[1] ? doubleColonParts[1].split(':') : []
  const groups = [...left, ...right]
  for (const group of groups) {
    if (!/^[0-9a-fA-F]{1,4}$/.test(group)) return false
  }
  const totalGroups = groups.length + ipv4Groups
  return doubleColonParts.length === 2 ? totalGroups < 8 : totalGroups === 8
}

export function isValidIpLiteral(raw: string): boolean {
  const value = (raw || '').trim()
  if (!value || value.length > 45 || value.includes('%')) return false
  return isValidIpv4(value) || isValidIpv6(value)
}

export function validateCidrInput(raw: string): CidrValidationError {
  const value = (raw || '').trim()
  if (!value) return 'empty'
  const parts = value.split('/')
  if (parts.length > 2) return 'invalid'
  const ip = parts[0].trim()
  const v4 = isValidIpv4(ip)
  const v6 = !v4 && isValidIpv6(ip)
  if (!v4 && !v6) return 'invalid'
  if (parts.length === 1) return null

  const prefixText = parts[1].trim()
  if (!/^\d{1,3}$/.test(prefixText)) return 'invalid'
  const prefix = Number(prefixText)
  const maxBits = v4 ? 32 : 128
  if (prefix === 0) return 'wildcard'
  if (prefix < 1 || prefix > maxBits) return 'invalid'
  // Reject IPv4-mapped wildcard (::ffff:x.x.x.x/<=96)
  if (v6 && ip.toLowerCase().startsWith('::ffff:') && ip.includes('.') && prefix <= 96) {
    return 'wildcard'
  }
  return null
}

async function whitelistFetch<T>(url: string, init: RequestInit = {}): Promise<T> {
  const res = await fetch(url, {
    credentials: 'same-origin',
    cache: 'no-store',
    ...init,
    headers: {
      Accept: 'application/json',
      'X-Requested-With': 'XMLHttpRequest',
      ...(init.body ? { 'Content-Type': 'application/json' } : {}),
      ...(init.headers || {}),
    },
  })
  const text = await res.text()
  let parsed: Record<string, unknown> = {}
  if (text) {
    try {
      parsed = JSON.parse(text) as Record<string, unknown>
    } catch {
      // Non-JSON response
    }
  }
  if (!res.ok || parsed.success === false) {
    const msg = typeof parsed.message === 'string' && parsed.message.trim()
      ? parsed.message.trim()
      : `HTTP ${res.status}`
    throw new Error(msg)
  }
  return parsed.data as T
}

export function fetchIpWhitelistSummary(signal?: AbortSignal): Promise<IpWhitelistSummary> {
  return whitelistFetch<IpWhitelistSummary>('/api/settings/ip-whitelist/summary', { signal })
}

export function fetchIpWhitelistStatus(signal?: AbortSignal): Promise<IpWhitelistStatus> {
  return whitelistFetch<IpWhitelistStatus>('/api/settings/ip-whitelist/status', { signal })
}

export function saveIpWhitelistConfig(payload: {
  enabled: boolean
  allowLoopback: boolean
  entries: IpWhitelistEntry[]
}): Promise<IpWhitelistStatus> {
  return whitelistFetch<IpWhitelistStatus>('/api/settings/ip-whitelist/save', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function testIpWhitelistMatch(payload: {
  ip: string
  allowLoopback: boolean
  entries: IpWhitelistEntry[]
}): Promise<IpWhitelistMatchResult> {
  return whitelistFetch<IpWhitelistMatchResult>('/api/settings/ip-whitelist/test', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}
