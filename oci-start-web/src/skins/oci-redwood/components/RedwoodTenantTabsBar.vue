<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute } from 'vue-router'
import { TENANT_TAB_ITEMS, isRedwoodTenantPath, isTenantTabPath, type RedwoodNavItem } from '../nav/redwoodNav'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const emit = defineEmits<{
  (e: 'navigate-item', item: RedwoodNavItem): void
}>()

const { t } = useI18n()
const route = useRoute()
const scope = useRedwoodScopeStore()
const tablistRef = ref<HTMLElement | null>(null)

const currentPath = computed(() =>
  typeof route.meta.canonicalPath === 'string' ? route.meta.canonicalPath : route.path,
)
const activeTenantTab = computed(() => (route.query.tab === 'manage' ? 'manage' : 'info'))

const visible = computed(() => Boolean(scope.activeAccountId) && isTenantTabPath(currentPath.value))

function isSelected(item: RedwoodNavItem): boolean {
  if (item.href === '/redwood/tenant') {
    return isRedwoodTenantPath(currentPath.value) && activeTenantTab.value === (item.tabParam || 'info')
  }
  return currentPath.value === item.href
}

function handleTabClick(item: RedwoodNavItem) {
  emit('navigate-item', item)
}

function handleTabKeydown(event: KeyboardEvent) {
  const container = tablistRef.value
  if (!container) return
  const tabs = Array.from(container.querySelectorAll<HTMLButtonElement>('[role="tab"]'))
  const idx = tabs.indexOf(event.target as HTMLButtonElement)
  if (idx === -1) return
  let nextIdx: number | null = null
  if (event.key === 'ArrowRight') nextIdx = (idx + 1) % tabs.length
  else if (event.key === 'ArrowLeft') nextIdx = (idx - 1 + tabs.length) % tabs.length
  else if (event.key === 'Home') nextIdx = 0
  else if (event.key === 'End') nextIdx = tabs.length - 1
  if (nextIdx !== null) {
    event.preventDefault()
    const target = tabs[nextIdx]
    target?.focus()
    target?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
  }
}

watch(
  [visible, currentPath, activeTenantTab],
  async ([isVisible]) => {
    if (!isVisible) return
    await nextTick()
    tablistRef.value?.querySelector<HTMLElement>('[aria-selected="true"]')?.scrollIntoView({
      block: 'nearest',
      inline: 'nearest',
    })
  },
  { immediate: true },
)
</script>

<template>
  <nav
    v-if="visible"
    ref="tablistRef"
    class="rw-tenant-tabs"
    role="tablist"
    :aria-label="t('redwood.tabsAria')"
    @keydown="handleTabKeydown"
  >
    <button
      v-for="item in TENANT_TAB_ITEMS"
      :key="item.id"
      type="button"
      role="tab"
      class="rw-tenant-tab"
      :aria-selected="isSelected(item)"
      :tabindex="isSelected(item) ? 0 : -1"
      @click="handleTabClick(item)"
    >
      {{ t(item.labelKey) }}
    </button>
  </nav>
</template>

<style scoped>
.rw-tenant-tabs {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 0 20px;
  background: var(--rw-surface);
  border-bottom: 1px solid var(--rw-border);
  overflow-x: auto;
  scrollbar-width: none;
  scroll-snap-type: inline proximity;
  flex-shrink: 0;
}
.rw-tenant-tabs::-webkit-scrollbar {
  display: none;
}

.rw-tenant-tab {
  position: relative;
  flex: none;
  scroll-snap-align: start;
  min-block-size: 40px;
  padding: 10px 14px;
  border: 0;
  background: transparent;
  color: var(--rw-text-2);
  font-size: 13.5px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
}
.rw-tenant-tab:hover {
  color: var(--rw-text);
  background: var(--rw-surface-subtle);
}
.rw-tenant-tab:focus-visible {
  outline: 2px solid var(--rw-pine);
  outline-offset: -2px;
}
.rw-tenant-tab[aria-selected='true'] {
  color: var(--rw-pine);
}
.rw-tenant-tab[aria-selected='true']::after {
  content: '';
  position: absolute;
  inset: auto 8px 0 8px;
  border-block-end: 3px solid var(--rw-pine);
}

@media (max-width: 760px) {
  .rw-tenant-tabs {
    padding: 0 8px;
  }
  .rw-tenant-tab {
    min-block-size: 38px;
    padding: 8px 10px;
    font-size: 13px;
  }
}
</style>
