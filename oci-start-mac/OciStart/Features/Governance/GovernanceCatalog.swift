import Foundation

/// The four account-level workspaces and their server-backed tabs in the web console.
enum GovernanceWorkspace: CaseIterable {
    case health, security, operations, services

    var tabs: [GovernanceTab] {
        switch self {
        case .health: return [.budgets, .resources, .advisor]
        case .security: return [.guardProblems, .topics, .events]
        case .operations: return [.support, .paths, .schedules, .mail]
        case .services: return [.loadBalancers, .zones, .databases]
        }
    }

    var title: String {
        switch self {
        case .health: return resourceText("账户健康与成本", "Health and cost")
        case .security: return resourceText("安全与事件", "Security and events")
        case .operations: return resourceText("运维工具", "Operations tools")
        case .services: return resourceText("云服务", "Cloud services")
        }
    }
}

struct GovernanceTable {
    let key: String
    let columns: [String]
    init(_ key: String, _ columns: [String]) {
        self.key = key
        self.columns = columns
    }
}

enum GovernanceTab: String, Identifiable {
    case budgets, resources, advisor, guardProblems, topics, events, support, paths, schedules, mail, loadBalancers, zones, databases
    var id: Self { self }

    var title: String {
        switch self {
        case .budgets: return resourceText("预算与预警", "Budgets & alerts")
        case .resources: return resourceText("资源体检与检索", "Resource audit & search")
        case .advisor: return "Cloud Advisor"
        case .guardProblems: return resourceText("Cloud Guard 安全态势", "Cloud Guard")
        case .topics: return resourceText("通知主题", "Notifications")
        case .events: return resourceText("事件规则", "Event rules")
        case .support: return resourceText("支持工单", "Support requests")
        case .paths: return resourceText("网络路径分析", "Network path analyzer")
        case .schedules: return resourceText("资源调度", "Resource scheduler")
        case .mail: return resourceText("邮件投递", "Email delivery")
        case .loadBalancers: return resourceText("弹性负载均衡", "Flexible load balancer")
        case .zones: return "DNS"
        case .databases: return resourceText("自治数据库", "Autonomous Database")
        }
    }

    var endpoint: String {
        switch self {
        case .budgets: return "/api/oci/budgets/overview"
        case .resources: return "/api/oci/resource-search/audit"
        case .advisor: return "/api/oci/advisor/overview"
        case .guardProblems: return "/api/oci/cloud-guard/overview"
        case .topics: return "/api/oci/ons/overview"
        case .events: return "/api/oci/events/overview"
        case .support: return "/api/oci/support/overview"
        case .paths: return "/api/oci/network-path/tests"
        case .schedules: return "/api/oci/scheduler/overview"
        case .mail: return "/api/oci/email-http/senders"
        case .loadBalancers: return "/api/oci/load-balancer/overview"
        case .zones: return "/api/oci/dns/zones"
        case .databases: return "/api/oci/adb/overview"
        }
    }

    var totals: [String] {
        switch self {
        case .budgets: return ["totalBudgetAmount", "totalActualSpend", "totalForecastedSpend", "alertRuleCount"]
        case .resources: return ["totalResources", "resourceTypeCount", "idleTotalCount", "unattachedStorageGb"]
        case .advisor: return ["estimatedMonthlySaving", "pendingRecommendations", "totalPendingResources", "criticalCount"]
        case .guardProblems: return ["securityScore", "openCount", "criticalCount", "highCount"]
        case .topics: return ["totalTopics", "activeSubscriptions", "pendingSubscriptions"]
        case .events: return ["totalRules", "enabledRules", "disabledRules"]
        case .support: return ["totalIncidents", "activeCount", "closedCount"]
        case .paths: return ["totalCount"]
        case .schedules: return ["totalCount", "activeCount", "startActionCount", "stopActionCount"]
        case .mail: return ["totalSenders", "activeSenders"]
        case .loadBalancers: return ["totalCount", "activeCount", "healthyCount", "freeTierCount"]
        case .zones: return ["totalCount", "activeCount"]
        case .databases: return ["totalCount", "availableCount", "stoppedCount", "freeTierCount"]
        }
    }

    var tables: [GovernanceTable] {
        switch self {
        case .budgets: return [.init("budgets", ["displayName","amount","actualSpend","forecastedSpend","status"])]
        case .resources: return [.init("idleFindings", ["displayName","severity","resourceType","detail"]), .init("typeCounts", ["resourceType","count"])]
        case .advisor: return [.init("recommendations", ["name","importance","status","estimatedCostSaving"]), .init("categories", ["name","pendingRecommendations","estimatedCostSaving"])]
        case .guardProblems: return [.init("problems", ["resourceName","riskLevel","resourceType","region","lifecycleDetail"])]
        case .topics: return [.init("topics", ["name","description","subscriptionCount","lifecycleState"])]
        case .events: return [.init("rules", ["displayName","isEnabled","lifecycleState","timeCreated"])]
        case .support: return [.init("incidents", ["ticketNumber","title","severity","lifecycleState"])]
        case .paths: return [.init("tests", ["displayName","protocol","sourceEndpoint","destinationEndpoint","lifecycleState"])]
        case .schedules: return [.init("schedules", ["displayName","action","recurrenceDetails","lifecycleState"])]
        case .mail: return [.init("senders", ["emailAddress","lifecycleState","timeCreated"])]
        case .loadBalancers: return [.init("loadBalancers", ["displayName","healthStatus","shapeName","lifecycleState"])]
        case .zones: return [.init("zones", ["name","zoneType","scope","lifecycleState"])]
        case .databases: return [.init("databases", ["displayName","dbName","dbWorkload","lifecycleState"])]
        }
    }
}
