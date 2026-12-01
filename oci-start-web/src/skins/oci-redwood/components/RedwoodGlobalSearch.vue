<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { useRouter } from 'vue-router'
import {
  FLEET_NAV_ITEMS,
  PLATFORM_OPS_GROUPS,
  SINGLE_ACCOUNT_GROUPS,
  type RedwoodNavItem,
} from '../nav/redwoodNav'
import { accountDisplayName, useRedwoodScopeStore } from '../stores/useRedwoodScope'

interface SearchEntry {
  key: string
  kind: 'nav' | 'account'
  title: string
  subtitle: string
  group: string
  icon: string
  badge?: string
  scopeTag?: string
  keywords: string
  navItem?: RedwoodNavItem
  accountId?: string
  priority: number
}

const emit = defineEmits<{
  (e: 'navigate-item', item: RedwoodNavItem): void
  (e: 'select-account', accountId: string, regionId: string | null): void
}>()

const { t, locale } = useI18n()
const router = useRouter()
const scope = useRedwoodScopeStore()
const isEn = computed(() => locale.value === 'en')

const root = ref<HTMLElement>()
const input = ref<HTMLInputElement>()
const queryText = ref('')
const expanded = ref(false)
const active = ref(0)

// Rich aliases/keywords so users can search by Chinese, English, acronyms, or feature names
const EXTRA_KEYWORDS: Record<string, string> = {
  'fleet-monitor': 'dashboard monitor home overview 首页 监控 总览 大盘 仪表盘',
  'fleet-tenants': 'tenants accounts list 租户 账号 列表 多账号',
  'fleet-instances': 'instances vm compute server 实例 服务器 主机 机器',
  'fleet-boot': 'boot task auto launch 开机 抢机 任务 自动开机',
  'fleet-regions': 'regions map world 区域 地图 节点 全球',
  'fleet-add-api': 'add import api key credential 添加 导入 新增 账号 凭据 密钥',
  'sa-tenant-info': 'tenant info overview alias proxy downgrade 租户 信息 概览 别名 代理 降权',
  'sa-regions': 'region resource workspace 区域 资源 订阅 分布',
  'sa-subs': 'region subscription subscribe expand limit increase 区域 订阅 开通 地区 扩区 提额',
  'sa-iam': 'iam user api key s3 secret auth token policy capability 用户 密钥 凭证 权限 策略 安全',
  'sa-billing': 'billing cost usage fee 账务 费用 消费 成本 账单',
  'sa-invoices': 'invoice payment pdf bill 付款 发票 账单 下载',
  'sa-credits': 'credit promo gift balance 赠金 免费额度 余额 赠送',
  'sa-audit': 'audit log event trail 云端 审计 日志 记录',
  'sa-tenant-manage': 'quota manage limit increase expand email export delete 配额 管理 额度 提额 扩区 导出 阈值',
  'sa-announcements': 'announcement notice maintenance 云端 公告 通知 维护',
  'sa-instances': 'compute instance vm server ssh console 实例 主机 虚拟机 终端',
  'sa-boot': 'boot task launch 开机 抢机 任务',
  'sa-openlogs': 'boot log openlogs 开机日志 抢机日志 日志',
  'sa-block-storage': 'block volume boot volume backup snapshot disk vpu 块存储 快照 数据盘 引导卷 磁盘 备份 挂载',
  'sa-storage': 'object storage bucket par s3 file upload 对象存储 存储桶 桶 预认证 链接 文件',
  'sa-container-registry': 'ocir container registry docker image repo 容器 镜像 仓库',
  'sa-email': 'email smtp mail 邮箱 邮件 发信',
  'sa-ai': 'ai model llm chat 模型 对话 智能',
  'sa-network': 'vcn subnet gateway security list route public ip reserved 网络 虚拟云网络 子网 网关 路由 安全列表 保留公网ip',
  'sa-nlb': 'nlb network load balancer listener backend 负载均衡 转发 监听器 后端',
  'sa-monitoring': 'monitoring alarm metric telemetry cpu memory mql 云监控 告警 指标 监控 阈值',
  'sa-traffic': 'traffic egress ingress bandwidth 10tb 流量 监控 出站 入站 带宽',
  'sa-metrics': 'probe agent metrics monitor 探针 监控 实时',
  'ops-vps': 'vps server third party 第三方 主机 服务器',
  'ops-delay-test': 'delay ping latency test 延迟 测速 节点',
  'ops-domain-key': 'domain key dns provider 域名 密钥 解析',
  'ops-cf': 'cloudflare dns domain cf 域名 解析',
  'ops-eo': 'edgeone tencent dns eo 域名 解析',
  'ops-ng-sites': 'nginx site ssl cert stream proxy 站点 证书 反代 转发',
  'ops-security-onboarding': 'security onboarding guide mfa vault whitelist 安全 向导 引导 加密 白名单',
  'ops-logs': 'system log application 系统 日志',
  'ops-audit': 'panel audit log 操作 审计 日志',
  'ops-security': 'security settings whitelist password vault 安全 设置 白名单 密码',
  'ops-ipbans': 'ip ban blocklist 封禁 黑名单',
  'ops-vpn': 'vpn proxy pool socks http 代理 代理池',
  'ops-notify': 'notify telegram email dingtalk webhook 通知 告警 机器人',
  'ops-memo': 'memo note 备忘录 笔记',
  'ops-mig': 'migration backup restore export import 迁移 备份 恢复',
  'ops-mfa': 'mfa totp 2fa otp 动态口令 验证码',
  'ops-tokens': 'api token key openapi 令牌 密钥',
  'ops-docs': 'api doc swagger 接口 文档',
}

const activeAccountText = computed(() => {
  if (scope.activeAccount) return accountDisplayName(scope.activeAccount)
  const first = scope.accounts[0]
  return first ? accountDisplayName(first) : ''
})

const allEntries = computed<SearchEntry[]>(() => {
  const entries: SearchEntry[] = []
  const seenNav = new Set<string>()
  const activeScopeTag = scope.activeAccountId
    ? activeAccountText.value
    : isEn.value
      ? 'Account Menu'
      : '单账号菜单'

  // 1. Single-Account Menus (Governance, Compute, Storage, Network & Monitoring + Announcements)
  const extraSingleItems: Array<{ groupLabel: string; item: RedwoodNavItem }> = [
    {
      groupLabel: t('redwood.singleGroups.governance'),
      item: {
        id: 'sa-announcements',
        href: '/redwood/announcements',
        labelKey: 'redwood.nav.tenantAnnouncements',
        icon: 'i-mdi-bullhorn-outline',
        scopedTenantQuery: true,
        requiresTenant: true,
      },
    },
  ]

  for (const group of SINGLE_ACCOUNT_GROUPS) {
    const groupTitle = t(group.labelKey)
    for (const item of group.items) {
      const dedup = `${item.href}|${item.tabParam || ''}`
      if (seenNav.has(dedup)) continue
      seenNav.add(dedup)
      const label = t(item.labelKey)
      entries.push({
        key: `nav-${item.id}`,
        kind: 'nav',
        title: label,
        subtitle: `${isEn.value ? 'Account' : '单账号'} · ${groupTitle}`,
        group: isEn.value ? 'Account Governance & Services' : '单账号 · 治理与云服务',
        icon: item.icon,
        badge: item.badge,
        scopeTag: activeScopeTag,
        keywords: `${label} ${groupTitle} ${item.href} ${EXTRA_KEYWORDS[item.id] || ''}`.toLowerCase(),
        navItem: item,
        priority: scope.activeAccountId ? 10 : 20,
      })
    }
  }

  for (const extra of extraSingleItems) {
    const { item, groupLabel } = extra
    const dedup = `${item.href}|${item.tabParam || ''}`
    if (seenNav.has(dedup)) continue
    seenNav.add(dedup)
    const label = t(item.labelKey)
    entries.push({
      key: `nav-${item.id}`,
      kind: 'nav',
      title: label,
      subtitle: `${isEn.value ? 'Account' : '单账号'} · ${groupLabel}`,
      group: isEn.value ? 'Account Governance & Services' : '单账号 · 治理与云服务',
      icon: item.icon,
      scopeTag: activeScopeTag,
      keywords: `${label} ${groupLabel} ${item.href} ${EXTRA_KEYWORDS[item.id] || ''}`.toLowerCase(),
      navItem: item,
      priority: scope.activeAccountId ? 12 : 22,
    })
  }

  // 2. Fleet Menus (+ Add API)
  const fleetLabel = isEn.value ? 'Multi-Account Fleet' : '全账号舰队'
  const fleetItems: RedwoodNavItem[] = [
    ...FLEET_NAV_ITEMS,
    {
      id: 'fleet-add-api',
      href: '/tenants/addSpeed',
      labelKey: 'redwood.tenants.addApi',
      icon: 'i-mdi-plus-circle-outline',
    },
  ]
  for (const item of fleetItems) {
    const dedup = `fleet|${item.href}`
    if (seenNav.has(dedup)) continue
    seenNav.add(dedup)
    const label = t(item.labelKey)
    entries.push({
      key: `nav-${item.id}`,
      kind: 'nav',
      title: label,
      subtitle: fleetLabel,
      group: fleetLabel,
      icon: item.icon,
      scopeTag: isEn.value ? 'Fleet' : '全账号',
      keywords: `${label} ${fleetLabel} ${item.href} ${EXTRA_KEYWORDS[item.id] || ''}`.toLowerCase(),
      navItem: item,
      priority: scope.activeAccountId ? 25 : 10,
    })
  }

  // 3. Platform Ops Menus
  const platformPrefix = isEn.value ? 'Platform & Ops' : '平台与运维工具'
  for (const group of PLATFORM_OPS_GROUPS) {
    const groupTitle = t(group.labelKey)
    for (const item of group.items) {
      const label = t(item.labelKey)
      entries.push({
        key: `nav-${item.id}`,
        kind: 'nav',
        title: label,
        subtitle: `${platformPrefix} · ${groupTitle}`,
        group: platformPrefix,
        icon: item.icon,
        badge: item.badge,
        keywords: `${label} ${groupTitle} ${platformPrefix} ${item.href} ${EXTRA_KEYWORDS[item.id] || ''}`.toLowerCase(),
        navItem: item,
        priority: 30,
      })
    }
  }

  // 4. Cloud Accounts (Quick switch directly from search bar)
  const accGroup = isEn.value ? 'Switch Account' : '快速切换账号'
  for (const acc of scope.accounts) {
    const name = accountDisplayName(acc)
    const region = acc.region || ''
    entries.push({
      key: `acc-${acc.id}`,
      kind: 'account',
      title: name,
      subtitle: region ? `${acc.tenancyName || ''} · ${region}`.replace(/^\s*·\s*/, '') : (acc.tenancyName || `#${acc.id}`),
      group: accGroup,
      icon: 'i-mdi-cloud-outline',
      scopeTag: region || undefined,
      keywords: `${name} ${acc.tenancyName || ''} ${acc.userName || ''} ${region} ${acc.id} account tenant 账号 租户`.toLowerCase(),
      accountId: acc.id,
      priority: 15,
    })
  }

  return entries
})

const matchedEntries = computed<SearchEntry[]>(() => {
  const raw = queryText.value.trim().toLowerCase()
  if (!raw) {
    // Show curated quick-jump entries when user focuses the bar without typing yet
    const quickIds = scope.activeAccountId
      ? [
          'nav-sa-tenant-info',
          'nav-sa-instances',
          'nav-sa-block-storage',
          'nav-sa-network',
          'nav-sa-nlb',
          'nav-sa-monitoring',
          'nav-sa-traffic',
          'nav-sa-iam',
          'nav-sa-billing',
          'nav-fleet-tenants',
        ]
      : [
          'nav-fleet-tenants',
          'nav-fleet-add-api',
          'nav-fleet-instances',
          'nav-fleet-boot',
          'nav-sa-block-storage',
          'nav-sa-network',
          'nav-sa-nlb',
          'nav-sa-monitoring',
          'nav-sa-traffic',
          'nav-sa-iam',
        ]
    const byKey = new Map(allEntries.value.map(item => [item.key, item]))
    const quick = quickIds.map(id => byKey.get(id)).filter((v): v is SearchEntry => Boolean(v))
    const accounts = allEntries.value.filter(e => e.kind === 'account').slice(0, 3)
    return [...quick, ...accounts]
  }

  const tokens = raw.split(/\s+/).filter(Boolean)
  const scored: Array<{ entry: SearchEntry; score: number }> = []
  for (const entry of allEntries.value) {
    const titleLower = entry.title.toLowerCase()
    const haystack = `${titleLower} ${entry.subtitle.toLowerCase()} ${entry.keywords}`
    if (!tokens.every(tok => haystack.includes(tok))) continue

    let score = entry.priority
    if (titleLower === raw) score -= 50
    else if (titleLower.startsWith(raw)) score -= 35
    else if (titleLower.includes(raw)) score -= 20
    else if (tokens.every(tok => titleLower.includes(tok))) score -= 12
    scored.push({ entry, score })
  }

  scored.sort((a, b) => a.score - b.score || a.entry.title.localeCompare(b.entry.title))
  return scored.slice(0, 24).map(s => s.entry)
})

const groupedResults = computed(() => {
  const groups: Array<{ name: string; items: Array<{ entry: SearchEntry; flatIndex: number }> }> = []
  const byName = new Map<string, { name: string; items: Array<{ entry: SearchEntry; flatIndex: number }> }>()
  matchedEntries.value.forEach((entry, flatIndex) => {
    let g = byName.get(entry.group)
    if (!g) {
      g = { name: entry.group, items: [] }
      byName.set(entry.group, g)
      groups.push(g)
    }
    g.items.push({ entry, flatIndex })
  })
  return groups
})

const showResults = computed(() => expanded.value)

watch(matchedEntries, () => {
  active.value = 0
})
watch(() => router.currentRoute.value.fullPath, () => {
  expanded.value = false
})

function clear() {
  queryText.value = ''
  input.value?.focus()
}

function selectEntry(entry: SearchEntry) {
  expanded.value = false
  queryText.value = ''
  input.value?.blur()
  if (entry.kind === 'account' && entry.accountId) {
    emit('select-account', entry.accountId, entry.accountId)
    return
  }
  if (entry.navItem) {
    emit('navigate-item', entry.navItem)
  }
}

async function onKey(event: KeyboardEvent) {
  if (event.isComposing) return
  if (event.key === 'Escape') {
    event.stopPropagation()
    expanded.value = false
    queryText.value = ''
    input.value?.blur()
  } else if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    event.preventDefault()
    expanded.value = true
    if (!matchedEntries.value.length) return
    const step = event.key === 'ArrowDown' ? 1 : -1
    active.value = (active.value + step + matchedEntries.value.length) % matchedEntries.value.length
    await nextTick()
    root.value?.querySelector('[aria-selected="true"]')?.scrollIntoView({ block: 'nearest' })
  } else if (event.key === 'Enter' && matchedEntries.value[active.value]) {
    event.preventDefault()
    selectEntry(matchedEntries.value[active.value]!)
  }
}

function onFocus() {
  expanded.value = true
  if (!scope.accountsLoaded && !scope.accountsLoading) {
    void scope.loadAccounts()
  }
}

function shortcut(event: KeyboardEvent) {
  if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'k' && !event.altKey) {
    const openDialog = Array.from(document.querySelectorAll('.el-overlay-dialog, .el-overlay-message-box'))
      .some(element => element.getClientRects().length > 0)
    if (openDialog || input.value?.closest('[inert]')) return
    event.preventDefault()
    input.value?.focus()
    expanded.value = true
  }
}

function outside(event: PointerEvent) {
  if (!root.value?.contains(event.target as Node)) expanded.value = false
}

function focusOut(event: FocusEvent) {
  if (!root.value?.contains(event.relatedTarget as Node)) expanded.value = false
}

onMounted(() => {
  window.addEventListener('keydown', shortcut)
  document.addEventListener('pointerdown', outside)
})

onBeforeUnmount(() => {
  window.removeEventListener('keydown', shortcut)
  document.removeEventListener('pointerdown', outside)
})
</script>

<template>
  <div ref="root" class="rw-global-search" @focusout="focusOut">
    <div class="rw-gs-field">
      <i class="i-mdi-magnify" aria-hidden="true" />
      <input
        ref="input"
        v-model="queryText"
        type="search"
        autocomplete="off"
        :placeholder="isEn ? 'Search all menus, cloud services, accounts...' : '搜索全部菜单、云服务、账号...'"
        :aria-label="t('header.search')"
        role="combobox"
        :aria-expanded="showResults"
        aria-controls="rw-global-search-results"
        aria-autocomplete="list"
        :aria-activedescendant="showResults && matchedEntries.length ? `rw-gs-item-${active}` : undefined"
        @focus="onFocus"
        @input="expanded = true"
        @keydown="onKey"
      />
      <button
        v-if="queryText"
        type="button"
        class="rw-gs-clear"
        :aria-label="t('header.clearSearch')"
        :title="t('header.clearSearch')"
        @click="clear"
      >
        <i class="i-mdi-close" aria-hidden="true" />
      </button>
      <kbd v-else aria-hidden="true">⌘ / Ctrl K</kbd>
    </div>

    <Transition name="rw-gs-drop">
      <div v-if="showResults" class="rw-gs-panel">
        <div class="rw-gs-head">
          <span>
            {{ queryText.trim()
              ? (isEn ? `${matchedEntries.length} matching items` : `找到 ${matchedEntries.length} 项匹配菜单/账号`)
              : (isEn ? 'Quick Jump · All Console Services' : '快捷直达 · 支持全账号与单账号全部服务') }}
          </span>
          <span v-if="scope.activeAccountId && activeAccountText" class="rw-gs-scope">
            <i class="i-mdi-circle-medium" aria-hidden="true" />
            {{ activeAccountText }}
          </span>
        </div>

        <div id="rw-global-search-results" class="rw-gs-list" role="listbox" :aria-label="t('header.searchResults')">
          <template v-if="groupedResults.length">
            <div v-for="grp in groupedResults" :key="grp.name" class="rw-gs-group">
              <div class="rw-gs-group-title">{{ grp.name }}</div>
              <button
                v-for="row in grp.items"
                :id="`rw-gs-item-${row.flatIndex}`"
                :key="row.entry.key"
                type="button"
                class="rw-gs-row"
                role="option"
                :aria-selected="active === row.flatIndex"
                @pointermove="active = row.flatIndex"
                @mousedown.prevent
                @click="selectEntry(row.entry)"
              >
                <span class="rw-gs-ic-box">
                  <i :class="row.entry.icon" aria-hidden="true" />
                </span>
                <span class="rw-gs-text">
                  <span class="rw-gs-title">
                    <span>{{ row.entry.title }}</span>
                    <em v-if="row.entry.badge" class="rw-gs-badge">{{ row.entry.badge }}</em>
                  </span>
                  <small>{{ row.entry.subtitle }}</small>
                </span>
                <span v-if="row.entry.scopeTag" class="rw-gs-tag">{{ row.entry.scopeTag }}</span>
                <i class="i-mdi-arrow-right rw-gs-arrow" aria-hidden="true" />
              </button>
            </div>
          </template>
          <div v-else class="rw-gs-empty">
            <i class="i-mdi-magnify-close" aria-hidden="true" />
            <span>{{ t('noMenu') }}</span>
          </div>
        </div>

        <div class="rw-gs-foot">
          <span>{{ isEn ? '↑↓ Navigate · Enter Open · Esc Close' : '↑↓ 切换 · Enter 直达 · Esc 关闭' }}</span>
        </div>
      </div>
    </Transition>
  </div>
</template>

<style scoped>
.rw-global-search {
  flex: 1;
  max-width: 520px;
  min-width: 0;
  position: relative;
}

.rw-gs-field {
  display: flex;
  align-items: center;
  gap: 8px;
  height: 32px;
  padding: 0 10px;
  border-radius: 4px;
  background: var(--rw-topbar-surface);
  border: 1px solid rgba(255, 255, 255, 0.14);
  color: var(--rw-topbar-muted);
  transition: border-color 140ms ease, background-color 140ms ease;
}

.rw-gs-field:focus-within {
  border-color: var(--rw-pine);
  background: rgba(255, 255, 255, 0.14);
}

.rw-gs-field > i {
  font-size: 16px;
  flex-shrink: 0;
  color: var(--rw-topbar-muted);
}

.rw-gs-field input {
  border: 0;
  outline: 0;
  background: transparent;
  width: 100%;
  min-width: 0;
  font-size: 13px;
  color: var(--rw-topbar-text);
}

.rw-gs-field input::placeholder {
  color: var(--rw-topbar-muted);
}

.rw-gs-field input::-webkit-search-cancel-button {
  display: none;
}

.rw-gs-field kbd {
  flex-shrink: 0;
  font-family: inherit;
  font-size: 11px;
  color: var(--rw-topbar-muted);
  white-space: nowrap;
}

.rw-gs-clear {
  border: 0;
  border-radius: 3px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 22px;
  height: 22px;
  flex-shrink: 0;
  background: transparent;
  color: var(--rw-topbar-muted);
  cursor: pointer;
}

.rw-gs-clear:hover {
  background: rgba(255, 255, 255, 0.14);
  color: var(--rw-topbar-text);
}

.rw-gs-panel {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  width: max(100%, 420px);
  max-width: min(580px, calc(100vw - 48px));
  z-index: 260;
  background: var(--rw-surface);
  color: var(--rw-text);
  border: 1px solid var(--rw-border-strong);
  border-radius: 6px;
  box-shadow: var(--rw-shadow-pop);
  overflow: hidden;
}

.rw-gs-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 8px 12px;
  background: var(--rw-banner);
  border-bottom: 1px solid var(--rw-border);
  font-size: 11.5px;
  font-weight: 600;
  color: var(--rw-text-2);
}

.rw-gs-scope {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  padding: 1px 7px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine);
  font-size: 11px;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rw-gs-list {
  max-height: min(440px, 60dvh);
  overflow-y: auto;
  overscroll-behavior: contain;
  padding: 6px;
}

.rw-gs-group + .rw-gs-group {
  margin-top: 6px;
  padding-top: 6px;
  border-top: 1px solid var(--rw-divider);
}

.rw-gs-group-title {
  padding: 4px 8px 5px;
  font-size: 11px;
  font-weight: 700;
  color: var(--rw-text-muted);
  letter-spacing: 0.02em;
}

.rw-gs-row {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 8px;
  border: 0;
  border-radius: 4px;
  background: transparent;
  color: var(--rw-text);
  text-align: left;
  cursor: pointer;
  transition: background-color 110ms ease;
}

.rw-gs-row[aria-selected='true'] {
  background: var(--rw-pine-bg);
}

.rw-gs-ic-box {
  width: 28px;
  height: 28px;
  border-radius: 4px;
  background: var(--rw-surface-subtle);
  border: 1px solid var(--rw-border);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  color: var(--rw-pine);
  font-size: 15px;
}

.rw-gs-row[aria-selected='true'] .rw-gs-ic-box {
  background: var(--rw-surface);
  border-color: var(--rw-pine-border);
}

.rw-gs-text {
  flex: 1;
  min-width: 0;
}

.rw-gs-title {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
  color: var(--rw-text);
}

.rw-gs-text small {
  display: block;
  font-size: 11.5px;
  color: var(--rw-text-muted);
  margin-top: 1px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rw-gs-badge {
  display: inline-flex;
  align-items: center;
  height: 16px;
  padding: 0 5px;
  border-radius: 3px;
  background: var(--rw-pine-bg);
  border: 1px solid var(--rw-pine-border);
  color: var(--rw-pine);
  font-style: normal;
  font-size: 10px;
  font-weight: 700;
}

.rw-gs-tag {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 3px;
  background: var(--rw-surface-subtle);
  border: 1px solid var(--rw-border);
  color: var(--rw-text-2);
  font-size: 11px;
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.rw-gs-arrow {
  flex-shrink: 0;
  font-size: 14px;
  color: var(--rw-text-muted);
  opacity: 0;
  transition: opacity 110ms ease;
}

.rw-gs-row[aria-selected='true'] .rw-gs-arrow {
  opacity: 1;
  color: var(--rw-pine);
}

.rw-gs-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 26px 12px;
  color: var(--rw-text-muted);
  font-size: 13px;
}

.rw-gs-empty i {
  font-size: 22px;
}

.rw-gs-foot {
  padding: 7px 12px;
  background: var(--rw-banner);
  border-top: 1px solid var(--rw-border);
  font-size: 11px;
  color: var(--rw-text-muted);
}

.rw-gs-drop-enter-active,
.rw-gs-drop-leave-active {
  transition: opacity 120ms ease, transform 140ms ease;
}

.rw-gs-drop-enter-from,
.rw-gs-drop-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}

@media (max-width: 960px) {
  .rw-gs-field kbd {
    display: none;
  }
}
</style>
