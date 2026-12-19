<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { theme, themeMode, setTheme, type ThemePreference } from '@/composables/useTheme'
import { useLocale } from '@/composables/useLocale'
import { siteLogoName } from '@/composables/useSiteBrand'
import { useUserStore } from '@/stores/user'
import { headerVersionSnapshot } from '@/api/headerVersion'
import RedwoodGlobalSearch from './RedwoodGlobalSearch.vue'
import HeaderMessages from '@/components/header/HeaderMessages.vue'
import HeaderVersion from '@/components/header/HeaderVersion.vue'
import UserAvatar from '@/components/UserAvatar.vue'
import { useSecurityOnboarding } from '@/composables/useSecurityOnboarding'
import {
  REDWOOD_PAGE_SIZE,
  accountDisplayName,
  paginateFive,
  useRedwoodScopeStore,
} from '../stores/useRedwoodScope'
import { PLATFORM_OPS_GROUPS, isPlatformPath, type RedwoodNavItem } from '../nav/redwoodNav'

const props = defineProps<{
  compactViewport: boolean
  megaOpen: boolean
  mobileNavOpen: boolean
}>()

const emit = defineEmits<{
  (e: 'open-mega'): void
  (e: 'toggle-mobile-nav'): void
  (e: 'open-theme-drawer'): void
  (e: 'select-fleet'): void
  (e: 'select-account', accountId: string, regionId: string | null): void
  (e: 'select-region', regionId: string | null): void
  (e: 'navigate-item', item: RedwoodNavItem): void
  (e: 'go-home'): void
}>()

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const user = useUserStore()
const scope = useRedwoodScopeStore()
const onboarding = useSecurityOnboarding()
const { locale, setLocale, syncing: localeSyncing } = useLocale()

const versionRef = ref<InstanceType<typeof HeaderVersion>>()
const messagesRef = ref<InstanceType<typeof HeaderMessages>>()
const accountWrap = ref<HTMLElement | null>(null)
const regionWrap = ref<HTMLElement | null>(null)
const opsWrap = ref<HTMLElement | null>(null)
const accountSearchEl = ref<HTMLInputElement | null>(null)
const regionSearchEl = ref<HTMLInputElement | null>(null)

const accountPopOpen = ref(false)
const regionPopOpen = ref(false)
const opsPopOpen = ref(false)

const accountQuery = ref('')
const accountPage = ref(1)
const regionQuery = ref('')
const regionPage = ref(1)

const userRequest = new AbortController()
let disposed = false

defineExpose({
  closeMessages: () => messagesRef.value?.close(),
})

const currentPath = computed(() =>
  typeof route.meta.canonicalPath === 'string' ? route.meta.canonicalPath : route.path,
)
const isPlatform = computed(() => isPlatformPath(currentPath.value))
const userLabel = computed(() => user.displayName || t(user.loading ? 'header.loading' : 'header.user'))
const themeIcon = computed(() =>
  themeMode.value === 'system'
    ? 'i-mdi-monitor'
    : theme.value === 'dark'
      ? 'i-mdi-weather-night'
      : 'i-mdi-white-balance-sunny',
)
const languageLabel = computed(() => `${t('header.language')} · ${locale.value === 'zh' ? '简体中文' : 'English'}`)

const accountButtonLabel = computed(() => {
  if (isPlatform.value) return t('redwood.platformGlobal')
  if (!scope.activeAccountId) {
    return scope.accountsLoaded
      ? t('redwood.allAccountsShort', { count: scope.accounts.length })
      : t('redwood.allAccounts')
  }
  const directName = accountDisplayName(scope.activeAccount)
  if (directName) return directName
  const cached = scope.tenantDetailCache[scope.activeAccountId]
  const cachedName = cached?.defName || cached?.tenancyName || cached?.userName
  if (cachedName) return String(cachedName)
  return scope.accountsLoading ? t('redwood.accountLoading') : `#${scope.activeAccountId}`
})

const showRegionDropdown = computed(() => Boolean(scope.activeAccountId) && !isPlatform.value)

const regionButtonLabel = computed(() => {
  if (!scope.activeAccountId) return ''
  const totalRegions = Math.max(1, scope.activeAccountRegions.length)
  if (!scope.activeRegionId) {
    return t('redwood.allRegionsShort', { count: totalRegions })
  }
  const active = scope.activeRegion
  if (active?.region) return active.region
  const cached = scope.tenantDetailCache[scope.activeRegionId]
  if (cached?.region) return String(cached.region)
  if (scope.regionsLoadingId === scope.activeAccountId) return t('redwood.regionLoading')
  return scope.activeAccount?.region || `#${scope.activeRegionId}`
})

const filteredAccounts = computed(() => {
  const q = accountQuery.value.trim().toLowerCase()
  if (!q) return scope.accounts
  return scope.accounts.filter(acc =>
    `${acc.userName} ${acc.tenancyName} ${acc.region} ${acc.id}`.toLowerCase().includes(q),
  )
})

const pagedAccounts = computed(() => paginateFive(filteredAccounts.value, accountPage.value, REDWOOD_PAGE_SIZE))

const filteredExtraRegions = computed(() => {
  const q = regionQuery.value.trim().toLowerCase()
  const extras = scope.splitActiveRegions.extras
  if (!q) return extras
  return extras.filter(r => `${r.region} ${r.tenancyName} ${r.userName}`.toLowerCase().includes(q))
})

const pagedExtraRegions = computed(() =>
  paginateFive(filteredExtraRegions.value, regionPage.value, REDWOOD_PAGE_SIZE),
)

watch(accountQuery, () => {
  accountPage.value = 1
})
watch(regionQuery, () => {
  regionPage.value = 1
})
watch(
  () => scope.activeAccountId,
  () => {
    regionQuery.value = ''
    regionPage.value = 1
  },
)

function closeAllPopovers(except?: 'account' | 'region' | 'ops') {
  if (except !== 'account') accountPopOpen.value = false
  if (except !== 'region') regionPopOpen.value = false
  if (except !== 'ops') opsPopOpen.value = false
}

async function toggleAccountPopover() {
  const next = !accountPopOpen.value
  closeAllPopovers(next ? 'account' : undefined)
  accountPopOpen.value = next
  if (next) {
    void scope.loadAccounts(!scope.accounts.length || Boolean(scope.accountsError))
    await nextTick()
    accountSearchEl.value?.focus()
  }
}

async function toggleRegionPopover() {
  const next = !regionPopOpen.value
  closeAllPopovers(next ? 'region' : undefined)
  regionPopOpen.value = next
  if (next && scope.activeAccountId) {
    void scope.loadRegions(scope.activeAccountId, true)
    await nextTick()
    regionSearchEl.value?.focus()
  }
}

function toggleOpsPopover() {
  const next = !opsPopOpen.value
  closeAllPopovers(next ? 'ops' : undefined)
  opsPopOpen.value = next
}

function handlePickFleet() {
  closeAllPopovers()
  emit('select-fleet')
}

function handlePickAccount(accountId: string) {
  closeAllPopovers()
  emit('select-account', accountId, accountId)
}

function handlePickRegion(regionId: string | null) {
  closeAllPopovers()
  emit('select-region', regionId)
}

function handlePickOpsItem(item: RedwoodNavItem) {
  closeAllPopovers()
  emit('navigate-item', item)
}

function handleAccountPrev() {
  accountPage.value = Math.max(1, pagedAccounts.value.page - 1)
}

function handleAccountNext() {
  accountPage.value = Math.min(pagedAccounts.value.totalPages, pagedAccounts.value.page + 1)
}

function handleRegionPrev() {
  regionPage.value = Math.max(1, pagedExtraRegions.value.page - 1)
}

function handleRegionNext() {
  regionPage.value = Math.min(pagedExtraRegions.value.totalPages, pagedExtraRegions.value.page + 1)
}

function handleRetryAccounts() {
  void scope.loadAccounts(true)
}

function handleRetryRegions() {
  if (scope.activeAccountId) void scope.loadRegions(scope.activeAccountId, true)
}

function handleChangeTheme(value: unknown) {
  if (value === 'dark' || value === 'light' || value === 'system') {
    setTheme(value as ThemePreference)
  }
}

async function handleChangeLocale(value: unknown) {
  if (value !== 'zh' && value !== 'en') return
  const ok = await setLocale(value)
  if (!ok && !disposed) ElMessage.error(t('header.localeFailed'))
}

async function handleSignOut() {
  if (user.signingOut) return
  const ok = await user.signOut()
  if (!ok && !disposed) ElMessage.error(t('header.logoutFailed'))
}

function handleUserCommand(value: unknown) {
  if (value === 'announcements') {
    const tid = scope.effectiveTenantId || scope.accounts[0]?.id || ''
    if (tid) {
      if (!scope.effectiveTenantId && scope.accounts[0]) {
        scope.selectAccount(scope.accounts[0].id, scope.accounts[0].id)
      }
      void router.push({ path: '/redwood/announcements', query: { tenantId: tid, cloudType: '1' } })
    } else {
      ElMessage.warning(t('redwood.scopeNeedAccount'))
      void router.push('/tenants/list')
    }
  }
  else if (value === 'themeLight') handleChangeTheme('light')
  else if (value === 'themeDark') handleChangeTheme('dark')
  else if (value === 'themeSystem') handleChangeTheme('system')
  else if (value === 'toggleLocale') void handleChangeLocale(locale.value === 'zh' ? 'en' : 'zh')
  else if (value === 'securityOnboarding') onboarding.openSecurityOnboardingModal()
  else if (value === 'dataMigration') void router.push('/migration/migPage')
  else if (value === 'auditLogs') void router.push('/system/auditLogs')
  else if (value === 'about') versionRef.value?.open()
  else if (value === 'logout') void handleSignOut()
  else if (value === 'retry') void user.load(userRequest.signal)
  else if (value === 'appearance') emit('open-theme-drawer')
}

function handleOutsideClick(event: MouseEvent) {
  const target = event.target as Node | null
  if (!target) return
  if (accountPopOpen.value && !accountWrap.value?.contains(target)) accountPopOpen.value = false
  if (regionPopOpen.value && !regionWrap.value?.contains(target)) regionPopOpen.value = false
  if (opsPopOpen.value && !opsWrap.value?.contains(target)) opsPopOpen.value = false
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') closeAllPopovers()
}

function isOpsActive(item: RedwoodNavItem): boolean {
  return currentPath.value === item.href
}

onMounted(() => {
  document.addEventListener('click', handleOutsideClick)
  document.addEventListener('keydown', handleKeydown)
})

onBeforeUnmount(() => {
  disposed = true
  userRequest.abort()
  document.removeEventListener('click', handleOutsideClick)
  document.removeEventListener('keydown', handleKeydown)
})
</script>

<template>
  <div class="rw-topbar-wrap" :class="{ 'is-compact': props.compactViewport }">
    <button
      v-if="props.compactViewport && (accountPopOpen || regionPopOpen || opsPopOpen)"
      type="button"
      class="rw-mobile-pop-backdrop"
      tabindex="-1"
      :aria-label="t('header.collapseNav')"
      @click="closeAllPopovers()"
    />

    <header class="rw-topbar">
      <div class="rw-topbar-left">
        <button
          v-if="props.compactViewport"
          type="button"
          class="rw-top-icon-btn"
          :aria-label="t(props.mobileNavOpen ? 'header.collapseNav' : 'header.expandNav')"
          :aria-expanded="props.mobileNavOpen"
          @click="emit('toggle-mobile-nav')"
        >
          <i :class="props.mobileNavOpen ? 'i-mdi-close' : 'i-mdi-menu'" aria-hidden="true" />
        </button>
        <button
          v-else
          type="button"
          class="rw-top-icon-btn"
          :aria-label="t('redwood.openMegaMenu')"
          :aria-expanded="props.megaOpen"
          :title="t('redwood.openMegaMenu')"
          @click="emit('open-mega')"
        >
          <i class="i-mdi-menu" aria-hidden="true" />
        </button>

        <button
          type="button"
          class="rw-brand-btn"
          :title="t('header.home')"
          :aria-label="t('header.home')"
          @click="emit('go-home')"
        >
          <svg class="rw-brand-mark" viewBox="0 0 28 28" fill="none" aria-hidden="true">
            <rect width="28" height="28" rx="5" fill="#423d39" stroke="rgba(255,255,255,0.16)" />
            <path d="M7.5 11.2 14 7.5l6.5 3.7-6.5 3.7-6.5-3.7Z" fill="#6ac3e0" />
            <path d="M7.5 15.2 14 18.9l6.5-3.7" stroke="#e8dfd6" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" />
            <path d="M7.5 18.8 14 22.5l6.5-3.7" stroke="#e07b53" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" />
          </svg>
          <span class="rw-brand-text">
            <strong>{{ siteLogoName || t('brand') }}</strong>
            <span v-if="!props.compactViewport" class="rw-brand-tag">{{ t('redwood.brandTag') }}</span>
          </span>
        </button>
      </div>

      <div v-if="!props.compactViewport" class="rw-topbar-search">
        <RedwoodGlobalSearch
          @navigate-item="item => emit('navigate-item', item)"
          @select-account="(accId, regId) => emit('select-account', accId, regId)"
        />
      </div>

      <div class="rw-topbar-right">
        <!-- Desktop inline Account & Region pickers (moved to Row 2 bar on mobile) -->
        <template v-if="!props.compactViewport">
          <div ref="accountWrap" class="rw-pop-anchor">
            <button
              type="button"
              class="rw-scope-btn"
              :class="{ 'is-scoped': Boolean(scope.activeAccountId) && !isPlatform, 'is-platform': isPlatform }"
              :aria-expanded="accountPopOpen"
              :aria-label="t('redwood.accountSwitcherAria')"
              :title="t('redwood.accountSwitcherAria')"
              @click.stop="toggleAccountPopover"
            >
              <span class="rw-scope-dot" aria-hidden="true" />
              <span class="rw-scope-label">{{ accountButtonLabel }}</span>
              <i class="i-mdi-chevron-down rw-chevron" aria-hidden="true" />
            </button>

            <div v-if="accountPopOpen" class="rw-dropdown-panel" role="region" :aria-label="t('redwood.accountSwitcherAria')" @click.stop>
              <div class="rw-dropdown-head">
                <input
                  ref="accountSearchEl"
                  v-model="accountQuery"
                  type="search"
                  class="rw-dropdown-search"
                  :placeholder="t('redwood.accountSearch')"
                  :aria-label="t('redwood.accountSearch')"
                />
              </div>

              <div class="rw-dropdown-body">
                <button
                  type="button"
                  class="rw-pick-row"
                  :class="{ active: !scope.activeAccountId }"
                  @click="handlePickFleet"
                >
                  <span class="rw-pick-left">
                    <i class="i-mdi-account-group-outline rw-row-ic" aria-hidden="true" />
                    <span class="rw-pick-name">{{ t('redwood.allAccounts') }}</span>
                  </span>
                  <span class="rw-pick-right">
                    <span v-if="scope.accountsLoaded">{{ t('redwood.accountCount', { count: scope.accounts.length }) }}</span>
                    <i v-if="!scope.activeAccountId" class="i-mdi-check rw-check-ic" aria-hidden="true" />
                  </span>
                </button>

                <div class="rw-dropdown-sep" />

                <div v-if="scope.accountsLoading && !scope.accounts.length" class="rw-dropdown-state">
                  {{ t('redwood.accountLoading') }}
                </div>
                <div v-else-if="scope.accountsError && !scope.accounts.length" class="rw-dropdown-state">
                  <span>{{ scope.accountsError || t('redwood.accountLoadFailed') }}</span>
                  <button type="button" class="rw-inline-link" @click="handleRetryAccounts">{{ t('redwood.accountRetry') }}</button>
                </div>
                <template v-else-if="pagedAccounts.items.length">
                  <button
                    v-for="acc in pagedAccounts.items"
                    :key="acc.id"
                    type="button"
                    class="rw-pick-row"
                    :class="{ active: scope.activeAccountId === acc.id }"
                    :title="`${acc.tenancyName || acc.userName} · ${acc.region}`"
                    @click="handlePickAccount(acc.id)"
                  >
                    <span class="rw-pick-left">
                      <span class="rw-status-dot ok" aria-hidden="true" />
                      <span class="rw-pick-name">{{ accountDisplayName(acc) }}</span>
                    </span>
                    <span class="rw-pick-right">
                      <code v-if="acc.region" class="rw-mono-code">{{ acc.region }}</code>
                      <i v-if="scope.activeAccountId === acc.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
                    </span>
                  </button>
                </template>
                <div v-else class="rw-dropdown-state">{{ t('redwood.accountEmpty') }}</div>
              </div>

              <div v-if="pagedAccounts.paginated" class="rw-dropdown-foot">
                <span>{{ t('redwood.accountCount', { count: pagedAccounts.total }) }} · {{ t('redwood.pageInfo', { page: pagedAccounts.page, total: pagedAccounts.totalPages }) }}</span>
                <div class="rw-pager-btns">
                  <button type="button" class="rw-pager-btn" :disabled="pagedAccounts.page <= 1" @click="handleAccountPrev">{{ t('redwood.prevPage') }}</button>
                  <button type="button" class="rw-pager-btn" :disabled="pagedAccounts.page >= pagedAccounts.totalPages" @click="handleAccountNext">{{ t('redwood.nextPage') }}</button>
                </div>
              </div>
            </div>
          </div>

          <div v-if="showRegionDropdown" ref="regionWrap" class="rw-pop-anchor">
            <button
              type="button"
              class="rw-scope-btn rw-region-btn"
              :aria-expanded="regionPopOpen"
              :aria-label="t('redwood.regionSwitcherAria')"
              :title="t('redwood.regionSwitcherAria')"
              @click.stop="toggleRegionPopover"
            >
              <i class="i-mdi-earth rw-globe-ic" aria-hidden="true" />
              <span class="rw-scope-label rw-mono-label">{{ regionButtonLabel }}</span>
              <i class="i-mdi-chevron-down rw-chevron" aria-hidden="true" />
            </button>

            <div v-if="regionPopOpen" class="rw-dropdown-panel rw-region-panel" role="region" :aria-label="t('redwood.regionSwitcherAria')" @click.stop>
              <div class="rw-dropdown-head">
                <input
                  ref="regionSearchEl"
                  v-model="regionQuery"
                  type="search"
                  class="rw-dropdown-search"
                  :placeholder="t('redwood.regionSearch')"
                  :aria-label="t('redwood.regionSearch')"
                />
              </div>

              <div class="rw-dropdown-body">
                <template v-if="!regionQuery.trim()">
                  <button
                    v-if="scope.splitActiveRegions.home"
                    type="button"
                    class="rw-pick-row"
                    :class="{ active: scope.activeRegionId === scope.splitActiveRegions.home.id }"
                    @click="handlePickRegion(scope.splitActiveRegions.home.id)"
                  >
                    <span class="rw-pick-left">
                      <span class="rw-home-tag">{{ t('redwood.homeBadge') }}</span>
                      <code class="rw-pick-name rw-mono-code">{{ scope.splitActiveRegions.home.region || scope.splitActiveRegions.home.id }}</code>
                    </span>
                    <span class="rw-pick-right">
                      <i v-if="scope.activeRegionId === scope.splitActiveRegions.home.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
                    </span>
                  </button>
                </template>

                <div v-if="scope.regionsLoadingId === scope.activeAccountId && !scope.activeAccountRegions.length" class="rw-dropdown-state">
                  {{ t('redwood.regionLoading') }}
                </div>
                <div v-else-if="scope.regionsError" class="rw-dropdown-state">
                  <span>{{ scope.regionsError || t('redwood.regionLoadFailed') }}</span>
                  <button type="button" class="rw-inline-link" @click="handleRetryRegions">{{ t('redwood.accountRetry') }}</button>
                </div>
                <template v-else-if="scope.splitActiveRegions.extras.length">
                  <div v-if="!regionQuery.trim()" class="rw-dropdown-sep" />
                  <div class="rw-section-bar">
                    <span>{{ t('redwood.extraRegions', { count: filteredExtraRegions.length }) }}</span>
                    <span v-if="pagedExtraRegions.paginated">{{ t('redwood.extraRegionPageHint', { size: REDWOOD_PAGE_SIZE }) }}</span>
                  </div>
                  <template v-if="pagedExtraRegions.items.length">
                    <button
                      v-for="reg in pagedExtraRegions.items"
                      :key="reg.id"
                      type="button"
                      class="rw-pick-row"
                      :class="{ active: scope.activeRegionId === reg.id }"
                      @click="handlePickRegion(reg.id)"
                    >
                      <span class="rw-pick-left">
                        <code class="rw-pick-name rw-mono-code">{{ reg.region || reg.id }}</code>
                      </span>
                      <span class="rw-pick-right">
                        <i v-if="scope.activeRegionId === reg.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
                      </span>
                    </button>
                  </template>
                  <div v-else class="rw-dropdown-state">{{ t('redwood.extraRegionEmpty') }}</div>
                </template>
                <div v-else class="rw-dropdown-state rw-dropdown-muted-top">{{ t('redwood.homeRegionOnly') }}</div>
              </div>

              <div v-if="pagedExtraRegions.paginated" class="rw-dropdown-foot">
                <span>{{ t('redwood.pageInfo', { page: pagedExtraRegions.page, total: pagedExtraRegions.totalPages }) }}</span>
                <div class="rw-pager-btns">
                  <button type="button" class="rw-pager-btn" :disabled="pagedExtraRegions.page <= 1" @click="handleRegionPrev">{{ t('redwood.prevPage') }}</button>
                  <button type="button" class="rw-pager-btn" :disabled="pagedExtraRegions.page >= pagedExtraRegions.totalPages" @click="handleRegionNext">{{ t('redwood.nextPage') }}</button>
                </div>
              </div>
            </div>
          </div>
        </template>

      <!-- Desktop utility actions -->
      <div v-if="!props.compactViewport" class="rw-top-tools">
        <HeaderVersion ref="versionRef" />

        <el-dropdown trigger="click" @command="handleChangeTheme">
          <button
            class="rw-top-icon-btn"
            type="button"
            :title="`${t('header.appearance')} · ${t(`header.${themeMode}`)}`"
            :aria-label="`${t('header.appearance')} · ${t(`header.${themeMode}`)}`"
          >
            <i :class="themeIcon" aria-hidden="true" />
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item
                v-for="mode in ['light', 'dark', 'system']"
                :key="mode"
                :command="mode"
                :class="{ 'is-active': themeMode === mode }"
              >
                <span class="rw-el-menu-label">{{ t(`header.${mode}`) }}</span>
                <i v-if="themeMode === mode" class="i-mdi-check" aria-hidden="true" />
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>

        <button
          class="rw-top-icon-btn"
          type="button"
          :title="t('chrome.title')"
          :aria-label="t('chrome.title')"
          @click="emit('open-theme-drawer')"
        >
          <i class="i-mdi-palette-outline" aria-hidden="true" />
        </button>

        <el-dropdown trigger="click" :disabled="localeSyncing" @command="handleChangeLocale">
          <button
            class="rw-top-icon-btn"
            type="button"
            :disabled="localeSyncing"
            :aria-busy="localeSyncing"
            :title="languageLabel"
            :aria-label="languageLabel"
          >
            <i class="i-mdi-translate" aria-hidden="true" />
          </button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item command="zh" :class="{ 'is-active': locale === 'zh' }">
                <span class="rw-el-menu-label" lang="zh-CN">简体中文</span>
                <i v-if="locale === 'zh'" class="i-mdi-check" aria-hidden="true" />
              </el-dropdown-item>
              <el-dropdown-item command="en" :class="{ 'is-active': locale === 'en' }">
                <span class="rw-el-menu-label" lang="en">English</span>
                <i v-if="locale === 'en'" class="i-mdi-check" aria-hidden="true" />
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>

      <HeaderMessages ref="messagesRef" />

      <!-- Top-Right 3-Dot Platform Ops Menu -->
      <div ref="opsWrap" class="rw-pop-anchor">
        <button
          type="button"
          class="rw-top-icon-btn"
          :class="{ 'is-active': opsPopOpen || isPlatform }"
          :aria-expanded="opsPopOpen"
          :aria-label="t('redwood.opsMenuAria')"
          :title="t('redwood.opsMenuTitle')"
          @click.stop="toggleOpsPopover"
        >
          <i class="i-mdi-dots-vertical" aria-hidden="true" />
        </button>

        <div v-if="opsPopOpen" class="rw-dropdown-panel rw-ops-panel" role="region" :aria-label="t('redwood.opsMenuTitle')" @click.stop>
          <div class="rw-ops-head">
            <span>{{ t('redwood.opsMenuTitle') }}</span>
            <small>{{ t('redwood.opsMenuSubtitle') }}</small>
          </div>
          <div class="rw-dropdown-body rw-ops-body">
            <template v-for="group in PLATFORM_OPS_GROUPS" :key="group.id">
              <div class="rw-ops-group">{{ t(group.labelKey) }}</div>
              <button
                v-for="item in group.items"
                :key="item.id"
                type="button"
                class="rw-pick-row"
                :class="{ active: isOpsActive(item) }"
                @click="handlePickOpsItem(item)"
              >
                <span class="rw-pick-left">
                  <i
                    :class="[
                      item.action === 'security-onboarding' ? onboarding.shieldIcon.value : item.icon,
                      'rw-row-ic',
                      item.action === 'security-onboarding' ? `rw-shield-${onboarding.postureTone.value}` : '',
                    ]"
                    aria-hidden="true"
                  />
                  <span class="rw-pick-name">{{ t(item.labelKey) }}</span>
                </span>
                <span
                  v-if="item.action === 'security-onboarding'"
                  class="rw-onboard-pill"
                  :class="`is-${onboarding.postureTone.value}`"
                >
                  {{ onboarding.completedCount.value }}/{{ onboarding.totalSteps }}
                </span>
                <span v-else-if="item.badge" class="rw-ops-badge">{{ item.badge }}</span>
              </button>
            </template>
          </div>
        </div>
      </div>

      <!-- User Profile Dropdown -->
      <el-dropdown trigger="click" placement="bottom-end" @command="handleUserCommand">
        <button
          class="rw-avatar-btn"
          type="button"
          :title="t(user.loadFailed ? 'header.userFailed' : 'header.userMenu')"
          :aria-label="`${userLabel} · ${t('header.userMenu')}`"
        >
          <UserAvatar :name="user.displayName" />
          <span v-if="!props.compactViewport" class="rw-avatar-name">{{ userLabel }}</span>
          <i class="i-mdi-chevron-down rw-chevron" aria-hidden="true" />
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item disabled>
              <span class="rw-account-summary">{{ userLabel }}</span>
            </el-dropdown-item>
            <el-dropdown-item v-if="user.loadFailed" command="retry" :disabled="user.loading">
              <i class="i-mdi-refresh" aria-hidden="true" />{{ t('header.retryUser') }}
            </el-dropdown-item>
            <el-dropdown-item v-if="props.compactViewport" divided command="appearance">
              <i class="i-mdi-palette-outline" aria-hidden="true" />{{ t('chrome.title') }}
            </el-dropdown-item>
            <el-dropdown-item v-if="props.compactViewport" :command="theme === 'dark' ? 'themeLight' : 'themeDark'">
              <i :class="theme === 'dark' ? 'i-mdi-white-balance-sunny' : 'i-mdi-weather-night'" aria-hidden="true" />
              {{ t(theme === 'dark' ? 'header.light' : 'header.dark') }}
            </el-dropdown-item>
            <el-dropdown-item v-if="props.compactViewport" command="toggleLocale" :disabled="localeSyncing">
              <i class="i-mdi-translate" aria-hidden="true" />
              {{ locale === 'zh' ? 'English' : '简体中文' }}
            </el-dropdown-item>
            <el-dropdown-item divided command="securityOnboarding">
              <i
                :class="[onboarding.shieldIcon.value, `rw-shield-${onboarding.postureTone.value}`]"
                aria-hidden="true"
              />
              <span>{{ t('securitySettings.onboarding.navLabel') }}</span>
              <span class="rw-onboard-pill rw-menu-pill" :class="`is-${onboarding.postureTone.value}`">
                {{ onboarding.completedCount.value }}/{{ onboarding.totalSteps }}
              </span>
            </el-dropdown-item>
            <el-dropdown-item command="announcements">
              <i class="i-mdi-bullhorn-outline" aria-hidden="true" />{{ t('redwood.nav.tenantAnnouncements') }}
            </el-dropdown-item>
            <el-dropdown-item command="dataMigration">
              <i class="i-mdi-database-sync-outline" aria-hidden="true" />{{ t('header.dataMigration') }}
            </el-dropdown-item>
            <el-dropdown-item command="auditLogs">
              <i class="i-mdi-shield-check-outline" aria-hidden="true" />{{ t('header.auditLogs') }}
            </el-dropdown-item>
            <el-dropdown-item command="about">
              <i class="i-mdi-information-outline" aria-hidden="true" />
              {{ t(props.compactViewport && headerVersionSnapshot?.needUpdate ? 'headerVersion.updateAvailable' : 'about') }}
            </el-dropdown-item>
            <el-dropdown-item divided command="logout" class="account-logout" :disabled="user.signingOut">
              <i class="i-mdi-logout" aria-hidden="true" />{{ t(user.signingOut ? 'header.signOutBusy' : 'logout') }}
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
  </header>

  <!-- Mobile Row 2: Dedicated full-width Account & Region Switcher Bar -->
  <div v-if="props.compactViewport && !isPlatform" class="rw-mobile-scope-bar">
    <div ref="accountWrap" class="rw-pop-anchor rw-mobile-anchor">
      <button
        type="button"
        class="rw-scope-btn rw-mobile-scope-btn"
        :class="{ 'is-scoped': Boolean(scope.activeAccountId) }"
        :aria-expanded="accountPopOpen"
        :aria-label="t('redwood.accountSwitcherAria')"
        @click.stop="toggleAccountPopover"
      >
        <span class="rw-scope-dot" aria-hidden="true" />
        <span class="rw-scope-label">{{ accountButtonLabel }}</span>
        <i class="i-mdi-chevron-down rw-chevron" aria-hidden="true" />
      </button>

      <div v-if="accountPopOpen" class="rw-dropdown-panel rw-mobile-sheet" role="region" :aria-label="t('redwood.accountSwitcherAria')" @click.stop>
        <div class="rw-dropdown-head">
          <input
            ref="accountSearchEl"
            v-model="accountQuery"
            type="search"
            class="rw-dropdown-search"
            :placeholder="t('redwood.accountSearch')"
            :aria-label="t('redwood.accountSearch')"
          />
        </div>
        <div class="rw-dropdown-body">
          <button type="button" class="rw-pick-row" :class="{ active: !scope.activeAccountId }" @click="handlePickFleet">
            <span class="rw-pick-left">
              <i class="i-mdi-account-group-outline rw-row-ic" aria-hidden="true" />
              <span class="rw-pick-name">{{ t('redwood.allAccounts') }}</span>
            </span>
            <span class="rw-pick-right">
              <span v-if="scope.accountsLoaded">{{ t('redwood.accountCount', { count: scope.accounts.length }) }}</span>
              <i v-if="!scope.activeAccountId" class="i-mdi-check rw-check-ic" aria-hidden="true" />
            </span>
          </button>
          <div class="rw-dropdown-sep" />
          <div v-if="scope.accountsLoading && !scope.accounts.length" class="rw-dropdown-state">{{ t('redwood.accountLoading') }}</div>
          <div v-else-if="scope.accountsError && !scope.accounts.length" class="rw-dropdown-state">
            <span>{{ scope.accountsError || t('redwood.accountLoadFailed') }}</span>
            <button type="button" class="rw-inline-link" @click="handleRetryAccounts">{{ t('redwood.accountRetry') }}</button>
          </div>
          <template v-else-if="pagedAccounts.items.length">
            <button
              v-for="acc in pagedAccounts.items"
              :key="acc.id"
              type="button"
              class="rw-pick-row"
              :class="{ active: scope.activeAccountId === acc.id }"
              @click="handlePickAccount(acc.id)"
            >
              <span class="rw-pick-left">
                <span class="rw-status-dot ok" aria-hidden="true" />
                <span class="rw-pick-name">{{ accountDisplayName(acc) }}</span>
              </span>
              <span class="rw-pick-right">
                <code v-if="acc.region" class="rw-mono-code">{{ acc.region }}</code>
                <i v-if="scope.activeAccountId === acc.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
              </span>
            </button>
          </template>
          <div v-else class="rw-dropdown-state">{{ t('redwood.accountEmpty') }}</div>
        </div>
        <div v-if="pagedAccounts.paginated" class="rw-dropdown-foot">
          <span>{{ t('redwood.accountCount', { count: pagedAccounts.total }) }} · {{ t('redwood.pageInfo', { page: pagedAccounts.page, total: pagedAccounts.totalPages }) }}</span>
          <div class="rw-pager-btns">
            <button type="button" class="rw-pager-btn" :disabled="pagedAccounts.page <= 1" @click="handleAccountPrev">{{ t('redwood.prevPage') }}</button>
            <button type="button" class="rw-pager-btn" :disabled="pagedAccounts.page >= pagedAccounts.totalPages" @click="handleAccountNext">{{ t('redwood.nextPage') }}</button>
          </div>
        </div>
      </div>
    </div>

    <div v-if="showRegionDropdown" ref="regionWrap" class="rw-pop-anchor rw-mobile-anchor">
      <button
        type="button"
        class="rw-scope-btn rw-region-btn rw-mobile-scope-btn"
        :aria-expanded="regionPopOpen"
        :aria-label="t('redwood.regionSwitcherAria')"
        @click.stop="toggleRegionPopover"
      >
        <i class="i-mdi-earth rw-globe-ic" aria-hidden="true" />
        <span class="rw-scope-label rw-mono-label">{{ regionButtonLabel }}</span>
        <i class="i-mdi-chevron-down rw-chevron" aria-hidden="true" />
      </button>

      <div v-if="regionPopOpen" class="rw-dropdown-panel rw-region-panel rw-mobile-sheet" role="region" :aria-label="t('redwood.regionSwitcherAria')" @click.stop>
        <div class="rw-dropdown-head">
          <input
            ref="regionSearchEl"
            v-model="regionQuery"
            type="search"
            class="rw-dropdown-search"
            :placeholder="t('redwood.regionSearch')"
            :aria-label="t('redwood.regionSearch')"
          />
        </div>
        <div class="rw-dropdown-body">
          <template v-if="!regionQuery.trim()">
            <button
              v-if="scope.splitActiveRegions.home"
              type="button"
              class="rw-pick-row"
              :class="{ active: scope.activeRegionId === scope.splitActiveRegions.home.id }"
              @click="handlePickRegion(scope.splitActiveRegions.home.id)"
            >
              <span class="rw-pick-left">
                <span class="rw-home-tag">{{ t('redwood.homeBadge') }}</span>
                <code class="rw-pick-name rw-mono-code">{{ scope.splitActiveRegions.home.region || scope.splitActiveRegions.home.id }}</code>
              </span>
              <span class="rw-pick-right">
                <i v-if="scope.activeRegionId === scope.splitActiveRegions.home.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
              </span>
            </button>
          </template>
          <div v-if="scope.regionsLoadingId === scope.activeAccountId" class="rw-dropdown-state">{{ t('redwood.regionLoading') }}</div>
          <div v-else-if="scope.regionsError" class="rw-dropdown-state">
            <span>{{ scope.regionsError || t('redwood.regionLoadFailed') }}</span>
            <button type="button" class="rw-inline-link" @click="handleRetryRegions">{{ t('redwood.accountRetry') }}</button>
          </div>
          <template v-else-if="scope.splitActiveRegions.extras.length">
            <div v-if="!regionQuery.trim()" class="rw-dropdown-sep" />
            <div class="rw-section-bar">
              <span>{{ t('redwood.extraRegions', { count: filteredExtraRegions.length }) }}</span>
              <span v-if="pagedExtraRegions.paginated">{{ t('redwood.extraRegionPageHint', { size: REDWOOD_PAGE_SIZE }) }}</span>
            </div>
            <template v-if="pagedExtraRegions.items.length">
              <button
                v-for="reg in pagedExtraRegions.items"
                :key="reg.id"
                type="button"
                class="rw-pick-row"
                :class="{ active: scope.activeRegionId === reg.id }"
                @click="handlePickRegion(reg.id)"
              >
                <span class="rw-pick-left">
                  <code class="rw-pick-name rw-mono-code">{{ reg.region || reg.id }}</code>
                </span>
                <span class="rw-pick-right">
                  <i v-if="scope.activeRegionId === reg.id" class="i-mdi-check rw-check-ic" aria-hidden="true" />
                </span>
              </button>
            </template>
            <div v-else class="rw-dropdown-state">{{ t('redwood.extraRegionEmpty') }}</div>
          </template>
          <div v-else class="rw-dropdown-state rw-dropdown-muted-top">{{ t('redwood.homeRegionOnly') }}</div>
        </div>
        <div v-if="pagedExtraRegions.paginated" class="rw-dropdown-foot">
          <span>{{ t('redwood.pageInfo', { page: pagedExtraRegions.page, total: pagedExtraRegions.totalPages }) }}</span>
          <div class="rw-pager-btns">
            <button type="button" class="rw-pager-btn" :disabled="pagedExtraRegions.page <= 1" @click="handleRegionPrev">{{ t('redwood.prevPage') }}</button>
            <button type="button" class="rw-pager-btn" :disabled="pagedExtraRegions.page >= pagedExtraRegions.totalPages" @click="handleRegionNext">{{ t('redwood.nextPage') }}</button>
          </div>
        </div>
      </div>
    </div>
  </div>
  </div>
</template>

<style scoped>
.rw-topbar {
  position: relative;
  z-index: 30;
  height: var(--rw-topbar-h, 48px);
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 12px;
  background: var(--rw-topbar-bg);
  color: var(--rw-topbar-text);
  border-bottom: 1px solid var(--rw-topbar-border);
  flex-shrink: 0;
  user-select: none;
}

.rw-topbar-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
  min-width: 0;
}

.rw-top-icon-btn {
  display: inline-grid;
  place-items: center;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-topbar-text);
  font-size: 18px;
  cursor: pointer;
  flex-shrink: 0;
}
.rw-top-icon-btn:hover {
  background: var(--rw-topbar-hover);
  border-color: var(--rw-topbar-border);
}
.rw-top-icon-btn.is-active {
  background: rgba(106, 195, 224, 0.2);
  border-color: #6ac3e0;
  color: #8fd4eb;
}
.rw-top-icon-btn:focus-visible {
  outline: 2px solid #8fd4eb;
  outline-offset: 2px;
}

.rw-brand-btn {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-topbar-text);
  cursor: pointer;
}
.rw-brand-btn:hover {
  background: var(--rw-topbar-hover);
}
.rw-brand-mark {
  width: 24px;
  height: 24px;
  display: block;
  flex-shrink: 0;
}
.rw-brand-text {
  display: inline-flex;
  align-items: baseline;
  gap: 7px;
  white-space: nowrap;
}
.rw-brand-text strong {
  font-size: 14px;
  font-weight: 700;
  letter-spacing: 0.03em;
  color: var(--rw-topbar-text);
}
.rw-brand-tag {
  font-size: 11px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 3px;
  background: rgba(255, 255, 255, 0.11);
  color: #e6dfd7;
  border: 1px solid rgba(255, 255, 255, 0.14);
}

.rw-topbar-search {
  flex: 1 1 240px;
  max-width: 400px;
  margin: 0 auto;
  min-width: 140px;
}
.rw-topbar-search :deep(.search-field) {
  height: 32px;
  border-radius: 4px;
  background: var(--rw-topbar-surface);
  border: 1px solid var(--rw-topbar-border);
  color: var(--rw-topbar-text);
}
.rw-topbar-search :deep(.search-field:focus-within) {
  border-color: #8fd4eb;
  background: #24211e;
}
.rw-topbar-search :deep(.search-field i),
.rw-topbar-search :deep(.search-field kbd) {
  color: var(--rw-topbar-muted);
}
.rw-topbar-search :deep(.search-field input) {
  color: var(--rw-topbar-text);
  font-size: 13px;
}
.rw-topbar-search :deep(.search-field input::placeholder) {
  color: var(--rw-topbar-muted);
}

.rw-topbar-right {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  margin-left: auto;
}

.rw-top-tools {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}
.rw-top-tools :deep(.icon-btn),
.rw-topbar-right :deep(.icon-btn) {
  width: 32px;
  height: 32px;
  border-radius: 4px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--rw-topbar-text);
}
.rw-top-tools :deep(.icon-btn:hover),
.rw-topbar-right :deep(.icon-btn:hover) {
  background: var(--rw-topbar-hover);
  border-color: var(--rw-topbar-border);
}

.rw-pop-anchor {
  position: relative;
}

.rw-scope-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  height: 32px;
  padding: 0 10px;
  border-radius: 4px;
  border: 1px solid var(--rw-topbar-border);
  background: var(--rw-topbar-surface);
  color: var(--rw-topbar-text);
  font-size: 13px;
  cursor: pointer;
  max-width: 210px;
}
.rw-scope-btn:hover {
  background: var(--rw-topbar-hover);
  border-color: #7c746c;
}
.rw-scope-btn.is-scoped {
  border-color: #6ac3e0;
  background: rgba(106, 195, 224, 0.14);
}
.rw-scope-btn.is-platform {
  opacity: 0.72;
  border-style: dashed;
}
.rw-scope-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #5fd1b5;
  flex-shrink: 0;
}
.rw-scope-btn.is-scoped .rw-scope-dot {
  background: #6ac3e0;
  box-shadow: 0 0 0 2.5px rgba(106, 195, 224, 0.25);
}
.rw-globe-ic {
  font-size: 15px;
  color: #a9d9ea;
  flex-shrink: 0;
}
.rw-scope-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}
.rw-mono-label {
  font-family: var(--mono);
  font-size: 12.5px;
  color: #d6edf5;
}
.rw-chevron {
  font-size: 15px;
  opacity: 0.8;
  flex-shrink: 0;
}

.rw-dropdown-panel {
  position: absolute;
  inset: calc(100% + 7px) 0 auto auto;
  width: min(348px, calc(100vw - 24px));
  background: var(--rw-surface);
  color: var(--rw-text);
  border: 1px solid var(--rw-border-strong);
  border-radius: 6px;
  box-shadow: var(--rw-shadow-pop);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  z-index: 80;
}
.rw-region-panel {
  width: min(320px, calc(100vw - 24px));
}
.rw-ops-panel {
  width: min(300px, calc(100vw - 24px));
}
.rw-dropdown-head {
  padding: 9px 10px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-banner);
}
.rw-dropdown-search {
  width: 100%;
  height: 30px;
  padding: 0 9px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 13px;
}
.rw-dropdown-search:focus {
  outline: 2px solid var(--rw-pine);
  outline-offset: -1px;
  border-color: var(--rw-pine);
}
.rw-dropdown-body {
  max-height: min(420px, 66dvh);
  overflow-y: auto;
  padding: 4px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-pick-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  min-height: 36px;
  padding: 6px 9px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text);
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}
.rw-pick-row:hover {
  background: var(--rw-surface-hover);
}
.rw-pick-row.active {
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  font-weight: 600;
}
.rw-pick-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  flex: 1;
}
.rw-pick-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}
.rw-pick-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pick-row.active .rw-pick-right {
  color: var(--rw-pine);
}
.rw-row-ic {
  font-size: 16px;
  color: var(--rw-text-muted);
  flex-shrink: 0;
}
.rw-pick-row.active .rw-row-ic {
  color: var(--rw-pine);
}
.rw-check-ic {
  font-size: 15px;
  color: var(--rw-pine);
  flex-shrink: 0;
}
.rw-status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}
.rw-status-dot.ok {
  background: var(--rw-ok);
}
.rw-mono-code {
  font-family: var(--mono);
  font-size: 12px;
}
.rw-home-tag {
  font-size: 11px;
  font-weight: 700;
  padding: 0 5px;
  border-radius: 2px;
  background: var(--rw-warn-bg);
  color: var(--rw-warn);
  border: 1px solid color-mix(in srgb, var(--rw-warn) 35%, transparent);
  flex-shrink: 0;
}
.rw-dropdown-sep {
  height: 1px;
  background: var(--rw-divider);
  margin: 4px 6px;
}
.rw-section-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 9px 2px;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--rw-text-muted);
}
.rw-dropdown-state {
  padding: 12px 10px;
  text-align: center;
  font-size: 12.5px;
  color: var(--rw-text-muted);
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
}
.rw-dropdown-muted-top {
  border-top: 1px solid var(--rw-divider);
  margin-top: 4px;
}
.rw-inline-link {
  border: 0;
  background: transparent;
  color: var(--rw-pine);
  font-weight: 600;
  cursor: pointer;
  padding: 0 2px;
}
.rw-inline-link:hover {
  text-decoration: underline;
}
.rw-dropdown-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border-top: 1px solid var(--rw-divider);
  background: var(--rw-banner);
  font-size: 12px;
  color: var(--rw-text-muted);
}
.rw-pager-btns {
  display: inline-flex;
  gap: 4px;
}
.rw-pager-btn {
  min-width: 26px;
  height: 24px;
  padding: 0 7px;
  border: 1px solid var(--rw-border-strong);
  border-radius: 3px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}
.rw-pager-btn:hover:not(:disabled) {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-pager-btn:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.rw-ops-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 10px 12px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-banner);
  font-size: 12.5px;
  font-weight: 700;
}
.rw-ops-head small {
  font-size: 11px;
  font-weight: 500;
  color: var(--rw-text-muted);
}
.rw-ops-group {
  padding: 8px 9px 3px;
  font-size: 11px;
  font-weight: 700;
  color: var(--rw-text-muted);
  letter-spacing: 0.04em;
}
.rw-ops-group:first-child {
  padding-top: 2px;
}
.rw-ops-badge {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}

.rw-avatar-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 32px;
  padding: 0 6px 0 4px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-topbar-text);
  font-size: 13px;
  cursor: pointer;
}
.rw-avatar-btn:hover {
  background: var(--rw-topbar-hover);
  border-color: var(--rw-topbar-border);
}
.rw-avatar-name {
  max-width: 96px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-el-menu-label {
  flex: 1;
  margin-right: 12px;
}
.rw-account-summary {
  font-weight: 600;
}

@media (max-width: 900px) {
  .rw-brand-tag {
    display: none;
  }
  .rw-scope-btn {
    max-width: 150px;
  }
}

.rw-topbar-wrap {
  position: relative;
  z-index: 40;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
}
.rw-mobile-pop-backdrop {
  position: fixed;
  inset: 0;
  z-index: 75;
  border: 0;
  background: rgba(14, 13, 12, 0.42);
  cursor: pointer;
}
.rw-mobile-scope-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  background: var(--rw-topbar-bg);
  border-bottom: 1px solid var(--rw-topbar-border);
}
.rw-mobile-anchor {
  flex: 1 1 0;
  min-width: 0;
}
.rw-mobile-scope-btn {
  width: 100%;
  max-width: none !important;
  justify-content: space-between;
  height: 32px;
  padding: 0 9px;
}
.rw-mobile-scope-btn .rw-scope-label {
  flex: 1;
  text-align: left;
}
.rw-topbar-wrap.is-compact .rw-dropdown-panel,
.rw-mobile-sheet {
  position: fixed;
  inset: calc(var(--rw-topbar-h, 48px) + 6px) 10px auto 10px;
  width: auto;
  max-width: none;
  z-index: 95;
}
.rw-mobile-scope-bar .rw-mobile-sheet {
  top: calc(var(--rw-topbar-h, 48px) + 46px);
}
@media (max-width: 760px) {
  .rw-topbar {
    padding: 0 8px;
    gap: 6px;
  }
  .rw-brand-btn {
    padding: 4px;
    min-width: 0;
  }
  .rw-brand-text {
    min-width: 0;
    overflow: hidden;
  }
  .rw-brand-text strong {
    max-width: 132px;
    overflow: hidden;
    text-overflow: ellipsis;
  }
  .rw-topbar-right {
    gap: 2px;
  }
}
@media (max-width: 380px) {
  .rw-brand-text strong {
    max-width: 96px;
    font-size: 13px;
  }
}
</style>

<style>
.rw-shield-done {
  color: #16a34a !important;
}
.rw-shield-warn {
  color: #d97706 !important;
}
.rw-shield-danger {
  color: #dc2626 !important;
}
.rw-onboard-pill {
  font-family: var(--mono);
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 6px;
  border-radius: 999px;
  line-height: 1.4;
}
.rw-menu-pill {
  margin-left: auto;
  margin-inline-start: 10px;
}
.rw-onboard-pill.is-done {
  background: rgba(22, 163, 74, 0.14);
  color: #15803d;
}
.rw-onboard-pill.is-warn {
  background: rgba(217, 119, 6, 0.15);
  color: #b45309;
}
.rw-onboard-pill.is-danger {
  background: rgba(220, 38, 38, 0.14);
  color: #dc2626;
}
</style>
