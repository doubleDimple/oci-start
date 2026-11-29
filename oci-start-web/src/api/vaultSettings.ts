import JSEncrypt from '@/views/auth/vendor/jsencrypt'

export interface VaultPublicStatus {
  enabled: boolean
  sealed: boolean
  unlocked: boolean
  h2Encrypted: boolean
  transitioning: boolean
}

export interface VaultStatus extends VaultPublicStatus {
  envAutoUnlocked: boolean
  unlockedWithRecovery: boolean
  encryptedFiles: number
  plaintextFiles: number
  dataDir: string
  uploadDir: string
  updatedAt: string | null
  publicKey: string | null
  cliCatCommand: string
  cliStatusCommand: string
}

export interface VaultEnableResponse {
  success: boolean
  recoveryKey: string
  encryptedFilesConverted: number
  restarting: boolean
  message: string
}

export interface VaultDisableResponse {
  success: boolean
  decryptedFilesConverted: number
  restarting: boolean
  message: string
}

export interface VaultRotateResponse {
  success: boolean
  recoveryKey: string
  message: string
}

export interface VaultPendingResponse {
  success: boolean
  convertedCount: number
  encryptedFiles: number
  plaintextFiles: number
  message: string
}

function encryptWithPublicKey(value: string, publicKey: string | null | undefined): string | null {
  if (!publicKey || !publicKey.trim()) return null
  try {
    const enc = new JSEncrypt()
    enc.setPublicKey(publicKey)
    const out = enc.encrypt(value)
    return typeof out === 'string' && out.length > 0 ? out : null
  } catch {
    return null
  }
}

async function vaultFetch<T>(url: string, init: RequestInit = {}): Promise<T> {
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
  return parsed as unknown as T
}

export function fetchVaultPublicStatus(): Promise<VaultPublicStatus> {
  return vaultFetch<VaultPublicStatus>('/api/vault/status')
}

export function fetchVaultStatus(): Promise<VaultStatus> {
  return vaultFetch<VaultStatus>('/api/settings/vault/status')
}

export function enableVaultEncryption(masterPassword: string, publicKey: string | null): Promise<VaultEnableResponse> {
  const encrypted = encryptWithPublicKey(masterPassword, publicKey)
  const payload = encrypted ? { encryptedMasterPassword: encrypted } : { masterPassword }
  return vaultFetch<VaultEnableResponse>('/api/settings/vault/enable', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function disableVaultEncryption(currentSecret: string, publicKey: string | null): Promise<VaultDisableResponse> {
  const encrypted = encryptWithPublicKey(currentSecret, publicKey)
  const payload = encrypted ? { encryptedCurrentSecret: encrypted } : { currentSecret }
  return vaultFetch<VaultDisableResponse>('/api/settings/vault/disable', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function rotateVaultPassword(
  currentSecret: string,
  newMasterPassword: string,
  publicKey: string | null,
): Promise<VaultRotateResponse> {
  const encOld = encryptWithPublicKey(currentSecret, publicKey)
  const encNew = encryptWithPublicKey(newMasterPassword, publicKey)
  const payload: Record<string, string> = {}
  if (encOld) payload.encryptedCurrentSecret = encOld
  else payload.currentSecret = currentSecret
  if (encNew) payload.encryptedNewMasterPassword = encNew
  else payload.newMasterPassword = newMasterPassword
  return vaultFetch<VaultRotateResponse>('/api/settings/vault/rotate-password', {
    method: 'POST',
    body: JSON.stringify(payload),
  })
}

export function sealVaultNow(): Promise<{ success: boolean; sealing: boolean; message: string }> {
  return vaultFetch('/api/settings/vault/seal', { method: 'POST', body: '{}' })
}

export function encryptPendingVaultFiles(): Promise<VaultPendingResponse> {
  return vaultFetch<VaultPendingResponse>('/api/settings/vault/encrypt-pending', { method: 'POST', body: '{}' })
}

export function validateVaultPasswordLocal(password: string): string | null {
  if (!password) return 'empty'
  if (password.length < 8) return 'tooShort'
  if (password.length > 128) return 'tooLong'
  if (password.trim().length !== password.length) return 'spaces'
  if (!/[A-Za-z]/.test(password) || !/\d/.test(password)) return 'complexity'
  return null
}

/**
 * Generate a cryptographically strong, high-complexity master key (default 48 chars, ~310+ bits entropy)
 * guaranteed to include uppercase, lowercase, digits, and special symbols.
 */
export function generateStrongVaultMasterKey(length = 48): string {
  const random = globalThis.crypto
  if (!random?.getRandomValues) {
    throw new Error('Secure random generator unavailable')
  }
  const targetLen = Math.max(32, Math.min(96, length))
  const groups = [
    'ABCDEFGHJKLMNPQRSTUVWXYZ',
    'abcdefghijkmnopqrstuvwxyz',
    '23456789',
    '!@#$%^&*()-_=+[]{}~',
  ]
  const alphabet = groups.join('')

  const pickIndex = (size: number): number => {
    const limit = 256 - (256 % size)
    const buf = new Uint8Array(1)
    do {
      random.getRandomValues(buf)
    } while (buf[0]! >= limit)
    return buf[0]! % size
  }
  const pickChar = (pool: string) => pool[pickIndex(pool.length)]!

  // Guarantee rich representation of every character class
  const chars: string[] = []
  for (let i = 0; i < 4; i++) {
    for (const group of groups) {
      chars.push(pickChar(group))
    }
  }
  while (chars.length < targetLen) {
    chars.push(pickChar(alphabet))
  }
  // Cryptographic Fisher-Yates shuffle
  for (let i = chars.length - 1; i > 0; i--) {
    const j = pickIndex(i + 1)
    const tmp = chars[i]!
    chars[i] = chars[j]!
    chars[j] = tmp
  }
  return chars.join('')
}

/**
 * Poll `/api/vault/status` until the server completes its graceful reload and reaches `expectedEnabled`
 * (or reaches `sealed === true` when sealing).
 */
export async function waitForVaultTransition(options: {
  expectSealed?: boolean
  expectEnabled?: boolean
  maxAttempts?: number
  intervalMs?: number
}): Promise<boolean> {
  const maxAttempts = options.maxAttempts ?? 80
  const intervalMs = options.intervalMs ?? 900
  // Initial brief wait so Spring context close actually begins before we start polling
  await new Promise(resolve => setTimeout(resolve, 1400))
  for (let i = 0; i < maxAttempts; i++) {
    try {
      const st = await fetchVaultPublicStatus()
      if (options.expectSealed) {
        if (st.sealed) return true
      } else if (!st.transitioning && !st.sealed) {
        if (options.expectEnabled === undefined || st.enabled === options.expectEnabled) {
          return true
        }
      }
    } catch {
      // Expected while backend gracefully closes and re-opens the port
    }
    await new Promise(resolve => setTimeout(resolve, intervalMs))
  }
  return false
}
