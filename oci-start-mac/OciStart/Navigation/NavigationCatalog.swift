import Foundation

/// Single source of menu metadata. Keep aligned with
/// `oci-start-web/src/nav/menu.ts`.
struct NavigationItem: Identifiable, Hashable {
    var id: NavID { nav }
    let nav: NavID
    let chineseTitle: String
    var title: String { LanguageManager.shared.text(chineseTitle, Self.englishTitles[nav] ?? chineseTitle) }
    private static let englishTitles: [NavID: String] = [
        .tenantCreateBoot: "Launch",
        .tenantRegions: "Region workspace",
        .tenantCost: "Cost analysis",
        .tenantUsers: "Users and security",
        .tenantSubscriptions: "Region subscriptions",
        .tenantAudit: "Audit log",
        .tenantTraffic: "Traffic monitoring",
        .instanceMetrics: "Metrics",
        .tenantManage: "Account management",
        .tenantDetail: "Tenancy information",
        .invoices: "Payments and invoices",
        .credits: "My credits",
        .healthGuard: "Health and budgets",
        .securityEvents: "Security and events",
        .opsTools: "Operations tools",
        .cloudServices: "Cloud services",
        .network: "Networking",
        .blockStorage: "Block storage and snapshots",
        .registry: "Container Registry",
        .nlb: "Network load balancers",
        .monitoring: "Monitoring and alarms",
        .announcements: "Announcements",
        .nginxSites: "Sites",
        .nginxCertificates: "SSL certificates",
        .nginxStreams: "Port forwarding",
        .nginxService: "Service and configuration",
        .ipBans: "IP bans",
        .apiDocs: "API documentation",
        .author: "About Oci-Start",
        .instanceDetail: "Instance details",
        .sysHelp: "System rescue",
        .ipQuality: "IP quality",
        .gcpAccounts: "GCP accounts", .gcpInstances: "GCP instances",
        .azureVms: "Azure virtual machines", .azureResources: "Azure resource groups",
        .azureStorage: "Azure storage", .azureNetworks: "Azure networks",
        .awsEc2: "Amazon EC2", .awsS3: "Amazon S3", .awsLambda: "AWS Lambda", .awsRds: "Amazon RDS",
        .dashboard: "System monitor", .regions: "OCI Regions", .tenants: "OCI Tenants",
        .instances: "OCI Instances", .email: "OCI Email", .storage: "OCI Object Storage",
        .boot: "OCI Boot", .ai: "OCI AI", .speedTest: "OCI Latency Test",
        .openLogs: "OCI boot logs", .keyConfig: "Key config", .cloudflare: "Cloudflare",
        .edgeOne: "EdgeOne", .vpsList: "Instances", .systemLogs: "System logs",
        .securityOnboarding: "Security hardening guide", .settings: "Security", .proxyConfig: "Proxy config", .notify: "Notifications",
        .memo: "Memos", .migration: "Migration", .mfa: "MFA backup", .apiTokens: "API tokens",
        .aiChat: "AI chat", .auditLogs: "Audit logs"
    ]
    var fleetTitle: String {
        switch nav {
        case .dashboard: return LanguageManager.shared.text("系统监控", "System monitoring")
        case .tenants: return LanguageManager.shared.text("租户管理", "Tenancies")
        case .instances: return LanguageManager.shared.text("实例列表", "Instances")
        case .boot: return LanguageManager.shared.text("开机任务", "Launch tasks")
        case .regions: return LanguageManager.shared.text("区域地图", "Region map")
        default: return title
        }
    }
    let systemImage: String
    let webPath: String
    /// nil = always visible; else cloud types 1=OCI 2=GCP 3=Azure 4=AWS
    let cloudTypes: Set<Int>?
}

enum NavigationCatalog {

    static let sections: [(NavSection, [NavigationItem])] = [
        (.service, [
            item(.dashboard, "系统资源监控", "chart.pie", "/boot/dashboard"),
            item(.regions, "OCI 区域管理", "globe", "/resource/list", [1]),
            item(.tenants, "OCI 租户管理", "person.2", "/tenants/list", [1]),
            item(.instances, "OCI 实例列表", "server.rack", "/oci/list", [1]),
            item(.email, "OCI 邮箱服务", "envelope", "/email/management", [1]),
            item(.storage, "OCI 对象存储", "externaldrive", "/oci/storage/page", [1]),
            item(.boot, "OCI 开机管理", "play.circle", "/boot/fullBootList", [1]),
            item(.ai, "OCI AI 管理", "sparkles", "/system/ai/models", [1]),
            item(.speedTest, "OCI延迟测试", "speedometer", "/delayTest", [1]),
            item(.openLogs, "OCI 开机日志", "doc.text", "/system/openLogs", [1]),
            item(.gcpAccounts, "GCP 账户", "g.circle", "/tenants/list", [2]),
            item(.gcpInstances, "GCP 实例", "server.rack", "/other/instances/list", [2]),
            item(.azureVms, "Azure 虚拟机", "square.stack.3d.up", "/azure/vms", [3]),
            item(.azureResources, "Azure 资源", "square.grid.2x2", "/azure/resources", [3]),
            item(.azureStorage, "Azure 存储", "externaldrive", "/azure/storage", [3]),
            item(.azureNetworks, "Azure 网络", "network", "/azure/networks", [3]),
            item(.awsEc2, "AWS EC2", "server.rack", "/aws/ec2", [4]),
            item(.awsS3, "AWS S3", "cloud", "/aws/s3", [4]),
            item(.awsLambda, "AWS Lambda", "f.circle", "/aws/lambda", [4]),
            item(.awsRds, "AWS RDS", "cylinder", "/aws/rds", [4])
        ]),
        (.governance, [
            item(.tenantRegions, "区域工作台", "list.bullet", "/tenants/regionList", [1]),
            item(.tenantCost, "费用分析", "list.bullet", "/cost/costPage", [1]),
            item(.tenantUsers, "用户与安全", "list.bullet", "/tenants/users", [1]),
            item(.tenantSubscriptions, "区域订阅", "list.bullet", "/tenants/regionSubList", [1]),
            item(.tenantAudit, "审计日志", "list.bullet", "/tenants/auditPage", [1]),
            item(.tenantManage, "账户管理", "list.bullet", "/redwood/tenant/:id?tab=manage", [1]),
            item(.tenantDetail, "租户信息", "building.2", "/redwood/tenant/:id", [1]),
            item(.invoices, "付款与发票", "doc.plaintext", "/redwood/billing/invoices", [1]),
            item(.credits, "我的赠金", "gift", "/redwood/billing/credits", [1]),
            item(.healthGuard, "体检与预算", "heart", "/oci/health-guard", [1]),
            item(.securityEvents, "安全与事件", "shield", "/oci/security-events", [1]),
            item(.opsTools, "运维工具", "wrench", "/oci/ops-tools", [1]),
            item(.cloudServices, "云服务扩展", "cloud", "/oci/cloud-services", [1])
        ]),
        (.cloudResources, [
            item(.tenantTraffic, "流量监控", "chart.bar", "/monitor/homePage", [1]),
            item(.instanceMetrics, "探针监控", "chart.bar", "/oci/metricsPage", [1]),
            item(.network, "网络管理", "network", "/redwood/network", [1]),
            item(.blockStorage, "块存储与快照", "externaldrive", "/redwood/block-storage", [1]),
            item(.registry, "容器镜像仓库", "shippingbox", "/redwood/container-registry", [1]),
            item(.nlb, "网络负载均衡器", "arrow.triangle.branch", "/redwood/nlb", [1]),
            item(.monitoring, "云监控与告警", "waveform.path.ecg", "/redwood/monitoring", [1]),
            item(.announcements, "服务公告", "bell", "/redwood/announcements", [1])
        ]),
        (.proxy, [
            item(.nginxSites, "站点管理", "globe", "/ssl/nginx/sites"),
            item(.nginxCertificates, "SSL 证书", "lock.shield", "/ssl/nginx/certs"),
            item(.nginxStreams, "端口转发", "arrow.left.arrow.right", "/ssl/nginx/streams"),
            item(.nginxService, "服务与配置", "gearshape", "/ssl/nginx/service"),
            item(.keyConfig, "密钥配置", "key", "/system/domainSettings"),
            item(.cloudflare, "CF 管理", "globe", "/dns/cloudflare"),
            item(.edgeOne, "EO 管理", "globe", "/dns/edgeone")
        ]),
        (.vps, [
            item(.vpsList, "资源列表", "desktopcomputer", "/vps/instances/list")
        ]),
        (.system, [
            item(.ipBans, "封禁管理", "hand.raised", "/system/ip-bans"),
            item(.systemLogs, "系统日志", "doc.plaintext", "/system/logs"),
            item(.securityOnboarding, "安全加固向导", "checkmark.shield", "#security-onboarding"),
            item(.settings, "安全管理", "slider.horizontal.3", "/system/settings"),
            item(.proxyConfig, "代理配置", "arrow.left.arrow.right", "/vpnProxy/page")
        ]),
        (.tools, [
            item(.notify, "通知管理", "bell", "/system/notifySettings"),
            item(.memo, "笔记管理", "book", "/system/memPage"),
            item(.migration, "数据迁移", "arrow.left.and.right", "/migration/migPage"),
            item(.mfa, "MFA 备份", "lock.shield", "/mfa/page")
        ]),
        (.dev, [
            item(.apiDocs, "API 文档", "book", "/system/apiDocs"),
            item(.author, "关于 Oci-Start", "info.circle", "/about/author"),
            item(.apiTokens, "Token 配置", "key.fill", "/system/apiTokens")
        ])
    ]

    /// Web secondary destinations stay reachable without adding sidebar entries.
    private static let secondaryItems = [
        item(.tenantCreateBoot, "创建开机", "plus", "/tenants/bootPage", [1]),
        item(.instanceDetail, "实例详情", "server.rack", "/redwood/instance/:id"),
        item(.sysHelp, "系统救援", "lifepreserver", "/oci/sysHelp"),
        item(.ipQuality, "IP 质量", "network", "/system/ipSettings"),
        item(.aiChat, "AI 对话", "bubble.left.and.bubble.right", "/ai/chat"),
        item(.auditLogs, "审计日志", "checkmark.shield", "/system/auditLogs")
    ]

    static func item(for nav: NavID) -> NavigationItem? {
        if let secondary = secondaryItems.first(where: { $0.nav == nav }) { return secondary }
        for (_, items) in sections {
            if let found = items.first(where: { $0.nav == nav }) {
                return found
            }
        }
        return nil
    }

    static func section(for nav: NavID) -> NavSection? {
        // Secondary destinations still belong to a sidebar group.
        if nav == .instanceDetail || nav == .tenantCreateBoot { return .service }
        if nav == .sysHelp || nav == .ipQuality { return .vps }
        if nav == .auditLogs { return .system }
        if nav == .aiChat { return .tools }
        for (section, items) in sections {
            if items.contains(where: { $0.nav == nav }) {
                return section
            }
        }
        return nil
    }

    static func filtered(search: String, cloudType: Int? = nil) -> [(NavSection, [NavigationItem])] {
        let q = search.trimmingCharacters(in: .whitespacesAndNewlines)
        return sections.compactMap { section, items in
            var list = items
            if let cloudType = cloudType {
                list = list.filter { item in
                    guard let allowed = item.cloudTypes else { return true }
                    return allowed.contains(cloudType)
                }
            }
            if !q.isEmpty {
                list = list.filter {
                    $0.title.localizedCaseInsensitiveContains(q)
                        || $0.nav.rawValue.localizedCaseInsensitiveContains(q)
                        || $0.webPath.localizedCaseInsensitiveContains(q)
                        || section.title.localizedCaseInsensitiveContains(q)
                }
            }
            return list.isEmpty ? nil : (section, list)
        }
    }

    private static func item(
        _ nav: NavID,
        _ title: String,
        _ image: String,
        _ path: String,
        _ clouds: Set<Int>? = nil
    ) -> NavigationItem {
        NavigationItem(nav: nav, chineseTitle: title, systemImage: image, webPath: path, cloudTypes: clouds)
    }
}
