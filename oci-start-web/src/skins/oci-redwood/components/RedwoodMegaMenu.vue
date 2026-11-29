<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { MEGA_CATEGORIES, type RedwoodNavItem } from '../nav/redwoodNav'

const PINNED_KEY = 'oci_redwood_pinned_v1'
const DEFAULT_PINNED = ['fleet-tenants', 'fleet-instances', 'fleet-boot', 'sa-billing', 'sa-storage']

const props = defineProps<{
  open: boolean
}>()

const emit = defineEmits<{
  (e: 'close'): void
  (e: 'navigate-item', item: RedwoodNavItem): void
}>()

const { t } = useI18n()
const searchInput = ref<HTMLInputElement | null>(null)
const query = ref('')
const activeCat = ref<string>('fleet')

function loadPinned(): string[] {
  try {
    const raw = localStorage.getItem(PINNED_KEY)
    if (raw) {
      const parsed = JSON.parse(raw)
      if (Array.isArray(parsed)) return parsed.filter((v): v is string => typeof v === 'string')
    }
  } catch {
    /* ignore */
  }
  return [...DEFAULT_PINNED]
}

const pinnedIds = ref<string[]>(loadPinned())

function savePinned() {
  try {
    localStorage.setItem(PINNED_KEY, JSON.stringify(pinnedIds.value))
  } catch {
    /* ignore */
  }
}

const allItems = computed<RedwoodNavItem[]>(() => {
  const seen = new Set<string>()
  const out: RedwoodNavItem[] = []
  for (const cat of MEGA_CATEGORIES) {
    for (const item of cat.items) {
      if (!seen.has(item.id)) {
        seen.add(item.id)
        out.push(item)
      }
    }
  }
  return out
})

const currentTitle = computed(() => {
  if (query.value.trim()) return `“${query.value.trim()}”`
  if (activeCat.value === 'pinned') return t('redwood.megaPinned')
  const cat = MEGA_CATEGORIES.find(c => c.id === activeCat.value)
  return cat ? t(cat.labelKey) : ''
})

const currentDesc = computed(() => {
  if (query.value.trim()) return ''
  if (activeCat.value === 'pinned') return t('redwood.megaPinnedDesc')
  const cat = MEGA_CATEGORIES.find(c => c.id === activeCat.value)
  return cat ? t(cat.descKey) : ''
})

const visibleItems = computed<RedwoodNavItem[]>(() => {
  const q = query.value.trim().toLowerCase()
  if (q) {
    return allItems.value.filter(item =>
      `${t(item.labelKey)} ${item.href}`.toLowerCase().includes(q),
    )
  }
  if (activeCat.value === 'pinned') {
    return allItems.value.filter(item => pinnedIds.value.includes(item.id))
  }
  return MEGA_CATEGORIES.find(c => c.id === activeCat.value)?.items ?? []
})

watch(
  () => props.open,
  async isOpen => {
    if (isOpen) {
      query.value = ''
      await nextTick()
      searchInput.value?.focus()
    }
  },
)

function selectCategory(id: string) {
  activeCat.value = id
  query.value = ''
}

function togglePin(id: string) {
  if (pinnedIds.value.includes(id)) {
    pinnedIds.value = pinnedIds.value.filter(item => item !== id)
  } else {
    pinnedIds.value = [...pinnedIds.value, id]
  }
  savePinned()
}

function openService(item: RedwoodNavItem) {
  emit('close')
  emit('navigate-item', item)
}

function handleBackdropClick() {
  emit('close')
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') emit('close')
}
</script>

<template>
  <Teleport to="body">
    <div v-if="props.open" class="rw-mega-overlay" role="dialog" aria-modal="true" :aria-label="t('redwood.megaTitle')" @keydown="handleKeydown" @click.self="handleBackdropClick">
      <nav class="rw-mega-sheet">
        <div class="rw-mega-top">
          <button
            type="button"
            class="rw-mega-close"
            :aria-label="t('redwood.closeMegaMenu')"
            @click="emit('close')"
          >
            <i class="i-mdi-close" aria-hidden="true" />
          </button>
          <strong class="rw-mega-heading">{{ t('redwood.megaTitle') }}</strong>
          <input
            ref="searchInput"
            v-model="query"
            type="search"
            class="rw-mega-search"
            :placeholder="t('redwood.megaSearch')"
            :aria-label="t('redwood.megaSearch')"
          />
        </div>

        <div class="rw-mega-body">
          <div class="rw-mega-cats" role="tablist" aria-orientation="vertical">
            <button
              type="button"
              role="tab"
              class="rw-mega-cat"
              :class="{ active: activeCat === 'pinned' && !query.trim() }"
              :aria-selected="activeCat === 'pinned' && !query.trim()"
              @click="selectCategory('pinned')"
            >
              <span class="rw-cat-left">
                <i class="i-mdi-pin-outline" aria-hidden="true" />
                <span>{{ t('redwood.megaPinned') }}</span>
              </span>
              <span class="rw-cat-count">{{ pinnedIds.length }}</span>
            </button>

            <button
              v-for="cat in MEGA_CATEGORIES"
              :key="cat.id"
              type="button"
              role="tab"
              class="rw-mega-cat"
              :class="{ active: activeCat === cat.id && !query.trim() }"
              :aria-selected="activeCat === cat.id && !query.trim()"
              @click="selectCategory(cat.id)"
            >
              <span class="rw-cat-left">
                <i :class="cat.icon" aria-hidden="true" />
                <span>{{ t(cat.labelKey) }}</span>
              </span>
            </button>
          </div>

          <div class="rw-mega-items">
            <h2 class="rw-mega-section-title">{{ currentTitle }}</h2>
            <p v-if="currentDesc" class="rw-mega-desc">{{ currentDesc }}</p>

            <div v-if="visibleItems.length" class="rw-mega-grid">
              <div v-for="item in visibleItems" :key="item.id" class="rw-mega-card">
                <button type="button" class="rw-mega-card-main" @click="openService(item)">
                  <i :class="item.icon" class="rw-mega-card-ic" aria-hidden="true" />
                  <span class="rw-mega-card-text">
                    <strong>{{ t(item.labelKey) }}</strong>
                    <small>{{ item.href }}</small>
                  </span>
                </button>
                <button
                  type="button"
                  class="rw-pin-btn"
                  :aria-pressed="pinnedIds.includes(item.id)"
                  :aria-label="t(pinnedIds.includes(item.id) ? 'redwood.unpinItem' : 'redwood.pinItem')"
                  :title="t(pinnedIds.includes(item.id) ? 'redwood.unpinItem' : 'redwood.pinItem')"
                  @click="togglePin(item.id)"
                >
                  <i :class="pinnedIds.includes(item.id) ? 'i-mdi-star' : 'i-mdi-star-outline'" aria-hidden="true" />
                </button>
              </div>
            </div>
            <p v-else class="rw-mega-empty">{{ t('redwood.megaEmpty') }}</p>
          </div>
        </div>
      </nav>
    </div>
  </Teleport>
</template>

<style scoped>
.rw-mega-overlay {
  position: fixed;
  inset: 0;
  z-index: 2000;
  background: rgba(14, 13, 12, 0.52);
  display: flex;
}
.rw-mega-sheet {
  width: min(760px, 94vw);
  height: 100dvh;
  display: grid;
  grid-template-rows: auto 1fr;
  background: var(--rw-surface);
  color: var(--rw-text);
  border-right: 1px solid var(--rw-border-strong);
  box-shadow: var(--rw-shadow-pop);
  overflow: hidden;
}
.rw-mega-top {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 9px 14px;
  background: var(--rw-topbar-bg);
  color: var(--rw-topbar-text);
  border-bottom: 1px solid var(--rw-topbar-border);
}
.rw-mega-close {
  width: 32px;
  height: 32px;
  border: 1px solid transparent;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-topbar-text);
  display: grid;
  place-items: center;
  font-size: 18px;
  cursor: pointer;
}
.rw-mega-close:hover {
  background: var(--rw-topbar-hover);
  border-color: var(--rw-topbar-border);
}
.rw-mega-heading {
  font-size: 14px;
  font-weight: 700;
  white-space: nowrap;
}
.rw-mega-search {
  flex: 1;
  min-width: 0;
  height: 32px;
  padding: 0 10px;
  border: 1px solid var(--rw-topbar-border);
  border-radius: 4px;
  background: var(--rw-topbar-surface);
  color: var(--rw-topbar-text);
  font-size: 13px;
}
.rw-mega-search::placeholder {
  color: var(--rw-topbar-muted);
}

.rw-mega-body {
  display: grid;
  grid-template-columns: 220px 1fr;
  min-height: 0;
  overflow: hidden;
}
.rw-mega-cats {
  background: var(--rw-banner);
  border-right: 1px solid var(--rw-border);
  padding: 10px 8px;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 3px;
}
.rw-mega-cat {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 9px 10px;
  border: 0;
  border-left: 3px solid transparent;
  border-radius: 0 4px 4px 0;
  background: transparent;
  color: var(--rw-text);
  font-size: 13px;
  font-weight: 500;
  text-align: left;
  cursor: pointer;
}
.rw-mega-cat:hover {
  background: var(--rw-surface-hover);
}
.rw-mega-cat.active {
  background: var(--rw-surface);
  border-left-color: var(--rw-pine);
  color: var(--rw-pine);
  font-weight: 700;
}
.rw-cat-left {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
}
.rw-cat-count {
  font-family: var(--mono);
  font-size: 11px;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  color: var(--rw-text-muted);
}

.rw-mega-items {
  padding: 16px 20px;
  overflow-y: auto;
}
.rw-mega-section-title {
  margin: 0 0 4px;
  font-size: 16px;
  font-weight: 700;
  color: var(--rw-text);
}
.rw-mega-desc {
  margin: 0 0 14px;
  font-size: 12.5px;
  color: var(--rw-text-muted);
}
.rw-mega-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 8px;
}
.rw-mega-card {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--rw-divider);
  border-radius: 4px;
  background: var(--rw-surface);
}
.rw-mega-card:hover {
  border-color: var(--rw-pine-border);
  background: var(--rw-pine-bg);
}
.rw-mega-card-main {
  display: flex;
  align-items: center;
  gap: 9px;
  flex: 1;
  min-width: 0;
  border: 0;
  background: transparent;
  padding: 0;
  text-align: left;
  cursor: pointer;
  color: var(--rw-text);
}
.rw-mega-card-ic {
  font-size: 18px;
  color: var(--rw-pine);
  flex-shrink: 0;
}
.rw-mega-card-text {
  display: flex;
  flex-direction: column;
  min-width: 0;
}
.rw-mega-card-text strong {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-mega-card-text small {
  font-family: var(--mono);
  font-size: 11px;
  color: var(--rw-text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.rw-pin-btn {
  width: 28px;
  height: 28px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text-muted);
  display: grid;
  place-items: center;
  font-size: 16px;
  cursor: pointer;
  flex-shrink: 0;
}
.rw-pin-btn:hover {
  background: var(--rw-surface-hover);
  color: var(--rw-text);
}
.rw-pin-btn[aria-pressed='true'] {
  color: var(--rw-pine);
}
.rw-mega-empty {
  color: var(--rw-text-muted);
  font-size: 13px;
}

@media (max-width: 640px) {
  .rw-mega-body {
    grid-template-columns: 1fr;
  }
  .rw-mega-cats {
    border-right: 0;
    border-bottom: 1px solid var(--rw-border);
    max-height: 150px;
  }
}
</style>
