import { defineStore } from 'pinia'
import { fetchUserInfo, logout } from '@/api/user'
import { noteSessionVerified } from '@/utils/session'

let loadGeneration = 0

const RANDOM_FALLBACK_PREFIXES = [
  '云端行者', '星海领航', '极光守望', '沧澜漫步', '流云执掌',
  '星辰护卫', '青岚巡航', '曦光使者', '浮光掠影', '苍穹守夜',
]

function makeRandomFallbackName(): string {
  const prefix = RANDOM_FALLBACK_PREFIXES[Math.floor(Math.random() * RANDOM_FALLBACK_PREFIXES.length)] || '云端行者'
  const suffix = Math.floor(1000 + Math.random() * 9000)
  return `${prefix}-${suffix}`
}

export const useUserStore = defineStore('user', {
  state: () => ({
    username: '',
    nickname: '',
    fallbackDisplayName: '',
    loading: false,
    loadFailed: false,
    signingOut: false,
  }),
  getters: {
    displayName: state => state.nickname.trim() || state.fallbackDisplayName,
  },
  actions: {
    setNickname(nickname: string) {
      this.nickname = typeof nickname === 'string' ? nickname.trim() : ''
      if (!this.nickname && !this.fallbackDisplayName) {
        this.fallbackDisplayName = makeRandomFallbackName()
      }
    },
    async load(signal?: AbortSignal) {
      const generation = ++loadGeneration
      this.loading = true
      this.loadFailed = false
      try {
        const res = await fetchUserInfo({ signal })
        if (signal?.aborted || generation !== loadGeneration) return
        if (res?.success !== true || typeof res.data?.username !== 'string' || !res.data.username.trim()) throw new Error('Invalid user response')
        this.username = res.data.username
        this.nickname = typeof res.data?.nickname === 'string' ? res.data.nickname.trim() : ''
        const serverDisplay = typeof res.data?.displayName === 'string' ? res.data.displayName.trim() : ''
        this.fallbackDisplayName = (serverDisplay && serverDisplay.toLowerCase() !== this.username.trim().toLowerCase())
          ? serverDisplay
          : (this.fallbackDisplayName || makeRandomFallbackName())
        noteSessionVerified()
      } catch {
        if (!signal?.aborted && generation === loadGeneration) this.loadFailed = true
      } finally {
        if (generation === loadGeneration) this.loading = false
      }
    },
    async signOut() {
      if (this.signingOut) return false
      this.signingOut = true
      try {
        const res = await logout()
        if (res?.success !== true) throw new Error('Logout not acknowledged')
        this.username = ''
        this.nickname = ''
        this.fallbackDisplayName = ''
        window.location.assign('/login')
        return true
      } catch {
        this.signingOut = false
        return false
      }
    },
  },
})
