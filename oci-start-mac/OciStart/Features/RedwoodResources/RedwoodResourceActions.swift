import Foundation

struct ResourceOption: Identifiable {
    let id: String
    let title: String
}

struct ResourceInput: Identifiable {
    enum Kind { case text, multiline, password, decimal, integer, toggle, choices, multipleChoices, list }
    let id: String
    let kind: Kind
    let initial: String
    let required: Bool
    let options: [ResourceOption]
    var condition: (field: String, allowed: [String])?

    init(_ id: String, _ kind: Kind = .text, _ initial: String = "", required: Bool = true, options: [ResourceOption] = []) {
        self.id = id
        self.kind = kind
        self.initial = initial
        self.required = required
        self.options = options
    }
    func when(_ field: String, _ allowed: [String]) -> ResourceInput {
        var result = self
        result.condition = (field,allowed)
        return result
    }
    static func choice(_ key: String, _ names: [String]) -> ResourceInput {
        ResourceInput(key, .choices, names.first ?? "", options: names.map { ResourceOption(id:$0, title:$0) })
    }
    static func select(_ key: String, _ rows: [RedwoodRecord], id: String = "id", required: Bool = true, multiple: Bool = false) -> ResourceInput {
        let options = rows.compactMap { row -> ResourceOption? in
            let value = row.valueText(id)
            guard !value.isEmpty else { return nil }
            let title = row.firstText("displayName","regionLabel","name",id)
            return ResourceOption(id:value, title:title.isEmpty ? value : title)
        }
        if multiple { return ResourceInput(key, .multipleChoices, required:required, options:options) }
        return ResourceInput(key, .choices, required ? options.first?.id ?? "" : "", required:required, options:options)
    }
}

struct RedwoodAction: Identifiable {
    let title: String
    let path: String
    let fixed: RedwoodRecord
    let fields: [ResourceInput]
    var id: String { path + title }
    var destructive: Bool {
        path.hasSuffix("/delete") || path.hasSuffix("/detach") || path.hasSuffix("/remove") || fixed["action"] as? String == "delete"
    }
    init(_ zh: String, _ en: String, _ path: String, _ fixed: RedwoodRecord = [:], _ fields: [ResourceInput] = []) {
        self.title = resourceText(zh, en)
        self.path = path
        self.fixed = fixed
        self.fields = fields
    }

    func visibleFields(_ values: [String:String]) -> [ResourceInput] {
        fields.filter { field in
            guard let condition = field.condition else { return true }
            let selection = values[condition.field] ?? fields.first { $0.id == condition.field }?.initial ?? ""
            return condition.allowed.contains(selection)
        }
    }

    func payload(values: [String:String], tenant: String) throws -> RedwoodRecord {
        var result = fixed
        for field in visibleFields(values) {
            let input = values[field.id] ?? field.initial
            let text = field.kind == .password || field.kind == .multiline ? input : input.trimmingCharacters(in:.whitespacesAndNewlines)
            let bad = APIError.serverMessage(resourceText("请检查字段", "Check the field") + " · " + RedwoodCatalog.label(field.id))
            if text.isEmpty {
                if field.required { throw bad }
                continue
            }
            switch field.kind {
            case .toggle: result[field.id] = text == "true"
            case .integer:
                guard let number = Int(text), number >= 0 else { throw bad }
                result[field.id] = number
            case .choices:
                guard field.options.contains(where: { $0.id == text }) else { throw bad }
                result[field.id] = text
            case .multipleChoices:
                let selected = text.components(separatedBy:"\n")
                let available = Set(field.options.map { $0.id })
                guard selected.allSatisfy(available.contains), Set(selected).count == selected.count else { throw bad }
                result[field.id] = selected
            case .list:
                let entries = text.components(separatedBy: CharacterSet(charactersIn:",\n")).map { $0.trimmingCharacters(in:.whitespacesAndNewlines) }.filter { !$0.isEmpty }
                guard !entries.isEmpty else { throw bad }
                result[field.id] = entries
            case .decimal:
                guard text.range(of: #"^(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+)$"#, options:.regularExpression) != nil,
                      let decimal = Decimal(string:text,locale:Locale(identifier:"en_US_POSIX")), decimal >= 0 else { throw bad }
                result[field.id] = NSDecimalNumber(decimal:decimal)
            case .text, .password, .multiline: result[field.id] = text
            }
        }
        if !tenant.isEmpty { result["tenantId"] = tenant }
        return result
    }

    static func available(page: RedwoodResourcePage, group: String, row: RedwoodRecord?, ancestry: [(String, RedwoodRecord)], overview: RedwoodRecord) -> [RedwoodAction] {
        let record = row ?? [:]
        let id = record.localResourceID
        let manage = overview["canManage"] as? Bool == true
        let display = ResourceInput("displayName")
        let description = ResourceInput("description", required:false)
        let privateIP = ResourceInput("privateIpId", required:false)
        func toggle(_ key: String, _ initial: Bool = false) -> ResourceInput {
            ResourceInput(key, .toggle, initial ? "true" : "false")
        }
        func ancestor(_ group: String) -> RedwoodRecord {
            ancestry.last(where: { $0.0 == group })?.1 ?? [:]
        }
        func rows(_ key: String) -> [RedwoodRecord] { RedwoodCatalog.rows(key, in:overview) }
        if (page == .tenant || page == .instance), row != nil {
            let instance = record.valueText("localInstance")
            if ["agentConfig","plugins"].contains(group), let local = Int64(instance), local > 0 {
                let agent = group == "plugins" ? ancestor("agentConfig") : record
                guard agent["canManage"] as? Bool == true else { return [] }
                let path = "/api/oci/instances/" + instance
                if group == "plugins" {
                    return [RedwoodAction("切换插件状态","Toggle plugin",path + "/agent-config",["pluginName":record.valueText("name"),"pluginEnabled":record["enabled"] as? Bool != true])]
                }
                return [RedwoodAction("切换监控状态","Toggle monitoring",path + "/monitoring",["enabled":record["monitoringEnabled"] as? Bool != true]),
                        RedwoodAction("更新云代理","Update Cloud Agent",path + "/agent-config",[:],[toggle("managementEnabled",record["managementEnabled"] as? Bool == true),toggle("allPluginsDisabled",record["allPluginsDisabled"] as? Bool == true)])]
            }
            if group == "commandHistory" && record["canExecute"] as? Bool == true {
                return [RedwoodAction("运行命令","Run command","/api/oci/run-command/execute",["instanceId":instance],[display,ResourceInput("scriptText",.multiline),ResourceInput("timeoutSeconds",.integer,"300")])]
            }
            if group == "executions" && ancestor("commandHistory")["canExecute"] as? Bool == true
                && !["SUCCEEDED","FAILED","TIMED_OUT","CANCELED"].contains(record.valueText("lifecycleState").uppercased()) {
                return [RedwoodAction("取消命令","Cancel command","/api/oci/run-command/cancel",["commandId":record.valueText("commandId"),"instanceId":instance])]
            }
            if group == "limits" && record["canManage"] as? Bool == true {
                return [RedwoodAction("申请提高配额","Request a limit increase","/api/oci/limits-increase/create",[:],[ResourceInput("serviceName",.text,"regions"),ResourceInput("limitName",.text,"subscribed-region-count"),ResourceInput("region",required:false),ResourceInput("scope",required:false),ResourceInput("value",.integer),ResourceInput("justification",.multiline)])]
            }
            if group == "requests" && ancestor("limits")["canManage"] as? Bool == true && ["ACCEPTED","IN_PROGRESS"].contains(record.valueText("lifecycleState").uppercased()) {
                return [RedwoodAction("撤销申请","Cancel request","/api/oci/limits-increase/cancel",["requestId":id])]
            }
        }
        switch page {
        case .network:
            guard manage else { return [] }
            if row == nil {
                switch group {
                case "vcns": return [RedwoodAction("创建虚拟云网络","Create VCN","/vcn/create",[:],[display,ResourceInput("cidrBlock"),ResourceInput("dnsLabel",required:false),toggle("isIpv6Enabled"),toggle("quickSetup")])]
                case "publicIps": return [RedwoodAction("预留公网 IP","Reserve public IP","/public-ip/create",[:],[ResourceInput("displayName",required:false),privateIP])]
                default: return []
                }
            }
            switch group {
            case "vcns":
                let vcn: RedwoodRecord = ["vcnId":id, "compartmentId":record.valueText("compartmentId")]
                return [
                    RedwoodAction("创建子网","Create subnet","/subnet/create",vcn,[display,ResourceInput("cidrBlock"),toggle("prohibitPublicIpOnVnic"),ResourceInput.select("routeTableId",RedwoodCatalog.rows("routeTables",in:record),required:false),ResourceInput.select("securityListId",RedwoodCatalog.rows("securityLists",in:record),required:false),ResourceInput("dnsLabel",required:false)]),
                    RedwoodAction("创建互联网网关","Create internet gateway","/internet-gateway/action",vcn.merging(["action":"create","isEnabled":true]) { _,n in n },[display]),
                    RedwoodAction("创建 NAT 网关","Create NAT gateway","/nat-gateway/action",vcn.merging(["action":"create"]) { _,n in n },[display]),
                    RedwoodAction("删除虚拟云网络","Delete VCN","/vcn/delete",["vcnId":id])]
            case "subnets": return [RedwoodAction("删除子网","Delete subnet","/subnet/delete",["subnetId":id])]
            case "publicIps":
                guard record.valueText("lifetime").uppercased() == "RESERVED" else { return [] }
                return [RedwoodAction("更新预留公网 IP","Update reserved IP","/public-ip/update",["publicIpId":id],[ResourceInput("displayName",.text,record.valueText("displayName"),required:false),privateIP]),
                        RedwoodAction("取消分配 IP","Unassign IP","/public-ip/update",["publicIpId":id,"unassign":true]),
                        RedwoodAction("删除预留公网 IP","Delete reserved IP","/public-ip/delete",["publicIpId":id])]
            case "internetGateways": return [RedwoodAction("切换启用状态","Toggle gateway","/internet-gateway/action",["action":"toggle","gatewayId":id,"isEnabled":record["isEnabled"] as? Bool != true]), RedwoodAction("删除网关","Delete gateway","/internet-gateway/action",["action":"delete","gatewayId":id])]
            case "natGateways": return [RedwoodAction("删除网关","Delete gateway","/nat-gateway/action",["action":"delete","gatewayId":id])]
            case "routeTables":
                return [RedwoodAction("添加路由规则","Add route rule","/route-table/rules",["action":"add","routeTableId":id],[ResourceInput("destination"),.choice("destinationType",["CIDR_BLOCK","SERVICE_CIDR_BLOCK"]),ResourceInput("networkEntityId"),description])]
            case "routeRules":
                guard let index = record["index"] as? Int else { return [] }
                return [RedwoodAction("删除路由规则","Delete route rule","/route-table/rules",["action":"delete","routeTableId":ancestor("routeTables").localResourceID,"ruleIndex":index])]
            case "securityLists":
                return [RedwoodAction("添加安全规则","Add security rule","/security-list/rules",["action":"add","securityListId":id],[.choice("direction",["ingress","egress"]),ResourceInput("cidr"),.choice("protocol",["all","6","17","1","58"]),ResourceInput("portMin",.integer,required:false),ResourceInput("portMax",.integer,required:false),toggle("isStateless"),description])]
            case "ingressSecurityRules","egressSecurityRules":
                guard let index = record["index"] as? Int else { return [] }
                return [RedwoodAction("删除安全规则","Delete security rule","/security-list/rules",["action":"delete","securityListId":ancestor("securityLists").localResourceID,"direction":group == "ingressSecurityRules" ? "ingress" : "egress","ruleIndex":index])]
            default: return []
            }
        case .blockStorage:
            let boot = group == "bootVolumes"
            let bootBackup = group == "bootVolumeBackups"
            let volume = boot ? "/boot-volume" : "/volume"
            let key = boot ? "bootVolumeId" : "volumeId"
            let backup = boot || bootBackup ? "/boot-backup" : "/volume-backup"
            if row == nil && manage && group == "blockVolumes" {
                return [RedwoodAction("创建数据卷","Create block volume","/volume/create",[:],[display,.choice("availabilityDomain",overview["availabilityDomains"] as? [String] ?? []),ResourceInput("sizeInGBs",.integer,"50"),ResourceInput("vpusPerGB",.integer,"10"),.select("volumeBackupId",rows("volumeBackups"),required:false)])]
            }
            guard row != nil else { return [] }
            if group == "blockVolumes" || boot {
                var actions: [RedwoodAction] = []
                if manage {
                    actions.append(RedwoodAction("更新卷","Update volume",volume + "/update",[key:id],[ResourceInput("displayName",.text,record.valueText("displayName")),ResourceInput("sizeInGBs",.integer,record.valueText("sizeInGBs")),ResourceInput("vpusPerGB",.integer,record.valueText("vpusPerGB"))]))
                    actions.append(RedwoodAction("创建备份","Create backup",backup + "/create",[key:id],[display,.choice("type",["INCREMENTAL","FULL"])]))
                    if !boot {
                        if record["attached"] as? Bool == true {
                            actions.append(RedwoodAction("卸载数据卷","Detach volume","/volume/detach",["attachmentId":record.valueText("attachmentId")]))
                        } else {
                            let targets = rows("instances").filter { $0.valueText("availabilityDomain") == record.valueText("availabilityDomain") }
                            actions.append(RedwoodAction("挂载数据卷","Attach volume","/volume/attach",[key:id],[.select("instanceId",targets),toggle("isReadOnly"),toggle("isShareable")]))
                        }
                    }
                }
                if record["attached"] as? Bool != true && (boot ? overview["canDeleteBootVolume"] as? Bool == true : manage) {
                    actions.append(RedwoodAction("删除卷","Delete volume",volume + "/delete",[key:id]))
                }
                return actions
            }
            if manage && (bootBackup || group == "volumeBackups") {
                let regions = rows("subscribedRegions").filter { $0.valueText("regionName") != overview.valueText("region") }
                return [RedwoodAction("跨区域复制","Copy to region",backup + "/copy",["backupId":id],[.select("destinationRegion",regions,id:"regionName"),ResourceInput("displayName",required:false)]), RedwoodAction("删除备份","Delete backup",backup + "/delete",["backupId":id])]
            }
            return []
        case .registry:
            if row == nil && group == "repositories" {
                return [RedwoodAction("创建仓库","Create repository","/repository/create",[:],[display,toggle("isPublic"),toggle("isImmutable"),ResourceInput("readmeContent",required:false)]),
                        RedwoodAction("首次推送时创建仓库","Repository creation on first push","/config/update",[:],[toggle("isRepositoryCreatedOnFirstPush",overview["isRepositoryCreatedOnFirstPush"] as? Bool == true)])]
            }
            if group == "repositories" && row != nil {
                return [RedwoodAction("编辑仓库","Edit repository","/repository/update",["repositoryId":id],[toggle("isPublic",record["isPublic"] as? Bool == true),toggle("isImmutable",record["isImmutable"] as? Bool == true)]), RedwoodAction("删除仓库","Delete repository","/repository/delete",["repositoryId":id])]
            }
            return group == "images" && row != nil ? [RedwoodAction("删除镜像","Delete image","/image/delete",["imageId":id])] : []
        case .nlb:
            guard manage else { return [] }
            if row == nil && group == "nlbs" {
                return [RedwoodAction("创建负载均衡器","Create load balancer","/create",[:],[display,.select("subnetId",rows("subnets")),toggle("isPrivate"),.select("reservedIpId",rows("reservedIps"),required:false),toggle("isPreserveSourceDestination")])]
            }
            guard row != nil else { return [] }
            let nlbId = ancestor("nlbs").localResourceID
            switch group {
            case "nlbs":
                var actions = [RedwoodAction("创建后端集","Create backend set","/backend-set/create",["nlbId":id],[ResourceInput("name"),.choice("policy",["FIVE_TUPLE","THREE_TUPLE","TWO_TUPLE"]),toggle("isPreserveSource"),.choice("healthProtocol",["TCP","UDP","HTTP","HTTPS"]),ResourceInput("healthPort",.integer,"80"),ResourceInput("healthUrlPath",required:false),ResourceInput("intervalInMillis",.integer,required:false),ResourceInput("timeoutInMillis",.integer,required:false),ResourceInput("retries",.integer,required:false)])]
                let sets = RedwoodCatalog.rows("backendSets",in:record)
                if !sets.isEmpty { actions.append(RedwoodAction("创建监听器","Create listener","/listener/create",["nlbId":id],[ResourceInput("name"),ResourceInput("port",.integer,"80"),.choice("protocol",["TCP","UDP","TCP_AND_UDP","ANY"]),.select("defaultBackendSetName",sets,id:"name")])) }
                actions.append(RedwoodAction("删除负载均衡器","Delete load balancer","/delete",["nlbId":id]))
                return actions
            case "backendSets":
                let set: RedwoodRecord = ["nlbId":nlbId,"backendSetName":record.valueText("name")]
                let ports = [ResourceInput("port",.integer,"80"),ResourceInput("weight",.integer,"1")]
                return [RedwoodAction("按 IP 添加后端","Add IP backend","/backend/create",set,[ResourceInput("ipAddress")] + ports),RedwoodAction("添加实例后端","Add instance backend","/backend/create",set,[.select("targetId",rows("instanceTargets"),id:"instanceId")] + ports),RedwoodAction("删除后端集","Delete backend set","/backend-set/delete",set)]
            case "listeners": return [RedwoodAction("删除监听器","Delete listener","/listener/delete",["nlbId":nlbId,"listenerName":record.valueText("name")])]
            case "backends": return [RedwoodAction("移除后端","Remove backend","/backend/delete",["nlbId":nlbId,"backendSetName":ancestor("backendSets").valueText("name"),"backendName":record.valueText("name")])]
            default: return []
            }
        case .monitoring:
            if row == nil {
                let query = RedwoodAction("查询指标","Query metrics","/metrics/query",[:],[ResourceInput("namespace",.text,"oci_computeagent"),ResourceInput("metricName",.text,"CpuUtilization"),.choice("statistic",["mean","max","min","sum","count","rate"]),.choice("interval",["1m","5m","1h"]),ResourceInput("hours",.integer,"24"),.select("resourceId",rows("instances"),required:false),ResourceInput("customQuery",required:false)])
                let create = RedwoodAction("创建告警","Create alarm","/alarm/create",[:],[display,ResourceInput("namespace",.text,"oci_computeagent"),ResourceInput("query",.text,"CpuUtilization[5m].mean() > 80"),.choice("severity",["WARNING","CRITICAL","ERROR","INFO"]),ResourceInput("destinations",.list),ResourceInput("pendingDuration",.text,"PT5M"),ResourceInput("body",required:false),toggle("isEnabled",true)])
                return [query, create]
            }
            guard group == "alarms" else { return [] }
            let alarm: RedwoodRecord = ["alarmId":id]
            return [RedwoodAction("切换告警启用状态","Toggle alarm","/alarm/toggle",["alarmId":id,"isEnabled":record["isEnabled"] as? Bool != true]),
                    record["suppressed"] as? Bool == true ? RedwoodAction("解除静默","Unsuppress alarm","/alarm/unsuppress",alarm) : RedwoodAction("静默告警","Suppress alarm","/alarm/suppress",alarm,[ResourceInput("durationMinutes",.integer,"60"),description]),
                    RedwoodAction("删除告警","Delete alarm","/alarm/delete",alarm)]
        case .announcements:
            return row != nil && group == "announcements" && record["acknowledged"] as? Bool != true ? [RedwoodAction("标记为已确认","Acknowledge","/acknowledge",["announcementId":id])] : []
        case .tenant:
            guard group == "tenants", row != nil else { return [] }
            return [RedwoodAction("编辑自定义名称","Edit custom name","/updateCustomName",[:],[ResourceInput("defName",.text,record.valueText("defName"))]),RedwoodAction("编辑账号成本","Edit account cost","/updateAccountCost",[:],[ResourceInput("accountCost",.text,record.valueText("accountCost"))])]
        default: return []
        }
    }
}
