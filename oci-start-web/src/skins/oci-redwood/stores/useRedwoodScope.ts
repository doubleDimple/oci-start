import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import { isCancel } from 'axios'
import {
  getInstanceParent,
  getInstanceRegions,
  getInstanceTenants,
  instanceError,
  isInstanceTenantId,
  type InstanceRow,
  type InstanceTenant,
} from '@/api/instances'
import type { TenantRow } from '@/api/tenant'

export const REDWOOD_PAGE_SIZE = 5
const SCOPE_STORAGE_KEY = 'oci_redwood_scope_v1'

export interface SplitRegions {
  home: InstanceTenant | null
  extras: InstanceTenant[]
}

export interface PageSlice<T> {
  items: T[]
  page: number
  totalPages: number
  total: number
  paginated: boolean
}

export function splitAccountRegions(
  parent: InstanceTenant | null,
  regions: InstanceTenant[],
): SplitRegions {
  if (!parent) return { home: null, extras: [] }
  if (!regions.length) return { home: parent, extras: [] }
  const home =
    regions.find(item => item.id === parent.id)
    || regions.find(item => parent.region && item.region === parent.region)
    || regions[0]
    || parent
  const extras = regions.filter(item => item.id !== home.id)
  return { home, extras }
}

export function paginateFive<T>(items: T[], requestedPage: number, pageSize = REDWOOD_PAGE_SIZE): PageSlice<T> {
  const total = items.length
  const paginated = total > pageSize
  const totalPages = Math.max(1, Math.ceil(total / pageSize))
  const page = Math.min(Math.max(1, Math.floor(requestedPage || 1)), totalPages)
  const slice = paginated ? items.slice((page - 1) * pageSize, page * pageSize) : items
  return { items: slice, page, totalPages, total, paginated }
}

export function accountDisplayName(account: InstanceTenant | null | undefined): string {
  if (!account) return ''
  return account.userName || account.tenancyName || `#${account.id}`
}

export function resolveKnownParentId(
  candidateId: string,
  accounts: InstanceTenant[],
  regionsMap: Record<string, InstanceTenant[]>,
  tenantDetailCache: Record<string, TenantRow>,
): string | null {
  if (!candidateId) return null
  if (accounts.some(item => item.id === candidateId)) return candidateId
  for (const [parentId, list] of Object.entries(regionsMap)) {
    if (list.some(item => item.id === candidateId)) return parentId
  }
  const cached = tenantDetailCache[candidateId]
  if (cached) {
    // Legacy Java Long `parenId` can be rounded by JS JSON.parse (> Number.MAX_SAFE_INTEGER).
    // Only trust string IDs (or parenIdStr) or safe JS integers, and verify against loaded accounts.
    const rawParent =
      typeof cached.parenIdStr === 'string' && cached.parenIdStr
        ? cached.parenIdStr
        : typeof cached.parenId === 'string'
          ? cached.parenId
          : typeof cached.parenId === 'number' && Number.isSafeInteger(cached.parenId)
            ? String(cached.parenId)
            : ''
    if (rawParent && rawParent !== '0' && rawParent !== candidateId) {
      if (!accounts.length || accounts.some(item => item.id === rawParent)) {
        return rawParent
      }
    }
    const ocid = typeof cached.tenantId === 'string' ? cached.tenantId : ''
    if (ocid && accounts.length) {
      const matching = accounts.filter(item => item.tenantId && item.tenantId === ocid)
      if (matching.length === 1) return matching[0]!.id
    }
  }
  return null
}

function readStoredScope(): { accountId: string | null; regionId: string | null } {
  try {
    const raw = sessionStorage.getItem(SCOPE_STORAGE_KEY)
    if (!raw) return { accountId: null, regionId: null }
    const parsed = JSON.parse(raw) as { accountId?: unknown; regionId?: unknown }
    const accountId = isInstanceTenantId(parsed?.accountId) ? parsed.accountId : null
    const regionId = accountId && isInstanceTenantId(parsed?.regionId) ? parsed.regionId : null
    return { accountId, regionId }
  } catch {
    return { accountId: null, regionId: null }
  }
}

function writeStoredScope(accountId: string | null, regionId: string | null) {
  try {
    if (!accountId) {
      sessionStorage.removeItem(SCOPE_STORAGE_KEY)
    } else {
      sessionStorage.setItem(SCOPE_STORAGE_KEY, JSON.stringify({ accountId, regionId }))
    }
  } catch {
    /* ignore */
  }
}

export const useRedwoodScopeStore = defineStore('redwoodScope', () => {
  const initial = readStoredScope()
  const accounts = ref<InstanceTenant[]>([])
  const accountsLoading = ref(false)
  const accountsLoaded = ref(false)
  const accountsError = ref('')

  const regionsMap = ref<Record<string, InstanceTenant[]>>({})
  const regionsLoadingId = ref('')
  const regionsError = ref('')

  const activeAccountId = ref<string | null>(initial.accountId)
  const activeRegionId = ref<string | null>(initial.regionId)
  const tenantDetailCache = ref<Record<string, TenantRow>>({})
  const instanceDetailCache = ref<Record<string, InstanceRow>>({})

  function cacheTenantRow(row: TenantRow | null | undefined) {
    if (!row?.id) return
    tenantDetailCache.value = { ...tenantDetailCache.value, [String(row.id)]: row }
  }

  function cacheInstanceRow(row: InstanceRow | null | undefined) {
    if (!row?.id) return
    instanceDetailCache.value = { ...instanceDetailCache.value, [String(row.id)]: row }
  }

  let accountController: AbortController | undefined
  let accountsPromise: Promise<void> | null = null
  let regionController: AbortController | undefined
  let resolveController: AbortController | undefined

  const activeAccount = computed<InstanceTenant | null>(() =>
    activeAccountId.value ? accounts.value.find(item => item.id === activeAccountId.value) ?? null : null,
  )

  const activeAccountRegions = computed<InstanceTenant[]>(() =>
    activeAccountId.value ? regionsMap.value[activeAccountId.value] ?? [] : [],
  )

  const splitActiveRegions = computed<SplitRegions>(() =>
    splitAccountRegions(activeAccount.value, activeAccountRegions.value),
  )

  const activeRegion = computed<InstanceTenant | null>(() => {
    if (!activeAccountId.value) return null
    if (!activeRegionId.value) return null
    const found = activeAccountRegions.value.find(item => item.id === activeRegionId.value)
    if (found) return found
    if (activeAccount.value && activeAccount.value.id === activeRegionId.value) return activeAccount.value
    return null
  })

  /** Tenant ID to pass to scoped OCI pages (`route.query.tenantId`). */
  const effectiveTenantId = computed<string>(() => {
    if (!activeAccountId.value) return ''
    return activeRegionId.value || activeAccountId.value
  })

  async function loadAccounts(force = false) {
    if (!force && accountsPromise) return accountsPromise
    if (accountsLoaded.value && !force) return
    accountController?.abort()
    const controller = new AbortController()
    accountController = controller
    accountsLoading.value = true
    accountsError.value = ''
    const task = (async () => {
      try {
        const list = await getInstanceTenants(controller.signal)
        if (controller !== accountController) return
        accounts.value = list
        accountsLoaded.value = true
        if (activeAccountId.value && !list.some(item => item.id === activeAccountId.value)) {
          const candidates = [activeRegionId.value, activeAccountId.value].filter(
            (val, idx, arr): val is string => Boolean(val) && arr.indexOf(val) === idx,
          )
          let healed = false
          for (const candidate of candidates) {
            const knownParent = resolveKnownParentId(candidate, list, regionsMap.value, tenantDetailCache.value)
            if (knownParent && list.some(item => item.id === knownParent)) {
              selectAccount(knownParent, candidate)
              healed = true
              break
            }
            const resolvedParent = await getInstanceParent(candidate, list, controller.signal).catch(() => null)
            if (controller !== accountController) return
            if (resolvedParent && list.some(item => item.id === resolvedParent)) {
              selectAccount(resolvedParent, candidate)
              healed = true
              break
            }
          }
          if (!healed) {
            selectFleet()
          }
        } else if (activeAccountId.value) {
          void loadRegions(activeAccountId.value)
        }
      } catch (cause) {
        if (controller !== accountController || isCancel(cause)) return
        accountsError.value = instanceError(cause)
      } finally {
        if (controller === accountController) {
          accountsLoading.value = false
          accountsPromise = null
        }
      }
    })()
    accountsPromise = task
    return task
  }

  async function loadRegions(parentId: string, force = false) {
    if (!isInstanceTenantId(parentId)) return
    if (!force && regionsMap.value[parentId]?.length) return
    regionController?.abort()
    const controller = new AbortController()
    regionController = controller
    regionsLoadingId.value = parentId
    regionsError.value = ''
    try {
      const list = await getInstanceRegions(parentId, controller.signal)
      if (controller !== regionController) return
      regionsMap.value = { ...regionsMap.value, [parentId]: list }
    } catch (cause) {
      if (controller !== regionController || isCancel(cause)) return
      regionsError.value = instanceError(cause)
    } finally {
      if (controller === regionController) regionsLoadingId.value = ''
    }
  }

  function selectFleet() {
    activeAccountId.value = null
    activeRegionId.value = null
    writeStoredScope(null, null)
  }

  function selectAccount(accountId: string, regionId?: string | null) {
    if (!isInstanceTenantId(accountId)) return
    const knownParent = resolveKnownParentId(
      accountId,
      accounts.value,
      regionsMap.value,
      tenantDetailCache.value,
    )
    const canonicalAccountId = knownParent || accountId
    // Never store an unrecognised / rounded Snowflake ID once the parent account list is loaded.
    if (accountsLoaded.value && accounts.value.length > 0 && !accounts.value.some(item => item.id === canonicalAccountId)) {
      const targetRegion = regionId && isInstanceTenantId(regionId) ? regionId : accountId
      void syncFromRouteTenantId(targetRegion)
      return
    }
    const fallbackRegion = knownParent && knownParent !== accountId ? accountId : canonicalAccountId
    activeAccountId.value = canonicalAccountId
    // Default to Home Region (= parent account row id) unless explicitly set to null ("All regions") or a specific region id.
    const nextRegion = regionId === undefined ? fallbackRegion : regionId
    activeRegionId.value = nextRegion && isInstanceTenantId(nextRegion) ? nextRegion : null
    writeStoredScope(activeAccountId.value, activeRegionId.value)
    void loadRegions(canonicalAccountId)
  }

  function selectRegion(regionId: string | null) {
    if (!activeAccountId.value) return
    activeRegionId.value = regionId && isInstanceTenantId(regionId) ? regionId : null
    writeStoredScope(activeAccountId.value, activeRegionId.value)
  }

  /** Keep topbar account/region context aligned when user deep-links into a tenantId route. */
  async function syncFromRouteTenantId(rawTenantId: unknown) {
    const id = typeof rawTenantId === 'string' ? rawTenantId : ''
    if (!isInstanceTenantId(id)) return

    if (!accountsLoaded.value) await loadAccounts()

    const activeIsValidParent = Boolean(
      activeAccountId.value && accounts.value.some(item => item.id === activeAccountId.value),
    )
    if (activeIsValidParent && activeRegionId.value === id) {
      return
    }
    if (activeIsValidParent && activeAccountId.value === id) {
      selectRegion(id)
      return
    }

    const directParent = accounts.value.find(item => item.id === id)
    if (directParent) {
      selectAccount(directParent.id, directParent.id)
      return
    }
    const knownParent = resolveKnownParentId(id, accounts.value, regionsMap.value, tenantDetailCache.value)
    if (knownParent && accounts.value.some(item => item.id === knownParent)) {
      selectAccount(knownParent, id)
      return
    }
    if (!accounts.value.length) return
    resolveController?.abort()
    const controller = new AbortController()
    resolveController = controller
    try {
      const parentId = await getInstanceParent(id, accounts.value, controller.signal)
      if (controller !== resolveController || !parentId) return
      selectAccount(parentId, id)
    } catch {
      /* ignore silent sync error */
    }
  }

  function dispose() {
    accountController?.abort()
    regionController?.abort()
    resolveController?.abort()
  }

  return {
    accounts,
    accountsLoading,
    accountsLoaded,
    accountsError,
    regionsMap,
    regionsLoadingId,
    regionsError,
    activeAccountId,
    activeRegionId,
    activeAccount,
    activeAccountRegions,
    splitActiveRegions,
    activeRegion,
    effectiveTenantId,
    tenantDetailCache,
    instanceDetailCache,
    cacheTenantRow,
    cacheInstanceRow,
    loadAccounts,
    loadRegions,
    selectFleet,
    selectAccount,
    selectRegion,
    syncFromRouteTenantId,
    dispose,
  }
})
