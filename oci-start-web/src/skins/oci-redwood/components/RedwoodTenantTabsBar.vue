<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { tenantError, tenantGet } from '@/api/tenant'
import { buildCloudConsoleSignInUrl } from '@/utils/cloudConsoleLinks'
import { TENANT_TAB_ITEMS, isRedwoodTenantPath, isTenantTabPath, type RedwoodNavItem } from '../nav/redwoodNav'
import { useRedwoodScopeStore } from '../stores/useRedwoodScope'

const emit = defineEmits<{
  (e: 'navigate-item', item: RedwoodNavItem): void
}>()

const { t, locale } = useI18n()
const route = useRoute()
const router = useRouter()
const scope = useRedwoodScopeStore()
const tablistRef = ref<HTMLElement | null>(null)
const isEn = computed(() => locale.value === 'en')

const actionBusy = ref<'sync' | 'check' | ''>('')

const currentPath = computed(() =>
  typeof route.meta.canonicalPath === 'string' ? route.meta.canonicalPath : route.path,
)
const activeTenantTab = computed(() => (route.query.tab === 'manage' ? 'manage' : 'info'))

const visible = computed(() => Boolean(scope.activeAccountId) && isTenantTabPath(currentPath.value))
const activeTenantId = computed(() => scope.effectiveTenantId || scope.activeAccountId || '')
const consoleLoginUrl = computed(() => {
  const acc = scope.activeAccount
  if (!acc) return ''
  return buildCloudConsoleSignInUrl(acc)
})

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

async function handleSyncAccount() {
  const tid = activeTenantId.value
  if (!tid || actionBusy.value) return
  actionBusy.value = 'sync'
  try {
    const res = await tenantGet<{ status?: string; message?: string }>('/tenants/syncOci', { tenantId: tid }, { timeout: 180000 })
    if (res && typeof res === 'object' && res.status === 'error') {
      throw new Error(res.message || (isEn.value ? 'Sync failed' : '同步失败'))
    }
    ElMessage.success(isEn.value ? 'Account resources synced from cloud' : '账号云端资源同步完成')
    void scope.loadAccounts(true)
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Failed to sync account' : '同步账号资源失败'))
  } finally {
    actionBusy.value = ''
  }
}

async function handleCheckStatus() {
  const tid = activeTenantId.value
  if (!tid || actionBusy.value) return
  actionBusy.value = 'check'
  try {
    const res = await tenantGet<{ success?: boolean; status?: string; message?: string; msg?: string; valid?: boolean }>(
      '/tenants/checkStatus',
      { tenantId: tid },
      { timeout: 60000 },
    )
    if (res && typeof res === 'object' && (res.success === false || res.valid === false || res.status === 'error')) {
      ElMessage.warning(res.message || res.msg || (isEn.value ? 'Account connectivity check failed' : '账号连通性检测异常'))
    } else {
      ElMessage.success(res?.message || res?.msg || (isEn.value ? 'Account API connection is healthy' : '账号 API 连通性正常'))
    }
  } catch (err) {
    ElMessage.error(tenantError(err, isEn.value ? 'Connectivity check failed' : '连通性检测失败'))
  } finally {
    actionBusy.value = ''
  }
}

function handleAccountAction(cmd: string) {
  if (cmd === 'sync') {
    void handleSyncAccount()
  } else if (cmd === 'check') {
    void handleCheckStatus()
  } else if (cmd === 'announcements') {
    const tid = activeTenantId.value
    void router.push(tid ? { path: '/redwood/announcements', query: { tenantId: tid, cloudType: '1' } } : { path: '/redwood/announcements' })
  } else if (cmd === 'console' && consoleLoginUrl.value) {
    window.open(consoleLoginUrl.value, '_blank', 'noopener,noreferrer')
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
  <div v-if="visible" class="rw-tenant-tabs-bar">
    <nav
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

    <div class="rw-account-quick-acts">
      <el-dropdown trigger="click" @command="handleAccountAction">
        <button type="button" class="rw-acc-act-btn" :disabled="Boolean(actionBusy)">
          <i
            :class="actionBusy ? 'i-mdi-loading rw-spin' : 'i-mdi-account-cog-outline'"
            aria-hidden="true"
          />
          <span>{{ actionBusy === 'sync' ? (isEn ? 'Syncing…' : '同步中…') : actionBusy === 'check' ? (isEn ? 'Checking…' : '检测中…') : (isEn ? 'Account Actions' : '账号操作') }}</span>
          <i class="i-mdi-chevron-down" aria-hidden="true" />
        </button>
        <template #dropdown>
          <el-dropdown-menu>
            <el-dropdown-item command="sync">
              <i class="i-mdi-sync rw-dd-ic" aria-hidden="true" />
              <span>{{ isEn ? 'Sync Cloud Resources' : '同步账号资源' }}</span>
            </el-dropdown-item>
            <el-dropdown-item command="check">
              <i class="i-mdi-connection rw-dd-ic" aria-hidden="true" />
              <span>{{ isEn ? 'Test API Connectivity' : '账号连通性检测' }}</span>
            </el-dropdown-item>
            <el-dropdown-item command="announcements">
              <i class="i-mdi-bullhorn-outline rw-dd-ic" aria-hidden="true" />
              <span>{{ isEn ? 'Cloud Announcements' : '查看云端公告' }}</span>
            </el-dropdown-item>
            <el-dropdown-item v-if="consoleLoginUrl" command="console" divided>
              <i class="i-mdi-open-in-new rw-dd-ic" aria-hidden="true" />
              <span>{{ isEn ? 'Open Cloud Console' : '打开官方云控制台' }}</span>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>
    </div>
  </div>
</template>

<style scoped>
.rw-tenant-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex: 1;
  min-width: 0;
  background: var(--rw-surface);
  border-bottom: 1px solid var(--rw-border);
}

.rw-tenant-tabs {
  display: flex;
  align-items: center;
  gap: 2px;
  padding: 0 4px;
  overflow-x: auto;
  scrollbar-width: none;
  scroll-snap-type: inline proximity;
  flex: 1;
  min-width: 0;
}
.rw-tenant-tabs::-webkit-scrollbar {
  display: none;
}

.rw-tenant-tab {
  position: relative;
  flex: none;
  scroll-snap-align: start;
  min-block-size: 40px;
  padding: 10px 13px;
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

.rw-account-quick-acts {
  flex: none;
  display: inline-flex;
  align-items: center;
  padding-inline-start: 8px;
  border-inline-start: 1px solid var(--rw-divider);
}

.rw-acc-act-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 28px;
  padding: 0 10px;
  border: 1px solid var(--rw-border);
  border-radius: 4px;
  background: var(--rw-surface);
  color: var(--rw-text);
  font: inherit;
  font-size: 12.5px;
  font-weight: 600;
  white-space: nowrap;
  cursor: pointer;
}
.rw-acc-act-btn:hover:not(:disabled) {
  border-color: var(--rw-pine);
  color: var(--rw-pine);
  background: var(--rw-pine-bg);
}
.rw-acc-act-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.rw-dd-ic {
  margin-right: 6px;
  font-size: 15px;
}
.rw-spin {
  animation: rw-tab-spin 0.9s linear infinite;
}
@keyframes rw-tab-spin {
  to { transform: rotate(360deg); }
}

@media (max-width: 760px) {
  .rw-tenant-tab {
    min-block-size: 38px;
    padding: 8px 10px;
    font-size: 13px;
  }
  .rw-acc-act-btn > span {
    display: none;
  }
}
</style>
