import SwiftUI

/// Native counterpart of the Vue console's full-height navigation rail.
struct SidebarView: View {
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    @ObservedObject private var backend = BackendController.shared
    @Environment(\.colorScheme) private var colorScheme
    @State private var hoveredItem: NavID?

    private var dark: Bool { appearance.isShellDark }
    private var collapsed: Bool { navigation.sidebarCollapsed }
    private var selectionInk: Color { Color(hex: AppTheme.sidebarIsLight(dark) ? "00688c" : "6ac3e0") }
    private var searching: Bool { !navigation.searchText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }

    private var platform: Bool { ConsoleNavigation.platformIDs.contains(navigation.selected) }
    private var groups: [ConsoleNavigation.Group] {
        if searching {
            return NavigationCatalog.filtered(search: navigation.searchText, cloudType: session.cloudProvider).map {
                ConsoleNavigation.Group($0.0.title, $0.0.title, $0.1.map(\.nav))
            }
        }
        if platform { return ConsoleNavigation.platform }
        if session.cloudProvider != 1 { return ConsoleNavigation.provider(session.cloudProvider) }
        return navigation.workspaceScope == nil ? [ConsoleNavigation.fleet] : ConsoleNavigation.account
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 4) {
                if !collapsed {
                    Text(language.text("服务导航", "Console Nav")).font(.system(size: 13, weight: .semibold))
                    Spacer()
                }
                Button(action: { navigation.sidebarCollapsed.toggle() }) {
                    Image(systemName: collapsed ? "chevron.right" : "chevron.left")
                        .frame(width: 26, height: 26)
                }.buttonStyle(PlainButtonStyle())
                .accessibilityLabel(language.text("展开或折叠侧栏", "Toggle sidebar"))
            }
            .foregroundColor(AppTheme.sidebarPrimary(dark))
            .padding(.horizontal, collapsed ? 0 : 16).frame(height: 42)
            Divider()
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    if platform || navigation.workspaceScope != nil {
                        Button(action: {
                            if platform { navigation.select(navigation.workspaceScope == nil ? session.cloudLandingPage : .tenantDetail) }
                            else { navigation.openWorkspace(nil, destination: .tenants) }
                        }) {
                            HStack {
                                Image(systemName: "arrow.left")
                                if !collapsed { Text(platform ? language.text("返回云控制台", "Back to Cloud Console") : language.text("返回全部账号", "All Accounts")) }
                            }.padding(8)
                        }.buttonStyle(PlainButtonStyle()).foregroundColor(selectionInk)
                    }
                    if groups.isEmpty && !collapsed { Text(language.text("无匹配菜单", "No matching pages")).font(.caption).padding(12) }
                    ForEach(groups) { group in
                        if !collapsed {
                            Text(group.title).font(.system(size: 12, weight: .semibold))
                                .foregroundColor(AppTheme.sidebarText(dark))
                                .padding(.top, 14).padding(.bottom, 5).padding(.leading, 10)
                        } else { Divider().padding(.vertical, 5) }
                        ForEach(group.pages, id: \.self) { id in
                            if let item = NavigationCatalog.item(for: id) { row(item) }
                        }
                    }
                }
                .padding(.bottom, 16)
                .padding(.horizontal, collapsed ? 16 : 12)
            }
            if !collapsed && !platform && navigation.workspaceScope == nil && session.cloudProvider == 1 {
                Text(language.text("在顶栏选定具体账号，即可切入单账号官方控制台服务布局。", "Choose an account in the top bar to open its cloud console."))
                    .font(.system(size: 12)).foregroundColor(AppTheme.sidebarText(dark)).padding(12)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .background(AppTheme.pageBg(dark)).cornerRadius(4)
                    .overlay(RoundedRectangle(cornerRadius: 4).stroke(AppTheme.border(dark)))
                    .padding(12).help(serverHost)
            } else { footer }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(AppTheme.sidebarBg(dark))
    }

    private func row(_ item: NavigationItem) -> some View {
        let selected = navigation.selected == item.nav
        return Button(action: { navigation.select(item.nav) }) {
            HStack(spacing: 11) {
                Image(systemName: item.systemImage)
                    .font(.system(size: 15, weight: selected ? .semibold : .regular))
                    .frame(width: 20)
                if !collapsed {
                    Text(navigation.workspaceScope == nil && session.cloudProvider == 1 ? item.fleetTitle : item.title)
                        .font(.system(size: AppTheme.bodySize, weight: selected ? .semibold : .regular))
                        .lineLimit(1)
                    Spacer(minLength: 0)
                    if item.nav == .tenants && navigation.workspaceScope == nil, let count = navigation.fleetAccountCount {
                        Text(String(count)).font(.system(size: 11, weight: .semibold)).padding(.horizontal, 5)
                            .foregroundColor(.white).background(selectionInk).cornerRadius(3)
                    }
                }
            }
            .frame(maxWidth: .infinity, alignment: collapsed ? .center : .leading)
            .padding(.horizontal, collapsed ? 0 : 12)
            .frame(height: 35)
            .background(
                RoundedRectangle(cornerRadius: 4)
                    .fill(selected ? AppTheme.mix(selectionInk, fraction: 0.14, with: AppTheme.sidebarBg(dark))
                                  : (hoveredItem == item.nav ? AppTheme.sidebarHover(dark) : .clear))
            )
            .overlay(Rectangle().fill(selected ? selectionInk : Color.clear)
                .frame(width: collapsed ? 2 : 3), alignment: .leading)
            .foregroundColor(selected ? selectionInk : AppTheme.sidebarText(dark))
            .contentShape(Rectangle())
        }
        .buttonStyle(PlainButtonStyle())
        .help(item.title)
        .accessibilityLabel(item.title)
        .onHover { hovering in hoveredItem = hovering ? item.nav : nil }
    }

    private var footer: some View {
        VStack(spacing: 14) {
            Rectangle().fill(AppTheme.sidebarBorder(dark)).frame(height: 1)

            HStack(spacing: 8) {
                Image(systemName: session.isRemoteDeployment ? "network" : "desktopcomputer")
                    .font(.system(size: AppTheme.secondarySize))
                    .frame(width: 20)
                if !collapsed {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(serviceTitle)
                            .font(.system(size: AppTheme.captionSize, weight: .medium))
                        Text(serverHost)
                            .font(.system(size: AppTheme.captionSize))
                            .lineLimit(1)
                            .truncationMode(.middle)
                    }
                    Spacer(minLength: 0)
                }
            }
            .foregroundColor(AppTheme.sidebarText(dark))
            .help("\(serviceTitle) · \(session.serverURL)")

            HStack(spacing: 10) {
                NativeUserAvatar(name: session.username, dark: dark, sidebar: true)
                if !collapsed {
                    VStack(alignment: .leading, spacing: 3) {
                        Text(session.username.isEmpty ? language.text("当前用户", "Current user") : session.username)
                            .font(.system(size: AppTheme.bodySize, weight: .semibold))
                            .foregroundColor(AppTheme.sidebarPrimary(dark))
                            .lineLimit(1)
                        Text(session.cloudProviderName)
                            .font(.system(size: AppTheme.captionSize))
                            .foregroundColor(AppTheme.sidebarText(dark))
                    }
                    Spacer(minLength: 0)
                }
            }
            .help(session.username.isEmpty ? language.text("当前用户", "Current user") : session.username)
        }
        .padding(.horizontal, collapsed ? 21 : 20)
        .padding(.bottom, 20)
    }

    private var serverHost: String {
        URL(string: session.serverURL)?.host ?? session.serverURL
    }

    private var serviceTitle: String {
        if session.isRemoteDeployment { return "远程服务器" }
        switch backend.state {
        case .idle: return "本机服务"
        case .starting: return "本机服务启动中"
        case .ready: return "本机服务已就绪"
        case .failed: return "本机服务异常"
        }
    }
}

/// Shared by the header and sidebar; neutral initials do not imply connection status.
struct NativeUserAvatar: View {
    let name: String
    let dark: Bool
    var sidebar = false

    private var initial: String {
        guard let scalar = name.unicodeScalars.first(where: { CharacterSet.alphanumerics.contains($0) }) else { return "" }
        return String(String(scalar).uppercased().prefix(1))
    }
    private var foreground: Color { sidebar ? AppTheme.sidebarPrimary(dark) : AppTheme.topNavInk }
    var body: some View {
        ZStack {
            Circle().fill(foreground.opacity(sidebar ? 0.10 : 0.14))
            Circle().stroke(foreground.opacity(sidebar ? 0.22 : 0.14), lineWidth: 1)
            if initial.isEmpty {
                Image(systemName: "person").font(.system(size: 16, weight: .regular))
            } else {
                Text(initial).font(.system(size: 16, weight: .semibold))
            }
        }
        .foregroundColor(foreground)
        .frame(width: sidebar ? 36 : 32, height: sidebar ? 36 : 32)
        .accessibilityHidden(true)
    }
}

enum ConsoleNavigation {
    struct Group: Identifiable {
        let chinese: String
        let english: String
        let pages: [NavID]
        var id: String { english }
        var title: String { LanguageManager.shared.text(chinese, english) }
        init(_ chinese: String, _ english: String, _ pages: [NavID]) {
            self.chinese = chinese
            self.english = english
            self.pages = pages
        }
    }

    static let fleet = Group("多账号舰队", "Multi-Account Fleet", [.dashboard, .tenants, .instances, .boot, .regions])
    static let tenantTabs: [NavID] = [.tenantDetail, .tenantRegions, .tenantSubscriptions, .tenantUsers, .tenantCost,
                                      .healthGuard, .securityEvents, .opsTools, .cloudServices, .invoices, .credits, .tenantAudit, .tenantManage]
    static let account = [
        Group("租户与治理", "Tenancy & Governance", [.tenantDetail, .tenantRegions, .tenantCost, .healthGuard, .securityEvents, .opsTools, .cloudServices, .invoices, .credits, .tenantUsers, .tenantSubscriptions, .tenantAudit, .tenantManage]),
        Group("计算", "Compute", [.instances, .boot, .openLogs]),
        Group("存储与服务", "Storage & Services", [.blockStorage, .storage, .registry, .email, .ai]),
        Group("网络与监控", "Networking & Observability", [.network, .nlb, .monitoring, .tenantTraffic, .instanceMetrics, .announcements])
    ]
    static let platform = [
        Group("VPS 与链路", "VPS & Connectivity", [.vpsList, .speedTest, .ipQuality]),
        Group("DNS 与网站", "DNS & Websites", [.keyConfig, .cloudflare, .edgeOne, .nginxSites, .nginxCertificates, .nginxStreams, .nginxService]),
        Group("系统管理", "System Administration", [.systemLogs, .auditLogs, .settings, .securityOnboarding, .ipBans, .proxyConfig]),
        Group("工具", "Tools", [.notify, .memo, .migration, .mfa, .aiChat]),
        Group("开发者", "Developer", [.apiTokens, .apiDocs])
    ]
    static let platformIDs = Set(platform.flatMap(\.pages) + [.author, .sysHelp])
    static let requiresAccount = Set(tenantTabs + [.tenantCreateBoot, .blockStorage, .registry, .network, .nlb, .monitoring, .tenantTraffic, .announcements])
    static func provider(_ type: Int) -> [Group] {
        switch type {
        case 2: return [Group("Google Cloud", "Google Cloud", [.gcpAccounts, .gcpInstances])]
        case 3: return [Group("Azure", "Azure", [.azureVms, .azureResources, .azureStorage, .azureNetworks])]
        case 4: return [Group("AWS", "AWS", [.awsEc2, .awsS3, .awsLambda, .awsRds])]
        default: return [fleet]
        }
    }
}
