import Foundation

typealias RedwoodRecord = [String: Any]

func resourceText(_ zh: String, _ en: String) -> String {
    LanguageManager.shared.text(zh, en)
}

extension Dictionary where Key == String, Value == Any {
    func valueText(_ key: String) -> String {
        if let value = self[key] as? String { return value }
        if let value = self[key] as? NSNumber {
            if CFGetTypeID(value) == CFBooleanGetTypeID() {
                return value.boolValue ? resourceText("是", "Yes") : resourceText("否", "No")
            }
            return value.stringValue
        }
        if let values = self[key] as? [String] { return values.joined(separator: ", ") }
        return ""
    }

    func firstText(_ keys: String...) -> String {
        keys.lazy.map { self.valueText($0) }.first(where: { !$0.isEmpty }) ?? ""
    }

    var localResourceID: String { firstText("idStr", "id") }
}

enum RedwoodResourcePage: String {
    case tenant, instance, invoices, credits, network, blockStorage, registry, nlb, monitoring, announcements

    var title: String {
        switch self {
        case .tenant: return resourceText("租户详情", "Tenancy details")
        case .instance: return resourceText("实例详情", "Instance details")
        case .invoices: return resourceText("账单与发票", "Billing and invoices")
        case .credits: return resourceText("余额与赠金", "Credits and commitments")
        case .network: return resourceText("虚拟云网络", "Virtual cloud networks")
        case .blockStorage: return resourceText("块存储与快照", "Block storage and backups")
        case .registry: return resourceText("容器镜像仓库", "Container Registry")
        case .nlb: return resourceText("网络负载均衡器", "Network load balancers")
        case .monitoring: return resourceText("云监控与告警", "Monitoring and alarms")
        case .announcements: return resourceText("服务公告", "Service announcements")
        }
    }

    var base: String {
        switch self {
        case .network: return "/api/oci/network"
        case .blockStorage: return "/api/oci/block-storage"
        case .registry: return "/api/oci/container-registry"
        case .nlb: return "/api/oci/nlb"
        case .monitoring: return "/api/oci/monitoring"
        case .announcements: return "/api/announcements"
        case .invoices, .credits: return "/cost/billing"
        case .tenant: return "/tenants"
        case .instance: return "/oci"
        }
    }

    var groups: [String] {
        switch self {
        case .tenant: return ["tenants", "regions", "instances"]
        case .instance: return ["instances"]
        case .network: return ["vcns", "publicIps"]
        case .blockStorage: return ["blockVolumes", "bootVolumes", "volumeBackups", "bootVolumeBackups"]
        case .registry: return ["repositories"]
        case .nlb: return ["nlbs", "subnets", "reservedIps", "instanceTargets"]
        case .monitoring: return ["alarms", "instances"]
        case .announcements: return ["announcements", "subscriptions"]
        case .invoices: return ["invoices", "subscription", "paymentOptions", "billingAddress"]
        case .credits: return ["credits", "subscription"]
        }
    }
    var stats: [String] {
        switch self {
        case .network: return ["vcnCount", "subnetCount", "gatewayCount", "publicIpCount"]
        case .blockStorage: return ["totalStorageGb", "blockVolumeCount", "bootVolumeCount", "totalBackupCount"]
        case .registry: return ["repositoryCount", "imageCount", "layerCount", "billableSizeInGBs"]
        case .nlb: return ["totalCount", "activeCount", "privateCount", "publicCount"]
        case .monitoring: return ["totalAlarms", "firingCount", "okCount", "disabledCount"]
        case .announcements: return ["total", "actionRequiredCount", "unreadCount", "subscriptionCount"]
        case .invoices: return ["totalInvoices", "totalAmount", "totalDue", "paidCount"]
        case .credits: return ["totalGranted", "totalUsed", "totalAvailable", "usagePercent"]
        case .tenant, .instance: return []
        }
    }
}

/// Only explicitly listed account fields can reach the screen or search results.
enum RedwoodCatalog {
    private static let fields: [String: String] = [
        "agentConfig": "instanceName monitoringEnabled monitoringRuntimeStatus managementEnabled allPluginsDisabled warning",
        "plugins": "name desiredState runtimeStatus enabled timeLastUpdated", "commandHistory": "instanceName instanceState canExecute",
        "executions": "displayName lifecycleState timeCreated deliveryState exitCode message outputText timeUpdated commandId",
        "limits": "homeRegionLabel homeRegion warning", "requests": "displayName lifecycleState timeCreated justification itemsInRequest",
        "items": "serviceName limitName value region currentValue lifecycleState timeResolution", "comments": "message senderType timeCreated",
        "tenants": "tenancyName defName region accountTypeName userName emailAddress accountCost activeDays permissionMode tenancy tenantId",
        "regions": "region userName tenancyName isHomeRegion",
        "instances": "displayName state shape publicIps regionName regionCode availabilityDomain ocpus memoryInGBs bootVolumeSizeInGBs vpusPerGB privateIps ipv6Addresses processorDescription architecture bootVolumeName bootVolumeId instanceId compartmentId remark createTime",
        "vcns": "displayName cidrBlock lifecycleState dnsLabel vcnDomainName cidrBlocks ipv6CidrBlocks compartmentId timeCreated",
        "publicIps": "ipAddress displayName lifetime lifecycleState scope assignedEntityType assignedEntityId timeCreated",
        "subnets": "displayName cidrBlock accessType lifecycleState availabilityDomain subnetDomainName routeTableName securityListNames ipv6CidrBlocks virtualRouterIp timeCreated",
        "routeTables": "displayName lifecycleState isDefault timeCreated",
        "routeRules": "destination destinationType networkEntityName networkEntityId description",
        "securityLists": "displayName lifecycleState isDefault timeCreated",
        "ingressSecurityRules": "source protocolLabel portRange sourceType icmpInfo isStateless description",
        "egressSecurityRules": "destination protocolLabel portRange destinationType icmpInfo isStateless description",
        "internetGateways": "displayName lifecycleState isEnabled timeCreated",
        "natGateways": "displayName natIp lifecycleState blockTraffic timeCreated",
        "serviceGateways": "displayName services lifecycleState blockTraffic timeCreated",
        "nsgs": "displayName ruleCount lifecycleState timeCreated",
        "rules": "direction protocolLabel portRange source destination description",
        "dhcpOptions": "displayName options isDefault lifecycleState",
        "blockVolumes": "displayName sizeInGBs lifecycleState vpusLabel vpusPerGB attachedInstanceName attachmentState device availabilityDomain timeCreated",
        "bootVolumes": "displayName sizeInGBs lifecycleState vpusLabel vpusPerGB attachedInstanceName attachmentState availabilityDomain timeCreated",
        "volumeBackups": "displayName type lifecycleState sizeInGBs uniqueSizeInGBs volumeName timeCreated",
        "bootVolumeBackups": "displayName type lifecycleState sizeInGBs uniqueSizeInGBs bootVolumeName timeCreated",
        "repositories": "displayName imageCount lifecycleState fullPath namespace isPublic isImmutable layerCount layersSizeInBytes timeCreated timeLastPushed",
        "images": "displayName version digest pullReference repositoryName lifecycleState timeCreated pullCount layersSizeInBytes manifestSizeInBytes timeLastPulled",
        "versions": "version timeCreated", "layers": "digest sizeInBytes timeCreated",
        "nlbs": "displayName healthStatus lifecycleState isPrivate listenerCount backendSetCount backendCount subnetId timeCreated",
        "reservedIps": "displayName ipAddress", "instanceTargets": "displayName privateIp state publicIp instanceId",
        "listeners": "name port protocol defaultBackendSetName",
        "backendSets": "name policy isPreserveSource", "backends": "name ipAddress port weight targetId isDrain isBackup isOffline",
        "ipAddresses": "ipAddress ipVersion isPublic", "healthChecker": "protocol port urlPath intervalInMillis timeoutInMillis retries",
        "alarms": "displayName severity status namespace query isEnabled suppressed alarmSummary destinations timestampTriggered suppressUntil suppressDescription",
        "entries": "timestamp alarmSummary summary timestampTriggered", "series": "label latest unit name avg max", "points": "timestamp value",
        "announcements": "summary announcementType lifecycleState referenceTicketNumber affectedRegions services acknowledged description additionalInformation timeCreated timeUpdated",
        "affectedResources": "resourceName region resourceId additionalProperties",
        "subscriptions": "displayName preferredLanguage lifecycleState description preferredTimeZone filterGroupsCount onsTopicId",
        "invoices": "invoiceNumber invoiceStatus invoiceAmount currencyCode invoiceAmountDue timeInvoice timeInvoiceDue invoiceType invoiceRefNumber partyName",
        "lines": "product quantity totalPrice currencyCode orderNo partNumber timeStart timeEnd netUnitPrice",
        "lastPayment": "timePaidOn amountPaid method cardType lastDigits",
        "subscription": "subscriptionPlanNumber planType accountType currencyCode upgradeState timeStart",
        "paymentOptions": "type cardType lastDigits timeExpiration",
        "billingAddress": "companyName contactName country state city line1 postalCode",
        "credits": "productName availableAmount status currencyCode serviceName fundedAllocationValue grantedAmount usedAmount usagePercent timeStart timeEnd daysRemaining",
        "commitments": "timeStart timeEnd availableAmount usedAmount fundedAllocationValue quantity"
    ]
    static func keys(_ group: String) -> [String] { (fields[group] ?? "").split(separator: " ").map(String.init) }
    static func groups(in record: RedwoodRecord, among names: [String]) -> [String] {
        names.filter { record[$0] is [RedwoodRecord] || record[$0] is RedwoodRecord }
    }
    static func rows(_ group: String, in record: RedwoodRecord) -> [RedwoodRecord] {
        if let rows = record[group] as? [RedwoodRecord] { return rows }
        if let row = record[group] as? RedwoodRecord { return [row] }
        return []
    }
    static let children = ["regions","instances","agentConfig","commandHistory","limits","plugins","executions","requests","items","comments","subnets","routeTables","routeRules","securityLists","ingressSecurityRules","egressSecurityRules","internetGateways","natGateways","serviceGateways","nsgs","rules","dhcpOptions","images","versions","layers","ipAddresses","listeners","backendSets","healthChecker","backends","entries","series","points","affectedResources","lines","lastPayment","commitments"]
    static func title(_ row: RedwoodRecord, group: String) -> String {
        for key in keys(group) where !row.valueText(key).isEmpty { return row.valueText(key) }
        return row.localResourceID.isEmpty ? label(group) : row.localResourceID
    }
    static func label(_ key: String) -> String {
        let words = key.replacingOccurrences(of: "([a-z0-9])([A-Z])", with: "$1 $2", options: .regularExpression)
        let en = words.prefix(1).uppercased() + words.dropFirst()
        return resourceText(translations[key] ?? en, en)
    }
    private static let translations = [
        "limits":"配额提额","requests":"提额申请","items":"申请明细","comments":"评论","agentConfig":"云代理","plugins":"代理插件","commandHistory":"运行命令","executions":"命令历史","scriptText":"脚本","timeoutSeconds":"超时（秒）","instanceName":"实例名称","tenants":"租户","regions":"区域","instances":"实例","vcns":"虚拟云网络","publicIps":"公网 IP","subnets":"子网","routeTables":"路由表","routeRules":"路由规则","securityLists":"安全列表","ingressSecurityRules":"入站规则","egressSecurityRules":"出站规则","internetGateways":"互联网网关","natGateways":"NAT 网关","serviceGateways":"服务网关","nsgs":"网络安全组","rules":"规则","dhcpOptions":"DHCP 选项",
        "blockVolumes":"数据卷","bootVolumes":"引导卷","volumeBackups":"数据卷备份","bootVolumeBackups":"引导卷备份","repositories":"镜像仓库","images":"镜像","versions":"版本","layers":"镜像层","nlbs":"负载均衡器","reservedIps":"预留 IP","instanceTargets":"实例目标","listeners":"监听器","backendSets":"后端集","backends":"后端","ipAddresses":"IP 地址","healthChecker":"健康检查","alarms":"告警","entries":"告警历史","series":"指标序列","points":"数据点","announcements":"服务公告","subscriptions":"公告订阅","affectedResources":"受影响资源","invoices":"发票","lines":"发票明细","lastPayment":"最近付款","subscription":"订阅","paymentOptions":"付款方式","billingAddress":"账单地址","credits":"赠金池","commitments":"承诺用量",
        "displayName":"显示名称","region":"区域","tenancyName":"租户名称","defName":"自定义名称","state":"状态","lifecycleState":"生命周期状态","status":"状态","sizeInGBs":"大小（GB）","timeCreated":"创建时间","isEnabled":"已启用","description":"说明","total":"总数","activeCount":"有效数量","privateCount":"私有","publicCount":"公共","totalCount":"总数","healthStatus":"健康状态","severity":"严重程度","summary":"摘要","namespace":"命名空间","invoiceNumber":"发票编号","totalAmount":"总金额","totalDue":"待付金额","totalInvoices":"发票数","paidCount":"已付款","totalGranted":"授予金额","totalUsed":"已使用","totalAvailable":"可用余额","usagePercent":"使用率（%）","vcnCount":"虚拟云网络","subnetCount":"子网","gatewayCount":"网关","publicIpCount":"公网 IP","totalStorageGb":"总容量（GB）","blockVolumeCount":"数据卷","bootVolumeCount":"引导卷","totalBackupCount":"备份","repositoryCount":"仓库","imageCount":"镜像","layerCount":"镜像层","billableSizeInGBs":"计费容量（GB）","totalAlarms":"告警总数","firingCount":"触发中","okCount":"正常","disabledCount":"已停用","actionRequiredCount":"待处理","unreadCount":"未读","subscriptionCount":"订阅数","userName":"用户名称","accountCost":"账号成本","attachedInstanceName":"已挂载实例","cidrBlock":"CIDR 地址块","ipAddress":"IP 地址","query":"查询","protocol":"协议","port":"端口","name":"名称","type":"类型","currencyCode":"币种","availableAmount":"可用余额","invoiceStatus":"发票状态","invoiceAmount":"发票金额","productName":"产品名称","privateIps":"私网 IP","shape":"规格","accountTypeName":"账户类型","availabilityDomain":"可用域","isPublic":"公开","isPrivate":"私有","isImmutable":"标签不可变","destinationRegion":"目标区域","invoiceAmountDue":"待付金额","invoiceType":"发票类型","announcementType":"公告类型","acknowledged":"已确认","isHomeRegion":"主区域"
    ]
}
