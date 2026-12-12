<script setup lang="ts">
import { computed, defineAsyncComponent, nextTick, onBeforeUnmount, onMounted, provide, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter, type RouteLocationNormalized } from 'vue-router'
import { ElMessage } from 'element-plus'
import { LAYOUT_HEADER_BACK_KEY } from '@/utils/headerBack'
import { pagesWithOwnLayout } from '@/nav/pageLayout'
import { useShellStore } from '@/stores/shell'
import { useUserStore } from '@/stores/user'
import { refreshHeaderVersionOnEntry } from '@/api/headerVersion'
import { loadSiteBrand } from '@/composables/useSiteBrand'
import { mobileRecordPageLocation } from '@/composables/useMobileRecords'
import {
  dismissNavigationProblem,
  navigateWithFeedback,
  navigationErrorDetail,
  navigationLoading,
  navigationLoadingVisible,
  navigationPending,
  navigationProblem,
  navigationTargetPath,
} from '@/utils/navigation'
import PageLoading from '@/components/PageLoading.vue'
import PageErrorNotice from '@/components/PageErrorNotice.vue'
import ThemeDrawer from '@/components/ThemeDrawer.vue'
import SecurityOnboardingModal from '@/components/SecurityOnboardingModal.vue'
import { openSecurityOnboardingModal } from '@/composables/useSecurityOnboarding'
import RedwoodTopbar from './components/RedwoodTopbar.vue'
import RedwoodSidebar from './components/RedwoodSidebar.vue'
import RedwoodTenantTabsBar from './components/RedwoodTenantTabsBar.vue'
import RedwoodMegaMenu from './components/RedwoodMegaMenu.vue'
import { useRedwoodScopeStore } from './stores/useRedwoodScope'
import {
  TENANT_SCOPED_PATHS,
  buildScopedLocation,
  isPlatformPath,
  isRedwoodInstancePath,
  isRedwoodTenantPath,
  isTenantTabPath,
  type RedwoodNavItem,
} from './nav/redwoodNav'

const RedwoodTenantsView = defineAsyncComponent(() => import('./views/RedwoodTenantsView.vue'))
const RedwoodInstancesView = defineAsyncComponent(() => import('./views/RedwoodInstancesView.vue'))
const RedwoodBootListView = defineAsyncComponent(() => import('./views/RedwoodBootListView.vue'))
const RedwoodTenantRegionsView = defineAsyncComponent(() => import('./views/RedwoodTenantRegionsView.vue'))
const RedwoodStorageView = defineAsyncComponent(() => import('./views/RedwoodStorageView.vue'))
const RedwoodEmailView = defineAsyncComponent(() => import('./views/RedwoodEmailView.vue'))
const RedwoodAiModelsView = defineAsyncComponent(() => import('./views/RedwoodAiModelsView.vue'))
const RedwoodTrafficView = defineAsyncComponent(() => import('./views/RedwoodTrafficView.vue'))

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const shell = useShellStore()
const user = useUserStore()
const scope = useRedwoodScopeStore()

if (shell.cloudType !== 1) shell.setCloud(1)

const siteBrandRequest = new AbortController()
const topbarRef = ref<InstanceType<typeof RedwoodTopbar> | null>(null)
const stageBackHost = ref<HTMLElement | null>(null)
const contentRef = ref<HTMLElement | null>(null)
const megaOpen = ref(false)
const themeDrawerOpen = ref(false)
const mobileNavOpen = ref(false)

const compactMedia = window.matchMedia('(max-width: 760px)')
const compactViewport = ref(compactMedia.matches)

const headerBackSlot = computed(() => stageBackHost.value)
provide(LAYOUT_HEADER_BACK_KEY, headerBackSlot)

const currentPath = computed(() =>
  typeof route.meta.canonicalPath === 'string' ? route.meta.canonicalPath : route.path,
)
const showTenantTabs = computed(() => Boolean(scope.activeAccountId) && isTenantTabPath(currentPath.value))
const wrapWorkspace = computed(() => !!route.meta.mobileTenantTool || !pagesWithOwnLayout.has(currentPath.value))
const currentPageTitle = computed(() => {
  if (currentPath.value === '/tenants/addSpeed') {
    if (route.query.downgradeTenantId !== undefined) return t('tenantImport.downgradeTitle')
    if (typeof route.query.managedTenantId === 'string' && route.query.managedTenantId) {
      return t('tenantImport.permissionsTitle')
    }
  }
  const titleKey = typeof route.meta.titleKey === 'string' ? route.meta.titleKey : ''
  if (titleKey) return t(titleKey)
  if (currentPath.value === '/boot/dashboard') return t('redwood.nav.fleetMonitor')
  if (currentPath.value === '/tenants/list') return t('redwood.nav.fleetTenants')
  if (currentPath.value === '/oci/list') return t('redwood.nav.fleetInstances')
  if (currentPath.value === '/boot/fullBootList' || currentPath.value === '/tenants/bootList') return t('redwood.nav.fleetBoot')
  if (currentPath.value === '/resource/list') return t('redwood.nav.fleetRegions')
  if (currentPath.value === '/redwood/billing/invoices') return t('redwood.nav.tenantInvoices')
  if (currentPath.value === '/redwood/billing/credits') return t('redwood.nav.tenantCredits')
  if (currentPath.value === '/redwood/network') return t('redwood.nav.tenantNetwork')
  if (currentPath.value === '/redwood/nlb') return t('redwood.nav.networkLoadBalancer')
  if (currentPath.value === '/redwood/block-storage') return t('redwood.nav.blockStorage')
  if (currentPath.value === '/redwood/container-registry') return t('redwood.nav.containerRegistry')
  if (currentPath.value === '/redwood/monitoring') return t('redwood.nav.cloudMonitoring')
  if (currentPath.value === '/redwood/announcements') return t('redwood.nav.tenantAnnouncements')
  if (currentPath.value === '/oci/storage/page') return t('redwood.nav.storageBuckets')
  if (currentPath.value === '/email/management') return t('redwood.nav.emailService')
  if (currentPath.value === '/system/ai/models') return t('redwood.nav.aiModels')
  if (currentPath.value === '/delayTest') return t('redwood.nav.delayTest')
  if (isRedwoodInstancePath(currentPath.value)) {
    const tab = typeof route.query.tab === 'string' ? route.query.tab : 'overview'
    if (tab === 'network') return t('redwood.instanceDetail.tabNetwork')
    if (tab === 'storage') return t('redwood.instanceDetail.tabStorage')
    if (tab === 'monitoring') return '监控与云代理'
    if (tab === 'runCommand') return t('redwood.instanceDetail.tabRunCommand')
    if (tab === 'tools') return t('redwood.instanceDetail.tabTools')
    return t('redwood.instanceDetail.tabOverview')
  }
  return typeof route.meta.title === 'string' ? route.meta.title : ''
})

function routeComponentKey(currentRoute: RouteLocationNormalized): string {
  if (isRedwoodInstancePath(currentRoute.path) || isRedwoodTenantPath(currentRoute.path)) {
    return currentRoute.path
  }
  if (compactViewport.value) return router.resolve(mobileRecordPageLocation(currentRoute)).fullPath
  return currentRoute.fullPath
}

function handleUnifiedBack() {
  const delegated = stageBackHost.value?.querySelector<HTMLButtonElement>('.page-back-button:not(:disabled)')
  if (delegated) {
    delegated.click()
    return
  }
  const historyBack = typeof window.history.state?.back === 'string' ? window.history.state.back : ''
  if (historyBack && historyBack !== route.fullPath) {
    router.back()
    return
  }
  if (isRedwoodInstancePath(currentPath.value)) {
    const tid = typeof route.query.tenantId === 'string' ? route.query.tenantId : scope.effectiveTenantId
    void router.push(tid ? { path: '/oci/list', query: { tenantId: tid, cloudType: '1' } } : { path: '/oci/list' })
    return
  }
  if (isRedwoodTenantPath(currentPath.value)) {
    void router.push('/tenants/list')
    return
  }
  if (scope.activeAccountId && scope.effectiveTenantId) {
    void router.push(tenantDetailLocation(scope.effectiveTenantId, 'info'))
    return
  }
  if (isTenantTabPath(currentPath.value)) {
    void router.push('/tenants/list')
    return
  }
  if (currentPath.value !== '/boot/dashboard') {
    void router.push('/boot/dashboard')
    return
  }
  void router.push('/tenants/list')
}

function tenantDetailLocation(tenantId: string, tab: 'info' | 'manage' = 'info') {
  return {
    path: `/redwood/tenant/${encodeURIComponent(tenantId)}`,
    query: { tab },
  }
}

function updateViewport(event: MediaQueryListEvent) {
  compactViewport.value = event.matches
  mobileNavOpen.value = false
}

function handleToggleMobileNav() {
  mobileNavOpen.value = !mobileNavOpen.value
  if (mobileNavOpen.value) topbarRef.value?.closeMessages()
}

function handleToggleRail() {
  if (compactViewport.value) mobileNavOpen.value = false
  else shell.toggleCollapsed()
}

function handleOpenMega() {
  megaOpen.value = true
}

function handleCloseMega() {
  megaOpen.value = false
}

function handleOpenThemeDrawer() {
  themeDrawerOpen.value = true
}

function handleGoHome() {
  mobileNavOpen.value = false
  if (scope.activeAccountId) {
    void navigateWithFeedback(
      router,
      router.resolve(tenantDetailLocation(scope.effectiveTenantId, 'info')).fullPath,
    )
  } else {
    void navigateWithFeedback(router, '/boot/dashboard')
  }
}

function handleBackToConsole() {
  mobileNavOpen.value = false
  if (scope.activeAccountId) {
    void navigateWithFeedback(
      router,
      router.resolve(tenantDetailLocation(scope.effectiveTenantId, 'info')).fullPath,
    )
  } else {
    void navigateWithFeedback(router, '/tenants/list')
  }
}

function handleSelectFleet() {
  mobileNavOpen.value = false
  scope.selectFleet()

  if (
    currentPath.value === '/oci/list' ||
    currentPath.value === '/boot/fullBootList' ||
    currentPath.value === '/tenants/bootList' ||
    currentPath.value === '/oci/storage/page' ||
    currentPath.value === '/email/management' ||
    currentPath.value === '/system/ai/models'
  ) {
    const nextQuery = { ...route.query }
    delete nextQuery.tenantId
    delete nextQuery.page
    void router.push({ path: currentPath.value, query: nextQuery })
    return
  }
  if (isRedwoodInstancePath(currentPath.value)) {
    void router.push({ path: '/oci/list' })
    return
  }
  if (isTenantTabPath(currentPath.value)) {
    void router.push({ path: '/tenants/list' })
  }
}

function handleSelectAccount(accountId: string, regionId: string | null) {
  mobileNavOpen.value = false
  scope.selectAccount(accountId, regionId)

  const targetTenantId = scope.effectiveTenantId
  if (isRedwoodTenantPath(currentPath.value)) {
    const tab = route.query.tab === 'manage' ? 'manage' : 'info'
    void router.push(tenantDetailLocation(targetTenantId, tab))
    return
  }
  if (isRedwoodInstancePath(currentPath.value)) {
    void router.push({
      path: '/oci/list',
      query: { tenantId: targetTenantId, cloudType: '1' },
    })
    return
  }
  if (TENANT_SCOPED_PATHS.has(currentPath.value)) {
    const nextQuery: Record<string, any> = { ...route.query, tenantId: targetTenantId, cloudType: '1' }
    delete nextQuery.page
    void router.push({
      path: currentPath.value,
      query: nextQuery,
    })
    return
  }
  if (isPlatformPath(currentPath.value) || currentPath.value === '/tenants/list' || currentPath.value === '/boot/dashboard' || currentPath.value === '/resource/list') {
    void router.push(tenantDetailLocation(targetTenantId, 'info'))
  }
}

function handleSelectRegion(regionId: string | null) {
  mobileNavOpen.value = false
  scope.selectRegion(regionId)
  const targetTenantId = scope.effectiveTenantId
  if (!targetTenantId) return
  if (isRedwoodTenantPath(currentPath.value)) {
    const tab = route.query.tab === 'manage' ? 'manage' : 'info'
    void router.push(tenantDetailLocation(targetTenantId, tab))
    return
  }
  if (isRedwoodInstancePath(currentPath.value)) {
    void router.push({
      path: '/oci/list',
      query: { tenantId: targetTenantId, cloudType: '1' },
    })
    return
  }
  if (TENANT_SCOPED_PATHS.has(currentPath.value)) {
    const nextQuery: Record<string, any> = { ...route.query, tenantId: targetTenantId, cloudType: '1' }
    delete nextQuery.page
    void router.push({
      path: currentPath.value,
      query: nextQuery,
    })
    return
  }
  if (currentPath.value === '/tenants/list' || currentPath.value === '/boot/dashboard' || currentPath.value === '/resource/list') {
    void router.push(tenantDetailLocation(targetTenantId, 'info'))
  }
}

function handleNavigateItem(item: RedwoodNavItem) {
  mobileNavOpen.value = false
  if (item.action === 'security-onboarding') {
    openSecurityOnboardingModal()
    return
  }
  if (item.requiresTenant && !scope.effectiveTenantId) {
    const first = scope.accounts[0]
    if (first) {
      scope.selectAccount(first.id, first.id)
    } else {
      ElMessage.warning(t('redwood.scopeNeedAccount'))
      void navigateWithFeedback(router, '/tenants/list')
      return
    }
  }
  const location = buildScopedLocation(item, scope.effectiveTenantId)
  void navigateWithFeedback(router, router.resolve(location).fullPath)
}

const mobileBottomTabs = computed<RedwoodNavItem[]>(() => {
  if (scope.activeAccountId) {
    return [
      { id: 'mb-info', href: '/redwood/tenant', tabParam: 'info', labelKey: 'redwood.tenantDetail.tabInfo', icon: 'i-mdi-domain', scopedTenantQuery: true, requiresTenant: true },
      { id: 'mb-inst', href: '/oci/list', labelKey: 'redwood.nav.fleetInstances', icon: 'i-mdi-server', scopedTenantQuery: true },
      { id: 'mb-net', href: '/redwood/network', labelKey: 'redwood.nav.tenantNetwork', icon: 'i-mdi-lan', scopedTenantQuery: true, requiresTenant: true },
      { id: 'mb-boot', href: '/boot/fullBootList', labelKey: 'redwood.nav.fleetBoot', icon: 'i-mdi-play-circle-outline', scopedTenantQuery: true },
      { id: 'mb-sto', href: '/oci/storage/page', labelKey: 'redwood.nav.storageBuckets', icon: 'i-mdi-database-outline', scopedTenantQuery: true },
    ]
  }
  return [
    { id: 'mb-mon', href: '/boot/dashboard', labelKey: 'redwood.nav.fleetMonitor', icon: 'i-mdi-view-dashboard-outline' },
    { id: 'mb-ten', href: '/tenants/list', labelKey: 'redwood.nav.fleetTenants', icon: 'i-mdi-account-group-outline' },
    { id: 'mb-inst', href: '/oci/list', labelKey: 'redwood.nav.fleetInstances', icon: 'i-mdi-server' },
    { id: 'mb-boot', href: '/boot/fullBootList', labelKey: 'redwood.nav.fleetBoot', icon: 'i-mdi-play-circle-outline' },
    { id: 'mb-reg', href: '/resource/list', labelKey: 'redwood.nav.fleetRegions', icon: 'i-mdi-earth' },
  ]
})

function isMobileTabActive(item: RedwoodNavItem): boolean {
  if (item.href === '/redwood/tenant') return isRedwoodTenantPath(currentPath.value)
  if (item.href === '/boot/fullBootList') {
    return currentPath.value === '/boot/fullBootList' || currentPath.value === '/tenants/bootList'
  }
  if (item.href === '/oci/list') {
    return currentPath.value === '/oci/list' || isRedwoodInstancePath(currentPath.value)
  }
  return currentPath.value === item.href
}

function handleRetryNavigation() {
  const href = navigationProblem.value?.href
  if (href) void navigateWithFeedback(router, href)
}

function closeMobileNav() {
  mobileNavOpen.value = false
}

watch(
  () => route.query.tenantId || route.query.downgradeTenantId || route.query.managedTenantId,
  tenantId => {
    if (typeof tenantId === 'string' && tenantId) {
      void scope.syncFromRouteTenantId(tenantId)
    }
  },
  { immediate: true },
)

watch(
  () => (isRedwoodTenantPath(currentPath.value) ? route.params.id : null),
  id => {
    if (typeof id === 'string' && id) {
      void scope.syncFromRouteTenantId(id)
    }
  },
  { immediate: true },
)

watch(
  () => route.path,
  async () => {
    mobileNavOpen.value = false
    await nextTick()
    contentRef.value?.scrollTo({ top: 0, left: 0 })
  },
)

onMounted(() => {
  void refreshHeaderVersionOnEntry()
  void loadSiteBrand(siteBrandRequest.signal)
  void scope.loadAccounts()
  compactMedia.addEventListener('change', updateViewport)
})

onBeforeUnmount(() => {
  siteBrandRequest.abort()
  scope.dispose()
  compactMedia.removeEventListener('change', updateViewport)
})
</script>

<template>
  <div class="rw-shell">
    <RedwoodTopbar
      ref="topbarRef"
      :compact-viewport="compactViewport"
      :mega-open="megaOpen"
      :mobile-nav-open="mobileNavOpen"
      @open-mega="handleOpenMega"
      @toggle-mobile-nav="handleToggleMobileNav"
      @open-theme-drawer="handleOpenThemeDrawer"
      @select-fleet="handleSelectFleet"
      @select-account="handleSelectAccount"
      @select-region="handleSelectRegion"
      @navigate-item="handleNavigateItem"
      @go-home="handleGoHome"
    />

    <div class="rw-body">
      <button
        v-if="compactViewport && mobileNavOpen"
        type="button"
        class="rw-mobile-shade"
        tabindex="-1"
        :aria-label="t('header.collapseNav')"
        @click="closeMobileNav"
      />

      <RedwoodSidebar
        :collapsed="shell.collapsed"
        :compact-viewport="compactViewport"
        :mobile-open="mobileNavOpen"
        @toggle-collapse="handleToggleRail"
        @select-fleet="handleSelectFleet"
        @back-console="handleBackToConsole"
        @navigate-item="handleNavigateItem"
      />

      <main class="rw-stage" :aria-busy="navigationPending || undefined">
        <div class="rw-stage-subbar" :class="{ 'has-tabs': showTenantTabs }">
          <button
            type="button"
            class="rw-unified-back"
            :title="t('pageBack')"
            @click="handleUnifiedBack"
          >
            <i class="i-mdi-arrow-left" aria-hidden="true" />
            <span>{{ t('pageBack') }}</span>
          </button>
          <span class="rw-subbar-sep" aria-hidden="true" />
          <RedwoodTenantTabsBar v-if="showTenantTabs" @navigate-item="handleNavigateItem" />
          <div v-else class="rw-subbar-crumb">
            <span class="rw-subbar-title">{{ currentPageTitle }}</span>
          </div>
          <div ref="stageBackHost" class="rw-stage-back-host" aria-hidden="true" />
        </div>

        <div class="rw-content-stage">
          <section
            ref="contentRef"
            class="rw-content"
            :class="{ 'content-with-workspace': wrapWorkspace }"
            :inert="(navigationLoading && route.path !== navigationTargetPath) || undefined"
          >
            <RedwoodTenantsView v-if="currentPath === '/tenants/list' && !compactViewport" />
            <RedwoodInstancesView v-else-if="currentPath === '/oci/list' && !compactViewport" />
            <RedwoodBootListView v-else-if="(currentPath === '/boot/fullBootList' || currentPath === '/tenants/bootList') && !compactViewport" />
            <RedwoodTenantRegionsView v-else-if="currentPath === '/tenants/regionList' && !compactViewport" />
            <RedwoodStorageView v-else-if="currentPath === '/oci/storage/page'" />
            <RedwoodEmailView v-else-if="currentPath === '/email/management'" />
            <RedwoodAiModelsView v-else-if="currentPath === '/system/ai/models'" />
            <RedwoodTrafficView v-else-if="currentPath === '/monitor/homePage'" />
            <RouterView v-else v-slot="{ Component, route: currentRoute }">
              <div v-if="wrapWorkspace" :key="routeComponentKey(currentRoute)" class="route-workspace">
                <component :is="Component" />
              </div>
              <component :is="Component" v-else :key="routeComponentKey(currentRoute)" />
            </RouterView>
          </section>

          <PageLoading :visible="navigationLoadingVisible" />
          <PageErrorNotice v-if="navigationProblem" :title="t('pageLoading.failed')">
            <p>{{ navigationErrorDetail || t('pageLoading.failed') }}</p>
            <button type="button" @click="handleRetryNavigation">{{ t('pageLoading.retry') }}</button>
            <button type="button" @click="dismissNavigationProblem">{{ t('pageError.close') }}</button>
          </PageErrorNotice>
        </div>
      </main>
    </div>

    <!-- Mobile Bottom Navigation Bar -->
    <nav v-if="compactViewport" class="rw-mobile-bottom-nav" :aria-label="t('header.navigation')">
      <button
        v-for="item in mobileBottomTabs"
        :key="item.id"
        type="button"
        class="rw-mb-tab"
        :class="{ active: isMobileTabActive(item) }"
        :aria-current="isMobileTabActive(item) ? 'page' : undefined"
        @click="handleNavigateItem(item)"
      >
        <i :class="item.icon" aria-hidden="true" />
        <span>{{ t(item.labelKey) }}</span>
      </button>
    </nav>

    <RedwoodMegaMenu
      :open="megaOpen"
      @close="handleCloseMega"
      @navigate-item="handleNavigateItem"
    />
    <SecurityOnboardingModal :username="user.username" :ready="!user.loading && !user.loadFailed && !user.signingOut" />
    <ThemeDrawer v-model="themeDrawerOpen" />
  </div>
</template>

<style scoped>
.rw-shell {
  display: flex;
  flex-direction: column;
  height: 100dvh;
  width: 100%;
  background: var(--rw-canvas);
  color: var(--rw-text);
  overflow: hidden;
}

.rw-body {
  flex: 1;
  display: flex;
  min-height: 0;
  overflow: hidden;
  position: relative;
}

.rw-mobile-shade {
  position: fixed;
  inset: 0;
  z-index: 85;
  border: 0;
  background: rgba(14, 13, 12, 0.45);
  cursor: pointer;
}

.rw-stage {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
  background: var(--rw-canvas);
}

.rw-stage-subbar {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  gap: 8px;
  min-height: 40px;
  padding: 0 18px 0 14px;
  background: var(--rw-surface);
  border-bottom: 1px solid var(--rw-border);
  flex-shrink: 0;
}
.rw-unified-back {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 9px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-pine);
  font-size: 13px;
  font-weight: 600;
  white-space: nowrap;
  flex-shrink: 0;
  cursor: pointer;
}
.rw-unified-back:hover {
  background: var(--rw-pine-bg);
  border-color: var(--rw-pine-border);
}
.rw-unified-back:focus-visible {
  outline: 2px solid var(--rw-pine);
  outline-offset: -1px;
}
.rw-unified-back > i {
  font-size: 16px;
}
.rw-subbar-sep {
  width: 1px;
  height: 18px;
  background: var(--rw-divider);
  flex-shrink: 0;
}
.rw-subbar-crumb {
  display: flex;
  align-items: center;
  min-width: 0;
  flex: 1;
}
.rw-subbar-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--rw-text-2);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.rw-stage-subbar.has-tabs :deep(.rw-tenant-tabs-bar) {
  border-bottom: 0;
  flex: 1;
  min-width: 0;
}
.rw-stage-back-host {
  display: none !important;
}

.rw-content-stage {
  position: relative;
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.rw-content {
  flex: 1;
  min-height: 0;
  overflow: auto;
  padding: 18px 22px 24px;
  display: flex;
  flex-direction: column;
}

.rw-content.content-with-workspace {
  padding: 18px 22px 24px;
}

.route-workspace {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.rw-mobile-bottom-nav {
  flex-shrink: 0;
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  background: var(--rw-surface);
  border-top: 1px solid var(--rw-border);
  padding: 4px 4px calc(4px + env(safe-area-inset-bottom, 0px));
  z-index: 35;
}
.rw-mb-tab {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 2px;
  min-height: 46px;
  padding: 4px 2px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text-muted);
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
  min-width: 0;
}
.rw-mb-tab > i {
  font-size: 19px;
}
.rw-mb-tab > span {
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-mb-tab.active {
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}

@media (max-width: 760px) {
  .rw-stage-subbar {
    min-height: 38px;
    padding: 0 8px;
    gap: 6px;
  }
  .rw-unified-back {
    padding: 0 6px;
    font-size: 12.5px;
  }
  .rw-content,
  .rw-content.content-with-workspace {
    padding: 10px 10px 16px;
  }
}
@media (max-width: 420px) {
  .rw-unified-back > span {
    display: none;
  }
}
</style>
