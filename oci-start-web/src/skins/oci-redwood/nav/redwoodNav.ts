import type { RouteLocationRaw } from 'vue-router'

export interface RedwoodNavItem {
  id: string
  href: string
  labelKey: string
  icon: string
  badge?: string
  /** Optional tab query value when href targets /redwood/tenant */
  tabParam?: 'info' | 'manage'
  /** Whether navigating in single-account mode should carry tenantId & cloudType=1 */
  scopedTenantQuery?: boolean
  /** Whether route requires a specific tenantId to function (prompts if none chosen) */
  requiresTenant?: boolean
  /** Optional modal action instead of router navigation */
  action?: 'security-onboarding'
}

export interface RedwoodNavGroup {
  id: string
  labelKey: string
  items: RedwoodNavItem[]
}

export interface RedwoodMegaCategory {
  id: string
  labelKey: string
  descKey: string
  icon: string
  items: RedwoodNavItem[]
}

export const PLATFORM_PATHS = new Set<string>([
  '/vps/instances/list',
  '/delayTest',
  '/system/ipSettings',
  '/system/domainSettings',
  '/dns/cloudflare',
  '/dns/edgeone',
  '/ssl/nginx/sites',
  '/ssl/nginx/certs',
  '/ssl/nginx/streams',
  '/ssl/nginx/service',
  '/ssl/nginx/management',
  '/system/logs',
  '/system/auditLogs',
  '/system/settings',
  '/system/ip-bans',
  '/vpnProxy/page',
  '/system/notifySettings',
  '/system/memPage',
  '/migration/migPage',
  '/mfa/page',
  '/system/apiTokens',
  '/system/apiDocs',
])

export function isPlatformPath(canonicalPath: string): boolean {
  return PLATFORM_PATHS.has(canonicalPath) || canonicalPath.startsWith('/ssl/nginx/')
}

export function isRedwoodTenantPath(path: string): boolean {
  return path === '/redwood/tenant' || path.startsWith('/redwood/tenant/')
}

export function isRedwoodInstancePath(path: string): boolean {
  return path === '/redwood/instance' || path.startsWith('/redwood/instance/')
}

/** Tenant governance routes that share the official OCI Redwood horizontal underline tab bar (account-level only) */
export const TENANT_TAB_ITEMS: RedwoodNavItem[] = [
  { id: 'tab-info', href: '/redwood/tenant', tabParam: 'info', labelKey: 'redwood.tenantDetail.tabInfo', icon: 'i-mdi-domain', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-regions', href: '/tenants/regionList', labelKey: 'redwood.nav.tenantWorkspace', icon: 'i-mdi-map-marker-radius-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-subs', href: '/tenants/regionSubList', labelKey: 'redwood.nav.tenantSubs', icon: 'i-mdi-earth', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-iam', href: '/tenants/users', labelKey: 'redwood.nav.tenantIam', icon: 'i-mdi-account-key-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-billing', href: '/cost/costPage', labelKey: 'redwood.nav.tenantBilling', icon: 'i-mdi-wallet-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-health-guard', href: '/oci/health-guard', labelKey: 'redwood.nav.healthGuard', icon: 'i-mdi-shield-check-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-security-events', href: '/oci/security-events', labelKey: 'redwood.nav.securityEvents', icon: 'i-mdi-shield-alert-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-ops-tools', href: '/oci/ops-tools', labelKey: 'redwood.nav.opsTools', icon: 'i-mdi-wrench-clock-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-cloud-services', href: '/oci/cloud-services', labelKey: 'redwood.nav.cloudServices', icon: 'i-mdi-cloud-check-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-invoices', href: '/redwood/billing/invoices', labelKey: 'redwood.nav.tenantInvoices', icon: 'i-mdi-receipt-text-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-credits', href: '/redwood/billing/credits', labelKey: 'redwood.nav.tenantCredits', icon: 'i-mdi-gift-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-audit', href: '/tenants/auditPage', labelKey: 'redwood.nav.tenantAudit', icon: 'i-mdi-text-box-search-outline', scopedTenantQuery: true, requiresTenant: true },
  { id: 'tab-manage', href: '/redwood/tenant', tabParam: 'manage', labelKey: 'redwood.tenantDetail.tabManage', icon: 'i-mdi-tune-vertical', scopedTenantQuery: true, requiresTenant: true },
]

export const TENANT_TAB_PATHS = new Set<string>(TENANT_TAB_ITEMS.map(item => item.href))

export function isTenantTabPath(path: string): boolean {
  return isRedwoodTenantPath(path) || TENANT_TAB_PATHS.has(path)
}

/** Routes that filter cleanly by ?tenantId= when user switches account/region in the topbar */
export const TENANT_SCOPED_PATHS = new Set<string>([
  '/oci/list',
  '/boot/fullBootList',
  '/tenants/bootList',
  '/tenants/regionList',
  '/cost/costPage',
  '/oci/health-guard',
  '/oci/security-events',
  '/oci/ops-tools',
  '/oci/cloud-services',
  '/redwood/billing/invoices',
  '/redwood/billing/credits',
  '/redwood/network',
  '/redwood/nlb',
  '/redwood/block-storage',
  '/redwood/container-registry',
  '/redwood/monitoring',
  '/redwood/announcements',
  '/tenants/users',
  '/tenants/regionSubList',
  '/monitor/homePage',
  '/tenants/auditPage',
  '/oci/storage/page',
  '/email/management',
  '/system/ai/models',
])

export const FLEET_NAV_ITEMS: RedwoodNavItem[] = [
  { id: 'fleet-monitor', href: '/boot/dashboard', labelKey: 'redwood.nav.fleetMonitor', icon: 'i-mdi-view-dashboard-outline' },
  { id: 'fleet-tenants', href: '/tenants/list', labelKey: 'redwood.nav.fleetTenants', icon: 'i-mdi-account-group-outline' },
  { id: 'fleet-instances', href: '/oci/list', labelKey: 'redwood.nav.fleetInstances', icon: 'i-mdi-server' },
  { id: 'fleet-boot', href: '/boot/fullBootList', labelKey: 'redwood.nav.fleetBoot', icon: 'i-mdi-play-circle-outline' },
  { id: 'fleet-regions', href: '/resource/list', labelKey: 'redwood.nav.fleetRegions', icon: 'i-mdi-earth' },
]

export const SINGLE_ACCOUNT_GROUPS: RedwoodNavGroup[] = [
  {
    id: 'governance',
    labelKey: 'redwood.singleGroups.governance',
    items: [
      { id: 'sa-tenant-info', href: '/redwood/tenant', tabParam: 'info', labelKey: 'redwood.tenantDetail.tabInfo', icon: 'i-mdi-domain', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-regions', href: '/tenants/regionList', labelKey: 'redwood.nav.tenantWorkspace', icon: 'i-mdi-map-marker-radius-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-billing', href: '/cost/costPage', labelKey: 'redwood.nav.tenantBilling', icon: 'i-mdi-wallet-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-health-guard', href: '/oci/health-guard', labelKey: 'redwood.nav.healthGuard', icon: 'i-mdi-shield-check-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-security-events', href: '/oci/security-events', labelKey: 'redwood.nav.securityEvents', icon: 'i-mdi-shield-alert-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-ops-tools', href: '/oci/ops-tools', labelKey: 'redwood.nav.opsTools', icon: 'i-mdi-wrench-clock-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-cloud-services', href: '/oci/cloud-services', labelKey: 'redwood.nav.cloudServices', icon: 'i-mdi-cloud-check-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-invoices', href: '/redwood/billing/invoices', labelKey: 'redwood.nav.tenantInvoices', icon: 'i-mdi-receipt-text-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-credits', href: '/redwood/billing/credits', labelKey: 'redwood.nav.tenantCredits', icon: 'i-mdi-gift-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-iam', href: '/tenants/users', labelKey: 'redwood.nav.tenantIam', icon: 'i-mdi-account-key-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-subs', href: '/tenants/regionSubList', labelKey: 'redwood.nav.tenantSubs', icon: 'i-mdi-earth', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-audit', href: '/tenants/auditPage', labelKey: 'redwood.nav.tenantAudit', icon: 'i-mdi-text-box-search-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-tenant-manage', href: '/redwood/tenant', tabParam: 'manage', labelKey: 'redwood.tenantDetail.tabManage', icon: 'i-mdi-tune-vertical', scopedTenantQuery: true, requiresTenant: true },
    ],
  },
  {
    id: 'compute',
    labelKey: 'redwood.singleGroups.compute',
    items: [
      { id: 'sa-instances', href: '/oci/list', labelKey: 'redwood.nav.computeInstances', icon: 'i-mdi-server', scopedTenantQuery: true },
      { id: 'sa-boot', href: '/boot/fullBootList', labelKey: 'redwood.nav.computeBoot', icon: 'i-mdi-play-circle-outline', scopedTenantQuery: true },
      { id: 'sa-openlogs', href: '/system/openLogs', labelKey: 'redwood.nav.computeOpenLogs', icon: 'i-mdi-file-document-outline' },
    ],
  },
  {
    id: 'storage',
    labelKey: 'redwood.singleGroups.storage',
    items: [
      { id: 'sa-block-storage', href: '/redwood/block-storage', labelKey: 'redwood.nav.blockStorage', icon: 'i-mdi-harddisk', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-storage', href: '/oci/storage/page', labelKey: 'redwood.nav.storageBuckets', icon: 'i-mdi-database-outline', scopedTenantQuery: true },
      { id: 'sa-container-registry', href: '/redwood/container-registry', labelKey: 'redwood.nav.containerRegistry', icon: 'i-mdi-docker', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-email', href: '/email/management', labelKey: 'redwood.nav.emailService', icon: 'i-mdi-email-outline', scopedTenantQuery: true },
      { id: 'sa-ai', href: '/system/ai/models', labelKey: 'redwood.nav.aiModels', icon: 'i-mdi-brain', scopedTenantQuery: true },
    ],
  },
  {
    id: 'network',
    labelKey: 'redwood.singleGroups.network',
    items: [
      { id: 'sa-network', href: '/redwood/network', labelKey: 'redwood.nav.tenantNetwork', icon: 'i-mdi-lan', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-nlb', href: '/redwood/nlb', labelKey: 'redwood.nav.networkLoadBalancer', icon: 'i-mdi-scale-balance', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-monitoring', href: '/redwood/monitoring', labelKey: 'redwood.nav.cloudMonitoring', icon: 'i-mdi-bell-ring-outline', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-traffic', href: '/monitor/homePage', labelKey: 'redwood.nav.tenantTraffic', icon: 'i-mdi-chart-bar', scopedTenantQuery: true, requiresTenant: true },
      { id: 'sa-metrics', href: '/oci/metricsPage', labelKey: 'redwood.nav.metricsMonitor', icon: 'i-mdi-chart-line' },
    ],
  },
]

export const PLATFORM_OPS_GROUPS: RedwoodNavGroup[] = [
  {
    id: 'vps',
    labelKey: 'redwood.opsGroups.vps',
    items: [
      { id: 'ops-vps', href: '/vps/instances/list', labelKey: 'nav.vpsList', icon: 'i-mdi-format-list-bulleted' },
      { id: 'ops-delay-test', href: '/delayTest', labelKey: 'redwood.nav.delayTest', icon: 'i-mdi-speedometer' },
    ],
  },
  {
    id: 'dns',
    labelKey: 'redwood.opsGroups.dns',
    items: [
      { id: 'ops-domain-key', href: '/system/domainSettings', labelKey: 'nav.keyConfig', icon: 'i-mdi-key-outline' },
      { id: 'ops-cf', href: '/dns/cloudflare', labelKey: 'nav.cf', icon: 'i-mdi-earth' },
      { id: 'ops-eo', href: '/dns/edgeone', labelKey: 'nav.eo', icon: 'i-mdi-earth' },
      { id: 'ops-ng-sites', href: '/ssl/nginx/sites', labelKey: 'nav.nginxSites', icon: 'i-mdi-web', badge: 'Beta' },
    ],
  },
  {
    id: 'system',
    labelKey: 'redwood.opsGroups.system',
    items: [
      { id: 'ops-security-onboarding', href: '#security-onboarding', labelKey: 'securitySettings.onboarding.navLabel', icon: 'i-mdi-shield-check-outline', action: 'security-onboarding' },
      { id: 'ops-logs', href: '/system/logs', labelKey: 'nav.logs', icon: 'i-mdi-file-document-outline' },
      { id: 'ops-audit', href: '/system/auditLogs', labelKey: 'header.auditLogs', icon: 'i-mdi-shield-check-outline' },
      { id: 'ops-security', href: '/system/settings', labelKey: 'nav.security', icon: 'i-mdi-tune' },
      { id: 'ops-ipbans', href: '/system/ip-bans', labelKey: 'nav.ipBans', icon: 'i-mdi-shield-lock-outline' },
      { id: 'ops-vpn', href: '/vpnProxy/page', labelKey: 'nav.proxyConfig', icon: 'i-mdi-swap-horizontal' },
    ],
  },
  {
    id: 'tools',
    labelKey: 'redwood.opsGroups.tools',
    items: [
      { id: 'ops-notify', href: '/system/notifySettings', labelKey: 'nav.notify', icon: 'i-mdi-bell-outline' },
      { id: 'ops-memo', href: '/system/memPage', labelKey: 'nav.notes', icon: 'i-mdi-notebook-outline' },
      { id: 'ops-mig', href: '/migration/migPage', labelKey: 'nav.migration', icon: 'i-mdi-database-sync-outline' },
      { id: 'ops-mfa', href: '/mfa/page', labelKey: 'nav.mfa', icon: 'i-mdi-cellphone-key' },
    ],
  },
  {
    id: 'dev',
    labelKey: 'redwood.opsGroups.dev',
    items: [
      { id: 'ops-tokens', href: '/system/apiTokens', labelKey: 'nav.token', icon: 'i-mdi-key-outline' },
      { id: 'ops-docs', href: '/system/apiDocs', labelKey: 'nav.apiDocs', icon: 'i-mdi-book-open-variant-outline' },
    ],
  },
]

// The top-bar menus also offer the hardening wizard. Keep the sidebar focused on pages.
export const PLATFORM_SIDEBAR_GROUPS: RedwoodNavGroup[] = PLATFORM_OPS_GROUPS.map(group => ({
  ...group,
  items: group.items.filter(item => item.action !== 'security-onboarding'),
}))

export const MEGA_CATEGORIES: RedwoodMegaCategory[] = [
  {
    id: 'fleet',
    labelKey: 'redwood.megaCats.fleet.label',
    descKey: 'redwood.megaCats.fleet.desc',
    icon: 'i-mdi-account-group-outline',
    items: FLEET_NAV_ITEMS,
  },
  {
    id: 'governance',
    labelKey: 'redwood.megaCats.governance.label',
    descKey: 'redwood.megaCats.governance.desc',
    icon: 'i-mdi-domain',
    items: SINGLE_ACCOUNT_GROUPS[0]!.items,
  },
  {
    id: 'compute',
    labelKey: 'redwood.megaCats.compute.label',
    descKey: 'redwood.megaCats.compute.desc',
    icon: 'i-mdi-server',
    items: SINGLE_ACCOUNT_GROUPS[1]!.items,
  },
  {
    id: 'storage',
    labelKey: 'redwood.megaCats.storage.label',
    descKey: 'redwood.megaCats.storage.desc',
    icon: 'i-mdi-database-outline',
    items: [...SINGLE_ACCOUNT_GROUPS[2]!.items, ...SINGLE_ACCOUNT_GROUPS[3]!.items],
  },
  {
    id: 'platform',
    labelKey: 'redwood.megaCats.platform.label',
    descKey: 'redwood.megaCats.platform.desc',
    icon: 'i-mdi-tune',
    items: PLATFORM_OPS_GROUPS.flatMap(g => g.items),
  },
]

export function buildScopedLocation(
  item: Pick<RedwoodNavItem, 'href' | 'scopedTenantQuery' | 'tabParam'>,
  effectiveTenantId: string,
): RouteLocationRaw {
  if (item.href === '/redwood/tenant') {
    if (effectiveTenantId) {
      return {
        path: `/redwood/tenant/${encodeURIComponent(effectiveTenantId)}`,
        query: { tab: item.tabParam || 'info' },
      }
    }
    return { path: '/tenants/list' }
  }
  if (item.scopedTenantQuery && effectiveTenantId) {
    return {
      path: item.href,
      query: { tenantId: effectiveTenantId, cloudType: '1' },
    }
  }
  return { path: item.href }
}
