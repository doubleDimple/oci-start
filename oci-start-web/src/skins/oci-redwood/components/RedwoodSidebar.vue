<script setup lang="ts">
import { computed } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { useSecurityOnboarding } from '@/composables/useSecurityOnboarding'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'
import {
  FLEET_NAV_ITEMS,
  PLATFORM_OPS_GROUPS,
  SINGLE_ACCOUNT_GROUPS,
  buildScopedLocation,
  isPlatformPath,
  isRedwoodInstancePath,
  isRedwoodTenantPath,
  type RedwoodNavItem,
} from '../nav/redwoodNav'

const props = defineProps<{
  collapsed: boolean
  compactViewport: boolean
  mobileOpen: boolean
}>()

const emit = defineEmits<{
  (e: 'toggle-collapse'): void
  (e: 'select-fleet'): void
  (e: 'back-console'): void
  (e: 'navigate-item', item: RedwoodNavItem): void
}>()

const { t } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()
const onboarding = useSecurityOnboarding()

const currentPath = computed(() =>
  typeof route.meta.canonicalPath === 'string' ? route.meta.canonicalPath : route.path,
)
const isPlatform = computed(() => isPlatformPath(currentPath.value))
const isCollapsed = computed(() => !props.compactViewport && props.collapsed)

const activeRegionCode = computed(() => {
  if (!scope.activeAccountId) return ''
  if (scope.activeRegion?.region) return scope.activeRegion.region
  if (scope.activeAccount?.region) return scope.activeAccount.region
  return `${Math.max(1, scope.activeAccountRegions.length)}`
})

function itemHref(item: RedwoodNavItem): string {
  if (item.action) return '#'
  return router.resolve(buildScopedLocation(item, scope.effectiveTenantId)).href
}

const activeTenantTab = computed(() => (route.query.tab === 'manage' ? 'manage' : 'info'))

function isItemActive(item: RedwoodNavItem): boolean {
  if (item.href === '/redwood/tenant') {
    return isRedwoodTenantPath(currentPath.value) && activeTenantTab.value === (item.tabParam || 'info')
  }
  if (currentPath.value === item.href) return true
  if (
    item.href === '/oci/list'
    && (
      isRedwoodInstancePath(currentPath.value)
      || ['/oci/terminal', '/oci/vnic/manage', '/oci/metricsPage'].includes(currentPath.value)
    )
  ) {
    return item.id === 'sa-instances' || item.id === 'fleet-instances'
  }
  return false
}

function handleClickItem(item: RedwoodNavItem, event: MouseEvent) {
  if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey || event.button !== 0) return
  event.preventDefault()
  emit('navigate-item', item)
}
</script>

<template>
  <aside
    class="rw-rail"
    :class="{ collapsed: isCollapsed, 'is-mobile': props.compactViewport, 'mobile-open': props.mobileOpen }"
    :aria-label="t('redwood.railTitle')"
  >
    <div class="rw-rail-head">
      <span v-if="!isCollapsed" class="rw-rail-title">{{ t('redwood.railTitle') }}</span>
      <button
        type="button"
        class="rw-rail-toggle"
        :title="t(props.compactViewport ? 'header.collapseNav' : isCollapsed ? 'redwood.railExpand' : 'redwood.railCollapse')"
        :aria-label="t(props.compactViewport ? 'header.collapseNav' : isCollapsed ? 'redwood.railExpand' : 'redwood.railCollapse')"
        @click="emit('toggle-collapse')"
      >
        <i :class="props.compactViewport ? 'i-mdi-close' : isCollapsed ? 'i-mdi-chevron-right' : 'i-mdi-chevron-left'" aria-hidden="true" />
      </button>
    </div>

    <nav class="rw-rail-body" :aria-label="t('header.navigation')">
      <!-- Platform Ops Mode -->
      <template v-if="isPlatform">
        <button
          type="button"
          class="rw-back-btn"
          :title="t('redwood.backToConsole')"
          @click="emit('back-console')"
        >
          <span class="rw-back-ic" aria-hidden="true">
            <i class="i-mdi-arrow-left" />
          </span>
          <span v-if="!isCollapsed" class="rw-back-text">{{ t('redwood.backToConsole') }}</span>
        </button>
        <div v-if="!isCollapsed" class="rw-rail-divider" />

        <template v-for="(group, gIdx) in PLATFORM_OPS_GROUPS" :key="group.id">
          <div v-if="gIdx > 0" class="rw-rail-divider" />
          <div v-if="!isCollapsed" class="rw-group-label">{{ t(group.labelKey) }}</div>
          <a
            v-for="item in group.items"
            :key="item.id"
            :href="itemHref(item)"
            class="rw-nav-item"
            :class="{ active: isItemActive(item) }"
            :title="t(item.labelKey)"
            :aria-current="isItemActive(item) ? 'page' : undefined"
            @click="handleClickItem(item, $event)"
          >
            <i
              :class="[
                item.action === 'security-onboarding' ? onboarding.shieldIcon.value : item.icon,
                'rw-nav-ic',
                item.action === 'security-onboarding' ? `rw-shield-${onboarding.postureTone.value}` : '',
              ]"
              aria-hidden="true"
            />
            <span v-if="!isCollapsed" class="rw-nav-label">{{ t(item.labelKey) }}</span>
            <span
              v-if="!isCollapsed && item.action === 'security-onboarding'"
              class="rw-onboard-pill"
              :class="`is-${onboarding.postureTone.value}`"
            >
              {{ onboarding.completedCount.value }}/{{ onboarding.totalSteps }}
            </span>
            <span v-else-if="!isCollapsed && item.badge" class="rw-nav-badge">{{ item.badge }}</span>
          </a>
        </template>
      </template>

      <!-- Mode 2: Single-Account Pure Official OCI Console Navigation -->
      <template v-else-if="scope.activeAccountId">
        <div v-if="!isCollapsed" class="rw-acc-strip">
          <div class="rw-acc-strip-top">
            <span class="rw-acc-name" :title="accountDisplayName(scope.activeAccount)">
              {{ accountDisplayName(scope.activeAccount) }}
            </span>
            <span v-if="activeRegionCode" class="rw-region-pill">{{ activeRegionCode }}</span>
          </div>
          <button type="button" class="rw-acc-back-link" @click="emit('select-fleet')">
            <i class="i-mdi-arrow-left" aria-hidden="true" />
            <span>{{ t('redwood.backToFleet') }}</span>
          </button>
        </div>
        <button
          v-else
          type="button"
          class="rw-back-btn"
          :title="t('redwood.backToFleet')"
          :aria-label="t('redwood.backToFleet')"
          @click="emit('select-fleet')"
        >
          <span class="rw-back-ic" aria-hidden="true">
            <i class="i-mdi-arrow-left" />
          </span>
        </button>

        <template v-for="(group, gIdx) in SINGLE_ACCOUNT_GROUPS" :key="group.id">
          <div v-if="gIdx > 0" class="rw-rail-divider" />
          <div v-if="!isCollapsed" class="rw-group-label">{{ t(group.labelKey) }}</div>
          <a
            v-for="item in group.items"
            :key="item.id"
            :href="itemHref(item)"
            class="rw-nav-item"
            :class="{ active: isItemActive(item) }"
            :title="t(item.labelKey)"
            :aria-current="isItemActive(item) ? 'page' : undefined"
            @click="handleClickItem(item, $event)"
          >
            <i :class="item.icon" class="rw-nav-ic" aria-hidden="true" />
            <span v-if="!isCollapsed" class="rw-nav-label">{{ t(item.labelKey) }}</span>
          </a>
        </template>
      </template>

      <!-- Mode 1: Multi-Account Fleet Control Plane -->
      <template v-else>
        <div v-if="!isCollapsed" class="rw-group-label rw-group-with-pill">
          <span>{{ t('redwood.fleetGroup') }}</span>
          <span class="rw-context-pill">{{ t('redwood.fleetBadge') }}</span>
        </div>

        <a
          v-for="item in FLEET_NAV_ITEMS"
          :key="item.id"
          :href="itemHref(item)"
          class="rw-nav-item"
          :class="{ active: isItemActive(item) }"
          :title="t(item.labelKey)"
          :aria-current="isItemActive(item) ? 'page' : undefined"
          @click="handleClickItem(item, $event)"
        >
          <i :class="item.icon" class="rw-nav-ic" aria-hidden="true" />
          <span v-if="!isCollapsed" class="rw-nav-label">{{ t(item.labelKey) }}</span>
          <span v-if="!isCollapsed && item.id === 'fleet-tenants' && scope.accountsLoaded" class="rw-count-pill">
            {{ scope.accounts.length }}
          </span>
        </a>

        <div v-if="!isCollapsed" class="rw-fleet-hint">
          {{ t('redwood.fleetHint') }}
        </div>
      </template>
    </nav>
  </aside>
</template>

<style scoped>
.rw-rail {
  width: var(--rw-rail-w, 232px);
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  background: var(--rw-surface);
  border-right: 1px solid var(--rw-border);
  transition: width 180ms ease;
  overflow: hidden;
}
.rw-rail.collapsed {
  width: 52px;
}
.rw-rail.is-mobile {
  position: fixed;
  inset: 0 auto 0 0;
  z-index: 90;
  width: min(286px, 84vw);
  padding-bottom: env(safe-area-inset-bottom, 0px);
  transform: translateX(-100%);
  transition: transform 200ms ease;
  box-shadow: var(--rw-shadow-pop);
}
.rw-rail.is-mobile.mobile-open {
  transform: translateX(0);
}

.rw-rail-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px 8px 14px;
  min-height: 40px;
  border-bottom: 1px solid var(--rw-divider);
  background: var(--rw-banner);
}
.rw-rail.collapsed .rw-rail-head {
  padding: 8px;
  justify-content: center;
}
.rw-rail-title {
  font-size: 11.5px;
  font-weight: 700;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--rw-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.rw-rail-toggle {
  width: 26px;
  height: 26px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text-2);
  display: grid;
  place-items: center;
  font-size: 17px;
  cursor: pointer;
}
.rw-rail-toggle:hover {
  background: var(--rw-surface-hover);
  border-color: var(--rw-border);
}

.rw-rail-body {
  flex: 1;
  overflow-y: auto;
  overflow-x: hidden;
  padding: 8px 7px 12px;
  display: flex;
  flex-direction: column;
  gap: 2px;
}
.rw-rail.collapsed .rw-rail-body {
  padding: 8px 6px;
  align-items: center;
}

.rw-group-label {
  padding: 9px 10px 4px;
  font-size: 11px;
  font-weight: 700;
  color: var(--rw-text-muted);
  letter-spacing: 0.04em;
  white-space: nowrap;
}
.rw-group-with-pill {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding-top: 2px;
}
.rw-context-pill,
.rw-region-pill {
  font-size: 10.5px;
  font-weight: 600;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  white-space: nowrap;
}
.rw-region-pill {
  font-family: var(--mono);
  max-width: 104px;
  overflow: hidden;
  text-overflow: ellipsis;
}

.rw-acc-strip {
  margin: 0 3px 6px;
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-border);
  display: flex;
  flex-direction: column;
  gap: 5px;
}
.rw-acc-strip-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}
.rw-acc-name {
  font-size: 13px;
  font-weight: 700;
  color: var(--rw-text);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-acc-back-link {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 0;
  background: transparent;
  padding: 0;
  font-size: 12px;
  font-weight: 600;
  color: var(--rw-pine);
  cursor: pointer;
}
.rw-acc-back-link:hover {
  text-decoration: underline;
}

.rw-back-btn {
  display: flex;
  align-items: center;
  gap: 9px;
  width: calc(100% - 6px);
  min-height: 36px;
  margin: 2px 3px 4px;
  padding: 6px 10px;
  border: 1px solid var(--rw-border);
  border-radius: 6px;
  background: var(--rw-banner);
  color: var(--rw-pine);
  font-size: 13px;
  font-weight: 600;
  text-align: left;
  cursor: pointer;
  transition: background-color 150ms ease, border-color 150ms ease, color 150ms ease;
}
.rw-back-ic {
  width: 22px;
  height: 22px;
  border-radius: 4px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
  display: grid;
  place-items: center;
  font-size: 14px;
  flex-shrink: 0;
  transition: transform 150ms ease, background-color 150ms ease, color 150ms ease;
}
.rw-back-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-back-btn:hover {
  background: var(--rw-pine-bg);
  border-color: var(--rw-pine-border);
  color: var(--rw-pine-hover, var(--rw-pine));
}
.rw-back-btn:hover .rw-back-ic {
  background: var(--rw-pine);
  color: #ffffff;
  transform: translateX(-2px);
}
.rw-back-btn:focus-visible {
  outline: 2px solid var(--rw-pine);
  outline-offset: 1px;
}
.rw-rail.collapsed .rw-back-btn {
  width: 34px;
  min-height: 34px;
  justify-content: center;
  padding: 0;
  margin: 2px auto 6px;
}
.rw-rail.collapsed .rw-back-btn:hover .rw-back-ic {
  transform: none;
}

.rw-nav-item {
  display: flex;
  align-items: center;
  gap: 9px;
  width: 100%;
  min-height: 35px;
  padding: 7px 10px;
  border-left: 3px solid transparent;
  border-radius: 0 4px 4px 0;
  color: var(--rw-text);
  text-decoration: none;
  font-size: 13.5px;
  font-weight: 500;
  cursor: pointer;
}
.rw-nav-item:hover {
  background: var(--rw-surface-hover);
}
.rw-nav-item.active {
  background: var(--rw-pine-bg);
  border-left-color: var(--rw-pine);
  color: var(--rw-pine);
  font-weight: 700;
}
.rw-rail.collapsed .rw-nav-item {
  justify-content: center;
  padding: 8px 0;
  border-left-width: 2px;
  border-radius: 4px;
}
.rw-nav-ic {
  font-size: 17px;
  color: var(--rw-text-muted);
  flex-shrink: 0;
}
.rw-nav-item:hover .rw-nav-ic {
  color: var(--rw-text);
}
.rw-nav-item.active .rw-nav-ic {
  color: var(--rw-pine);
}
.rw-nav-label {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-count-pill {
  font-family: var(--mono);
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
  flex-shrink: 0;
}
.rw-nav-item.active .rw-count-pill {
  background: var(--rw-pine);
  color: #ffffff;
}
.rw-nav-badge {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  color: var(--rw-pine);
}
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
  flex-shrink: 0;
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

.rw-rail-divider {
  height: 1px;
  background: var(--rw-divider);
  margin: 6px 8px;
}

.rw-fleet-hint {
  margin: auto 4px 2px;
  padding: 10px;
  border-radius: 4px;
  background: var(--rw-banner);
  border: 1px solid var(--rw-divider);
  font-size: 12px;
  line-height: 1.5;
  color: var(--rw-text-muted);
}
</style>
