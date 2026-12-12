import { createRouter, createWebHistory, type RouteLocationNormalized, type RouteRecordRaw } from 'vue-router'
import { watch } from 'vue'
import { doneProgress, startProgress } from '@/utils/progress'
import { createRoutePreloader } from './preload'
import { mobileAliases } from './mobile'
import { beginRouteNavigation, endRouteNavigation, isSameNavigation, navigationPending } from '@/utils/navigation'
import { hasTenantPermission, loadTenantPermissionContext, loadInstancePermissionContext, type TenantPermission } from '@/utils/tenantPermissions'
import { sessionExpired } from '@/utils/session'
import { createAuthenticationGuard } from './authGuard'

const layout = () => import('@/layouts/ShellHost.vue')

const children: RouteRecordRaw[] = [
  { path: 'about/author', meta: { title: '关于 Oci-Start', titleKey: 'headerVersion.about' }, component: () => import('@/views/common/AboutView.vue') },
  { path: 'boot/dashboard', meta: { title: '系统资源监控', id: 'api-dashboard' }, component: () => import('@/views/dashboard/DashboardView.vue') },
  { path: 'resource/list', meta: { title: 'OCI 区域管理', id: 'api-records' }, component: () => import('@/views/regions/RegionsView.vue') },
  { path: 'tenants/list', meta: { title: 'OCI 租户管理', id: 'api-management' }, component: () => import('@/views/tenants/TenantsView.vue') },
  { path: 'redwood/tenant/:id', meta: { title: '租户工作台', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodTenantDetailView.vue') },
  { path: 'redwood/instance/:id', meta: { title: '实例详情', id: 'api-ociMachineList' }, component: () => import('@/skins/oci-redwood/views/RedwoodInstanceDetailView.vue') },
  { path: 'redwood/billing/invoices', meta: { title: '付款与发票', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodBillingInvoicesView.vue') },
  { path: 'redwood/billing/credits', meta: { title: '我的赠金', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodBillingCreditsView.vue') },
  { path: 'redwood/network', meta: { title: '网络管理', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodNetworkView.vue') },
  { path: 'redwood/block-storage', meta: { title: '块存储与快照', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodBlockStorageView.vue') },
  { path: 'redwood/container-registry', meta: { title: '容器镜像仓库', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodContainerRegistryView.vue') },
  { path: 'redwood/nlb', meta: { title: '网络负载均衡器', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodNlbView.vue') },
  { path: 'redwood/monitoring', meta: { title: '云监控与告警', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodMonitoringView.vue') },
  { path: 'redwood/announcements', meta: { title: '公告管理', id: 'api-management' }, component: () => import('@/skins/oci-redwood/views/RedwoodAnnouncementsView.vue') },
  { path: 'tenants/regionList', meta: { title: '区域列表', id: 'api-management' }, component: () => import('@/views/tenants/TenantRegionsView.vue') },
  { path: 'tenants/auditPage', meta: { title: '审计日志', id: 'api-management' }, component: () => import('@/views/tenants/TenantAuditView.vue') },
  { path: 'tenants/users', meta: { title: '用户与安全', id: 'api-management' }, component: () => import('@/views/tenants/TenantIdentityView.vue') },
  { path: 'tenants/regionSubList', meta: { title: '区域订阅', id: 'api-management' }, component: () => import('@/views/tenants/RegionSubView.vue') },
  { path: 'tenants/addSpeed', meta: { title: 'API 导入', id: 'api-management' }, component: () => import('@/views/tenants/TenantImportView.vue') },
  { path: 'tenants/bootPage', meta: { title: '添加开机', id: 'api-fullBootList' }, component: () => import('@/views/boot/AddBootView.vue') },
  { path: 'tenants/gcpBootPage', meta: { title: 'GCP 开机', id: 'api-ociBootList' }, component: () => import('@/views/boot/GcpAddBootView.vue') },
  { path: 'tenants/bootList', meta: { title: '开机任务', id: 'api-fullBootList' }, component: () => import('@/views/boot/BootListView.vue') },
  { path: 'oci/list', meta: { title: 'OCI 实例列表', id: 'api-ociMachineList' }, component: () => import('@/views/instances/InstancesView.vue') },
  { path: 'email/management', meta: { title: 'OCI 邮箱服务', id: 'oci-email-management' }, component: () => import('@/views/email/EmailView.vue') },
  { path: 'oci/storage/page', meta: { title: '对象存储', id: 'oci-object-storage' }, component: () => import('@/views/storage/StorageView.vue') },
  { path: 'boot/fullBootList', meta: { title: 'OCI 开机管理', id: 'api-fullBootList' }, component: () => import('@/views/boot/BootListView.vue') },
  { path: 'system/ai/models', meta: { title: 'OCI AI 管理', id: 'ai-models' }, component: () => import('@/views/ai/AiModelsView.vue') },
  { path: 'oci/health-guard', meta: { title: 'OCI 体检与预算', titleKey: 'nav.healthGuard', id: 'oci-health-guard' }, component: () => import('@/views/governance/OciHealthGuardView.vue') },
  { path: 'oci/security-events', meta: { title: 'OCI 安全与事件', titleKey: 'nav.securityEvents', id: 'oci-security-events' }, component: () => import('@/views/governance/OciSecurityEventsView.vue') },
  { path: 'oci/ops-tools', meta: { title: 'OCI 运维工具', titleKey: 'nav.opsTools', id: 'oci-ops-tools' }, component: () => import('@/views/governance/OciOpsToolsView.vue') },
  { path: 'oci/cloud-services', meta: { title: 'OCI 云服务扩展', titleKey: 'nav.cloudServices', id: 'oci-cloud-services' }, component: () => import('@/views/governance/OciCloudServicesView.vue') },
  { path: 'delayTest', meta: { title: 'OCI延迟测试', id: 'api-delayTest' }, component: () => import('@/views/tools/SpeedTestView.vue') },
  { path: 'system/openLogs', meta: { title: '开机日志', id: 'api-openLog' }, component: () => import('@/views/logs/OpenLogsView.vue') },
  { path: 'other/instances/list', meta: { title: 'GCP 实例', id: 'api-ociBootList' }, component: () => import('@/views/gcp/GcpInstancesView.vue') },
  { path: 'azure/vms', meta: { title: 'Azure 虚拟机' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'azure/resources', meta: { title: 'Azure 资源组' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'azure/storage', meta: { title: 'Azure 存储' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'azure/networks', meta: { title: 'Azure 网络' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'aws/ec2', meta: { title: 'EC2' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'aws/s3', meta: { title: 'S3' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'aws/lambda', meta: { title: 'Lambda' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'aws/rds', meta: { title: 'RDS' }, component: () => import('@/views/common/ComingSoonView.vue') },
  { path: 'system/domainSettings', meta: { title: '密钥配置', id: 'domain-settings' }, component: () => import('@/views/settings/DomainSettingsView.vue') },
  { path: 'dns/cloudflare', meta: { title: 'CF 管理', id: 'cloudflare-servers' }, component: () => import('@/views/dns/CloudflareView.vue') },
  { path: 'dns/edgeone', meta: { title: 'EO 管理', id: 'edgeOne-servers' }, component: () => import('@/views/dns/EdgeOneView.vue') },
  {
    path: 'ssl/nginx/management',
    redirect: to => {
      const tab = Array.isArray(to.query.tab) ? to.query.tab[0] : to.query.tab
      const map: Record<string, string> = {
        sites: '/ssl/nginx/sites',
        certs: '/ssl/nginx/certs',
        streams: '/ssl/nginx/streams',
        service: '/ssl/nginx/service',
      }
      const query = { ...to.query }
      delete query.tab
      return { path: (typeof tab === 'string' && map[tab]) || '/ssl/nginx/sites', query }
    },
  },
  { path: 'ssl/nginx/sites', meta: { title: '站点管理', titleKey: 'nav.nginxSites', id: 'nginx-sites' }, props: { tab: 'sites' }, component: () => import('@/views/nginx/NginxView.vue') },
  { path: 'ssl/nginx/certs', meta: { title: 'SSL 证书', titleKey: 'nav.nginxCerts', id: 'nginx-certs' }, props: { tab: 'certs' }, component: () => import('@/views/nginx/NginxView.vue') },
  { path: 'ssl/nginx/streams', meta: { title: '端口转发', titleKey: 'nav.nginxStreams', id: 'nginx-streams' }, props: { tab: 'streams' }, component: () => import('@/views/nginx/NginxView.vue') },
  { path: 'ssl/nginx/service', meta: { title: '服务与配置', titleKey: 'nav.nginxService', id: 'nginx-service' }, props: { tab: 'service' }, component: () => import('@/views/nginx/NginxView.vue') },
  { path: 'vps/instances/list', meta: { title: '资源管理', id: 'vps-instances' }, component: () => import('@/views/vps/VpsListView.vue') },
  {
    path: 'system/ipSettings',
    meta: { title: '网络质量', id: 'ip-settings' },
    redirect: to => ({
      path: '/vps/instances/list',
      query: { tab: to.query.instanceId ? 'analytics' : 'tasks', ...to.query },
    }),
  },
  { path: 'system/logs', meta: { title: '系统日志', id: 'api-logs' }, component: () => import('@/views/logs/SysLogView.vue') },
  { path: 'system/auditLogs', meta: { title: '审计日志', id: 'system-auditLogs' }, component: () => import('@/views/logs/AuditLogsView.vue') },
  { path: 'system/settings', meta: { title: '安全管理', id: 'api-settings' }, component: () => import('@/views/settings/SecuritySettingsView.vue') },
  { path: 'system/ip-bans', meta: { title: '封禁管理', titleKey: 'ipBans.title', id: 'system-ip-bans' }, component: () => import('@/views/settings/IpBansView.vue') },
  { path: 'vpnProxy/page', meta: { title: '代理配置', id: 'vpnProxy-management' }, component: () => import('@/views/vpn/VpnProxyView.vue') },
  { path: 'system/notifySettings', meta: { title: '通知管理', id: 'api-notifySettings' }, component: () => import('@/views/settings/NotifySettingsView.vue') },
  { path: 'system/memPage', meta: { title: '笔记管理', id: 'api-memPage' }, component: () => import('@/views/tools/MemoView.vue') },
  { path: 'migration/migPage', meta: { title: '数据迁移', id: 'api-migPage' }, component: () => import('@/views/tools/MigrationView.vue') },
  { path: 'mfa/page', meta: { title: 'MFA 备份', id: 'api-mfa' }, component: () => import('@/views/tools/MfaView.vue') },
  { path: 'system/apiTokens', meta: { title: 'Token 配置', id: 'api-tokens' }, component: () => import('@/views/settings/ApiTokensView.vue') },
  { path: 'system/apiDocs', meta: { title: 'API 文档', titleKey: 'nav.apiDocs', id: 'api-docs' }, component: () => import('@/views/settings/ApiDocsView.vue') },
  { path: 'oci/terminal', meta: { title: 'SSH 终端', id: 'api-ociMachineList' }, component: () => import('@/views/terminal/SshTerminalView.vue') },
  { path: 'ssh/terminal', meta: { title: 'SSH 终端' }, component: () => import('@/views/terminal/SshTerminalView.vue') },
  { path: 'oci/sysHelp', meta: { title: '系统救援' }, component: () => import('@/views/terminal/RescueView.vue') },
  { path: 'oci/metricsPage', meta: { title: '监控' }, component: () => import('@/views/monitor/MetricsView.vue') },
  { path: 'instanceDetail/bootList', meta: { title: '租户实例', id: 'api-management' }, component: () => import('@/views/instances/TenantInstancesView.vue') },
  { path: 'cost/costPage', meta: { title: '费用' }, component: () => import('@/views/cost/CostView.vue') },
  { path: 'monitor/homePage', meta: { title: '流量监控' }, component: () => import('@/views/monitor/TrafficView.vue') },
  { path: 'oci/vnic/manage', meta: { title: '网络管理' }, component: () => import('@/views/network/VnicView.vue') },
  { path: 'oci/console/terminal/:instanceId?', meta: { title: '控制台' }, component: () => import('@/views/terminal/ConsoleView.vue') },
  { path: 'ai/chat', meta: { title: 'AI 对话' }, component: () => import('@/views/ai/ChatView.vue') },
  { path: 'm/ai', meta: { title: 'Telegram AI', titleKey: 'notificationSettings.ai.title', canonicalPath: '/system/notifySettings' }, component: () => import('@/views/settings/MobileTelegramAiView.vue') },
  ...([
    ['user-mgr', 'users'], ['disk-info', 'volumes'], ['security-rules', 'security'], ['storage-instances', 'mysql'],
  ] as const).map(([path, tool]): RouteRecordRaw => ({
    path: `m/${path}`,
    meta: { titleKey: `mobileTenantTools.tools.${tool}`, canonicalPath: '/tenants/list', mobileTenantTool: tool },
    props: { tool },
    component: () => import('@/views/tenants/MobileTenantToolsView.vue'),
  })),
]

for (const child of children) {
  child.meta = { canonicalPath: `/${child.path}`, ...child.meta }
  if (mobileAliases[child.path]) child.alias = mobileAliases[child.path]
}

const router = createRouter({
  history: createWebHistory('/'),
  routes: [
    { path: '/login', alias: '/m/login', meta: { public: true }, component: () => import('@/views/auth/LoginView.vue') },
    { path: '/vault-unlock', redirect: '/login' },
    { path: '/forbidden', meta: { public: true }, component: () => import('@/views/auth/ForbiddenView.vue') },
    { path: '/m', redirect: to => ({ path: '/m/tenants', query: to.query }) },
    { path: '/m/sysHelp', redirect: '/m/instances' },
    { path: '/index', redirect: '/boot/dashboard' },
    {
      path: '/',
      component: layout,
      redirect: '/boot/dashboard',
      children,
    },
    { path: '/main', redirect: (to) => ({ path: String(to.query.path || '/boot/dashboard'), query: {} }) },
    { path: '/index.html', redirect: '/boot/dashboard' },
  ],
})

export const routePreloader = createRoutePreloader(router)
watch(navigationPending, value => routePreloader.navigationPending(value), { immediate: true, flush: 'sync' })
let progressOwner: RouteLocationNormalized | null = null
let permissionGuardController: AbortController | undefined
const authenticate = createAuthenticationGuard()

router.beforeEach(async to => {
  permissionGuardController?.abort()
  if (to.matched.some(record => record.path === '/oci/sysHelp') && window.matchMedia('(max-width: 760px)').matches) {
    return { path: '/m/instances', replace: true }
  }
  beginRouteNavigation(to)
  // Guard redirects need not settle the previous target through afterEach.
  if (progressOwner) doneProgress()
  progressOwner = to
  startProgress()
  return authenticate(to)
})
// Resolve local authorization before a deep-linked page starts its cloud requests.
const tenantRoutePermissions: Record<string, TenantPermission> = {
  '/tenants/auditPage': 'AUDIT_READ',
  '/tenants/users': 'USER_READ',
  '/tenants/regionSubList': 'REGION_SUBSCRIBE',
  '/tenants/bootPage': 'INSTANCE_CREATE',
  '/tenants/bootList': 'INSTANCE_CREATE',
  '/boot/fullBootList': 'INSTANCE_CREATE',
  '/cost/costPage': 'COST_READ',
  '/redwood/billing/invoices': 'COST_READ',
  '/redwood/billing/credits': 'COST_READ',
  '/redwood/network': 'BASIC_READ',
  '/redwood/block-storage': 'BASIC_READ',
  '/redwood/announcements': 'BASIC_READ',
  '/oci/health-guard': 'BASIC_READ',
  '/oci/security-events': 'BASIC_READ',
  '/oci/ops-tools': 'BASIC_READ',
  '/oci/cloud-services': 'BASIC_READ',
  '/monitor/homePage': 'TRAFFIC_READ',
}
const instanceRoutePermissions: Record<string, TenantPermission> = {
  '/oci/terminal': 'INSTANCE_REINSTALL',
  '/ssh/terminal': 'INSTANCE_REINSTALL',
  '/oci/sysHelp': 'INSTANCE_REINSTALL',
  '/oci/console/terminal/:instanceId?': 'INSTANCE_REINSTALL',
  '/oci/vnic/manage': 'NETWORK_MANAGE',
}
router.beforeResolve(async to => {
  const path = String(to.meta.canonicalPath || to.path)
  const tenantPermission = tenantRoutePermissions[path]
  const instancePermission = instanceRoutePermissions[path]
  const permission = tenantPermission || instancePermission
  const id = tenantPermission ? to.query.tenantId : to.params.instanceId || to.query.instanceId
  if (!permission || typeof id !== 'string' || !id) return true
  const active = new AbortController()
  permissionGuardController = active
  try {
    const tenant = tenantPermission
      ? await loadTenantPermissionContext(id, active.signal)
      : await loadInstancePermissionContext(id, active.signal)
    if (active.signal.aborted || sessionExpired.value) return false
    if (tenant.nonOci === true) {
      return ['/oci/terminal', '/ssh/terminal'].includes(path)
        ? true : { path: '/forbidden', query: { reason: 'tenantPermission' }, replace: true }
    }
    if (hasTenantPermission(tenant, permission)) return true
  } catch {
    if (active.signal.aborted || sessionExpired.value) return false
    // Unknown permissions must not mount a page which automatically reads cloud resources.
    return { path: '/forbidden', query: { reason: 'permissionsUnavailable' }, replace: true }
  }
  return { path: '/forbidden', query: { reason: 'tenantPermission' }, replace: true }
})
function finishRouteProgress(to: RouteLocationNormalized) {
  if (!progressOwner || !isSameNavigation(progressOwner, to)) return
  progressOwner = null
  doneProgress()
}
router.afterEach((to, _from, failure) => {
  finishRouteProgress(to)
  void endRouteNavigation(to, !!failure)
})
router.onError((error, to) => {
  finishRouteProgress(to)
  void endRouteNavigation(to, true, error)
})

export default router
