import AppKit
import SwiftUI

enum FeatureRouter {

    static func makeViewController(
        for nav: NavID,
        session: AppSession,
        navigation: NavigationState
    ) -> NSViewController {
        let item = NavigationCatalog.item(for: nav)

        let scope = navigation.workspaceScope
        let content: AnyView
        switch nav {
        case .dashboard: content = AnyView(DashboardView())
        case .regions: content = AnyView(RegionsView())
        case .speedTest: content = AnyView(SpeedTestView())
        case .tenants, .gcpAccounts: content = AnyView(TenantsView())
        case .ai: content = AnyView(AiModelsView())
        case .vpsList: content = AnyView(VpsListView())
        case .aiChat: content = AnyView(AiChatView())
        case .instances: content = AnyView(InstancesView())
        case .email: content = AnyView(EmailView())
        case .storage: content = AnyView(StorageView())
        case .boot: content = AnyView(BootView())
        case .openLogs: content = AnyView(OpenLogsView())
        case .ipQuality: content = AnyView(IpQualityView())
        case .auditLogs: content = AnyView(AuditLogsView())
        case .systemLogs: content = AnyView(SystemLogsView())
        case .settings, .securityOnboarding: content = AnyView(SecuritySettingsView())
        case .proxyConfig: content = AnyView(ProxyConfigView())
        case .notify: content = AnyView(NotifyView())
        case .memo: content = AnyView(MemoView())
        case .migration: content = AnyView(MigrationView())
        case .mfa: content = AnyView(MfaBackupView())
        case .apiTokens: content = AnyView(ApiTokensView())
        case .keyConfig: content = AnyView(KeyConfigView())
        case .cloudflare: content = AnyView(CloudflareView())
        case .edgeOne: content = AnyView(EdgeOneView())
        case .gcpInstances: content = AnyView(GcpInstancesView())
        case .azureVms, .azureResources, .azureStorage, .azureNetworks, .awsEc2, .awsS3, .awsLambda, .awsRds:
            content = AnyView(CloudComingSoonView(title: item?.title ?? nav.rawValue))
        case .tenantDetail: content = resource(.tenant, scope: scope)
        case .invoices: content = resource(.invoices, scope: scope)
        case .credits: content = resource(.credits, scope: scope)
        case .network: content = resource(.network, scope: scope)
        case .blockStorage: content = resource(.blockStorage, scope: scope)
        case .registry: content = resource(.registry, scope: scope)
        case .nlb: content = resource(.nlb, scope: scope)
        case .monitoring: content = resource(.monitoring, scope: scope)
        case .announcements: content = resource(.announcements, scope: scope)
        case .tenantCreateBoot, .tenantRegions, .tenantCost, .tenantUsers, .tenantSubscriptions, .tenantAudit, .tenantTraffic, .tenantManage:
            content = AnyView(TenantWorkspacePage(nav: nav, tenantID: scope?.effectiveTenantId))
        case .instanceMetrics: content = AnyView(ProbeMetricsView())
        case .instanceDetail:
            content = AnyView(RedwoodResourcesView(page: .instance, tenantID: navigation.detailTenantID,
                                                  instanceID: navigation.detailInstanceID))
        case .healthGuard: content = AnyView(GovernanceView(workspace: .health))
        case .securityEvents: content = AnyView(GovernanceView(workspace: .security))
        case .opsTools: content = AnyView(GovernanceView(workspace: .operations))
        case .cloudServices: content = AnyView(GovernanceView(workspace: .services))
        case .nginxSites: content = AnyView(NginxWorkspaceView(page: .sites))
        case .nginxCertificates: content = AnyView(NginxWorkspaceView(page: .certificates))
        case .nginxStreams: content = AnyView(NginxWorkspaceView(page: .streams))
        case .nginxService: content = AnyView(NginxWorkspaceView(page: .service))
        case .ipBans: content = AnyView(SystemWorkspaceView(page: .ipBans))
        case .apiDocs: content = AnyView(SystemWorkspaceView(page: .apiDocs))
        case .author: content = AnyView(SystemWorkspaceView(page: .author))
        case .sysHelp: content = AnyView(SystemWorkspaceView(page: .sysHelp))
        }
        let root = content.environmentObject(session)
            .environmentObject(navigation)
            .environmentObject(AppearanceController.shared)
            .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)

        let host = NSHostingController(rootView: root)
        host.title = item?.title ?? nav.rawValue
        host.view.translatesAutoresizingMaskIntoConstraints = true
        host.view.autoresizingMask = [.width, .height]
        return host
    }

    private static func resource(_ page: RedwoodResourcePage, scope: PendingTenantListFilter?) -> AnyView {
        AnyView(RedwoodResourcesView(page: page, tenantID: scope?.parentTenantId,
                                    region: scope?.effectiveTenantId))
    }
}
