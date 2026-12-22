import Foundation

/// Fixed identifiers come from the selected account and row. Editable fields match each API's request.
enum GovernanceActions {
    static func requestBody(_ action: RedwoodAction, _ input: RedwoodRecord) throws -> RedwoodRecord {
        var body = input
        if action.path.contains("/budgets/") {
            body.removeValue(forKey:"createInitialAlert")
            if let rawName = body["displayName"] as? String {
                let trimmedName = rawName.trimmingCharacters(in: .whitespacesAndNewlines)
                if !trimmedName.isEmpty {
                    let valid = trimmedName.count <= 100 && trimmedName.range(of: "^[a-zA-Z0-9._-]+$", options: .regularExpression) != nil
                    guard valid else {
                        throw APIError.serverMessage(resourceText("名称仅支持英文字母、数字及 . - _ 字符，且不超过 100 字符。", "Name may only contain letters, digits, and . - _ (max 100 characters)."))
                    }
                    body["displayName"] = trimmedName
                }
            }
            if let offset = body["budgetProcessingPeriodStartOffset"] as? Int, !(1...28).contains(offset) {
                throw APIError.serverMessage(resourceText("账单周期起始日须为 1 至 28。","Choose a billing cycle start day from 1 to 28."))
            }
            for key in ["amount","threshold","alertThreshold"] where body[key] != nil {
                guard let number = body[key] as? NSNumber, number.doubleValue > 0 else {
                    throw APIError.serverMessage(governanceLabel(key) + resourceText("必须大于零。"," must be greater than zero."))
                }
            }
        }
        guard action.path.hasSuffix("/resource-search/query") else { return body }
        switch input.valueText("mode") {
        case "CUSTOM":
            body["mode"] = "STRUCTURED"
            let query = input.valueText("customQuery").trimmingCharacters(in:.whitespacesAndNewlines)
            guard !query.isEmpty else { throw APIError.serverMessage(resourceText("请输入检索语句。","Enter a search query.")) }
            body["customQuery"] = query
            for field in ["keyword", "resourceType", "lifecycleState"] { body.removeValue(forKey:field) }
        case "FREETEXT":
            for field in ["customQuery", "resourceType", "lifecycleState"] { body.removeValue(forKey:field) }
        default:
            body.removeValue(forKey:"customQuery")
        }
        return body
    }

    static func available(_ tab: GovernanceTab, row: RedwoodRecord?, group: String,
                          overview: RedwoodRecord, parent: RedwoodRecord = [:]) -> [RedwoodAction] {
        let value = row ?? [:]
        let id = value.valueText("id")
        let name = ResourceInput("displayName", .text, value.valueText("displayName"))
        let notes = ResourceInput("description", .text, value.valueText("description"), required: false)
        let records = { (key: String) in overview[key] as? [RedwoodRecord] ?? [] }
        func action(_ zh: String, _ en: String, _ path: String, _ fixed: RedwoodRecord = [:], _ fields: [ResourceInput] = []) -> RedwoodAction {
            RedwoodAction(zh, en, "/api/oci/" + path, fixed, fields)
        }
        let pathFields: [ResourceInput] = [
            .choice("sourceType", ["IP","VNIC"]), ResourceInput("sourceAddress").when("sourceType",["IP"]), ResourceInput("sourceVnicId").when("sourceType",["VNIC"]),
            .choice("destType", ["IP","VNIC"]), ResourceInput("destAddress").when("destType",["IP"]), ResourceInput("destVnicId").when("destType",["VNIC"]),
            .choice("protocol", ["TCP","UDP","ICMP"]), ResourceInput("sourcePort",.integer,required:false).when("protocol",["TCP","UDP"]),
            ResourceInput("destPort",.integer,required:false).when("protocol",["TCP","UDP"]), ResourceInput("icmpType",.integer,"8").when("protocol",["ICMP"]),
            ResourceInput("icmpCode",.integer,"0").when("protocol",["ICMP"]), .init("biDirectional", .toggle, "true")
        ]
        switch (tab, row != nil) {
        case (.budgets, false):
            return [action("创建预算","Create budget","budgets/create",[:],[name,notes,.init("amount",.decimal),.init("budgetProcessingPeriodStartOffset",.integer,"1"),
                        .init("targetCompartmentId",required:false),.init("createInitialAlert",.toggle,"true"),
                        ResourceInput.choice("alertType",["ACTUAL","FORECAST"]).when("createInitialAlert",["true"]),
                        ResourceInput.choice("thresholdType",["PERCENTAGE","ABSOLUTE"]).when("createInitialAlert",["true"]),
                        ResourceInput("alertThreshold",.decimal,"80").when("createInitialAlert",["true"]),
                        ResourceInput("alertRecipients").when("createInitialAlert",["true"]),
                        ResourceInput("alertMessage",required:false).when("createInitialAlert",["true"])])]
        case (.budgets, true) where group == "budgets" || group == "alertRules":
            if group == "alertRules" {
                return [action("删除预警规则","Delete alert rule","budgets/alert-rule/delete",["budgetId":parent.valueText("id"),"alertRuleId":id])]
            }
            let key = ["budgetId":id]
            return [action("编辑预算","Edit budget","budgets/update",key,[name,notes,.init("amount",.decimal,value.valueText("amount")),.init("budgetProcessingPeriodStartOffset",.integer,value.valueText("budgetProcessingPeriodStartOffset"),required:false)]),
                    action("添加预警规则","Add alert rule","budgets/alert-rule/create",key,[.init("displayName",required:false),.choice("alertType",["ACTUAL","FORECAST"]),.choice("thresholdType",["PERCENTAGE","ABSOLUTE"]),.init("threshold",.decimal,"80"),.init("recipients"),.init("message",required:false)]),
                    action("删除预算","Delete budget","budgets/delete",key)]
        case (.resources, false):
            let reported = records("typeCounts").map { $0.valueText("resourceType") }
            let types = Set((overview["resourceTypes"] as? [String] ?? []) + reported).filter { !$0.isEmpty }.sorted()
            let type = ResourceInput.choice("resourceType",["ALL"] + types.filter { $0 != "ALL" }).when("mode",["STRUCTURED"])
            return [action("检索资源","Search resources","resource-search/query",["limit":50],[.choice("mode",["STRUCTURED","FREETEXT","CUSTOM"]),ResourceInput("keyword",required:false).when("mode",["STRUCTURED","FREETEXT"]),type,
                         ResourceInput.choice("lifecycleState",["ACTIVE_ONLY","ALL","RUNNING","STOPPED","AVAILABLE"]).when("mode",["STRUCTURED"]),
                         ResourceInput("customQuery",.multiline).when("mode",["CUSTOM"])])]
        case (.advisor, true) where group == "recommendations" || group == "actions":
            let resource = group == "actions"
            return [action("更新处理状态","Update status",resource ? "advisor/action/status" : "advisor/recommendation/status",
                           [resource ? "resourceActionId" : "recommendationId":id],[.choice("status",["PENDING","DISMISSED","POSTPONED"]),.init("postponeDays",.integer,required:false)])]
        case (.guardProblems, true) where group == "problems":
            return [action("更新风险状态","Update problem status","cloud-guard/problem/status",["problemId":id],[.choice("status",value.valueText("lifecycleDetail") == "OPEN" ? ["RESOLVED","DISMISSED"] : ["OPEN"]),.init("comment",required:false)])]
        case (.topics, false):
            return [action("创建主题","Create topic","ons/topic/create",[:],[.init("name"),notes])]
        case (.topics, true) where group == "topics" || group == "subscriptions":
            if group == "subscriptions" {
                let key = ["subscriptionId":id]
                let delete = action("删除订阅","Delete subscription","ons/subscription/delete",key)
                return value.valueText("lifecycleState") == "PENDING" ? [action("重发确认","Resend confirmation","ons/subscription/resend",key), delete] : [delete]
            }
            let key = ["topicId":value.valueText("topicId")]
            return [action("创建订阅","Create subscription","ons/subscription/create",key,[.choice("protocol",["EMAIL","CUSTOM_HTTPS","SLACK","PAGERDUTY"]),.init("endpoint")]),
                    action("发送测试消息","Publish message","ons/topic/publish",key,[.init("title",required:false),.init("body")]),
                    action("删除主题","Delete topic","ons/topic/delete",key)]
        case (.events, false):
            let templates = records("templates").map { item -> RedwoodRecord in
                var template = item
                let key = resourceText("labelZh","labelEn")
                template["displayName"] = item.firstText(key,"key")
                return template
            }
            let topic = records("topics").isEmpty ? ResourceInput("topicId") : .select("topicId",records("topics"),id:"topicId")
            return [action("创建事件规则","Create event rule","events/rule/create",[:],[name,notes,.select("templateKey",templates,id:"key",required:false),.init("condition",.multiline,required:false),topic,.init("isEnabled",.toggle,"true")])]
        case (.events, true) where group == "rules":
            let enabled = value["isEnabled"] as? Bool == true
            return [action(enabled ? "停用" : "启用",enabled ? "Disable" : "Enable","events/rule/toggle",["ruleId":id,"isEnabled":!enabled]),action("删除规则","Delete rule","events/rule/delete",["ruleId":id])]
        case (.support, false):
            return [action("新建支持工单","Create support request","support/create",[:],[.choice("problemType",["TECH","ACCOUNT","LIMIT"]),.choice("severity",["MEDIUM","LOW","HIGH","CRITICAL"]),.init("title"),.init("description"),.init("categoryKey"),.init("subCategoryKey"),.init("issueTypeKey")])]
        case (.support, true) where group == "incidents":
            guard value["isWritePermitted"] as? Bool != false else { return [] }
            return [action("更新工单","Update support request","support/comment",["incidentKey":value.valueText("key"),"problemType":value.valueText("problemType")],[.choice("actionType",["NOTES",value.valueText("lifecycleState") == "CLOSED" ? "REOPEN" : "CLOSE"]),.init("comments",.multiline)])]
        case (.paths, false):
            return [action("分析网络路径","Analyze network path","network-path/analyze",[:],pathFields),action("保存路径测试","Save path test","network-path/test/save",[:],[name]+pathFields)]
        case (.paths, true) where group == "tests":
            let source = value["sourceEndpoint"] as? RedwoodRecord ?? [:]
            let destination = value["destinationEndpoint"] as? RedwoodRecord ?? [:]
            let parameters = value["protocolParameters"] as? RedwoodRecord ?? [:]
            var saved: RedwoodRecord = ["sourceType":source.valueText("type"), "destType":destination.valueText("type"),
                                        "protocol":value.valueText("protocol"), "biDirectional":value["biDirectional"] as? Bool ?? true]
            saved["sourceAddress"] = source["address"]; saved["sourceVnicId"] = source["vnicId"]
            saved["destAddress"] = destination["address"]; saved["destVnicId"] = destination["vnicId"]
            for key in ["sourcePort","destPort","icmpType","icmpCode"] { saved[key] = parameters[key] }
            let fields = pathFields.map { field -> ResourceInput in
                let initial = field.kind == .toggle ? (saved[field.id] as? Bool == true ? "true" : "false") : saved.valueText(field.id)
                var filled = ResourceInput(field.id, field.kind, initial.isEmpty ? field.initial : initial,
                                           required:field.required, options:field.options)
                filled.condition = field.condition
                return filled
            }
            return [action("使用此测试分析","Analyze saved test","network-path/analyze",[:],fields),
                    action("删除路径测试","Delete path test","network-path/test/delete",["testId":id])]
        case (.schedules, false):
            return [action("创建调度","Create schedule","scheduler/create",[:],[name,notes,.choice("action",["START_RESOURCE","STOP_RESOURCE","BACKUP_RESOURCE"]),.choice("recurrenceType",["CRON","ICAL"]),.init("recurrenceDetails"),.select("resourceIds",records("candidateInstances"),multiple:true),.init("localTimeZone",.text,TimeZone.current.identifier)])]
        case (.schedules, true) where group == "schedules":
            let key = ["scheduleId":id], state = value.valueText("lifecycleState")
            var actions = [RedwoodAction]()
            if state == "ACTIVE" { actions.append(action("停用","Deactivate","scheduler/deactivate",key)) }
            if state == "INACTIVE" { actions.append(action("启用","Activate","scheduler/activate",key)) }
            actions.append(action("删除调度","Delete schedule","scheduler/delete",key))
            return actions
        case (.mail, false):
            return [action("发送邮件","Send email","email-http/send",[:],[.select("fromEmail",records("senders"),id:"emailAddress"),.init("fromName",required:false),.init("toEmails",.list),.init("ccEmails",.list,required:false),.init("bccEmails",.list,required:false),.init("subject"),.init("bodyText",.multiline,required:false),.init("bodyHtml",.multiline,required:false),.init("replyTo",required:false)])]
        case (.loadBalancers, false):
            return [action("创建负载均衡器","Create load balancer","load-balancer/create",[:],[name,.select("subnetIds",records("candidateSubnets"),multiple:true),.init("isPrivate",.toggle,"false"),.init("minBandwidthMbps",.integer,"10"),.init("maxBandwidthMbps",.integer,"10"),.init("listenerPort",.integer,"80"),.choice("listenerProtocol",["HTTP","TCP"]),.init("backendIp",required:false),.init("backendPort",.integer,required:false),.init("healthCheckPath",.text,"/")])]
        case (.loadBalancers, true):
            if group == "backends" {
                return [action("移除后端","Remove backend","load-balancer/backend/remove",["loadBalancerId":parent.valueText("loadBalancerId"),"backendSetName":parent.valueText("name"),"backendName":value.valueText("name")])]
            }
            if group == "backendSets" {
                return [action("添加后端","Add backend","load-balancer/backend/add",["loadBalancerId":parent.valueText("id"),"backendSetName":value.valueText("name")],[.init("ipAddress"),.init("port",.integer,"80"),.init("weight",.integer,"1")])]
            }
            return group == "loadBalancers" ? [action("删除负载均衡器","Delete load balancer","load-balancer/delete",["loadBalancerId":id])] : []
        case (.zones, false):
            return [action("创建区域","Create zone","dns/zone/create",[:],[.init("zoneName")])]
        case (.zones, true) where group == "zones" || group == "records":
            if group == "records" {
                guard value["isProtected"] as? Bool != true else { return [] }
                return [action("删除记录","Delete record","dns/record/delete",["zoneNameOrId":parent.firstText("id","name"),"domain":value.valueText("domain"),"rtype":value.valueText("rtype"),"rdata":value.valueText("rdata"),"recordHash":value.valueText("recordHash")])]
            }
            let key = ["zoneNameOrId":value.firstText("id","name")]
            let recordScope = ["zoneNameOrId":value.firstText("id","zoneId","name"),"zoneName":value.firstText("zoneName","name")]
            var actions = [action("添加 DNS 记录","Add DNS record","dns/record/add",recordScope,[.init("domain"),.choice("rtype",["A","AAAA","CNAME","TXT","MX","NS","SRV","CAA"]),.init("ttl",.integer,"300"),.init("rdata")])]
            if value["isProtected"] as? Bool != true { actions.append(action("删除区域","Delete zone","dns/zone/delete",key)) }
            return actions
        case (.databases, false):
            return [action("创建自治数据库","Create Autonomous Database","adb/create",[:],[name,.init("dbName"),.choice("dbWorkload",["OLTP","DW","AJD","APEX"]),.init("adminPassword",.password),.init("isFreeTier",.toggle,"true"),.init("isMtlsConnectionRequired",.toggle,"true"),.init("dbVersion",required:false)])]
        case (.databases, true) where group == "databases":
            let key = ["autonomousDatabaseId":id]
            var actions = [RedwoodAction]()
            if value.valueText("lifecycleState") == "STOPPED" { actions.append(action("启动","Start","adb/start",key)) }
            if value.valueText("lifecycleState") == "AVAILABLE" { actions += [action("停止","Stop","adb/stop",key),action("重启","Restart","adb/restart",key)] }
            actions.append(action("终止数据库","Terminate database","adb/delete",key))
            return actions
        default: return []
        }
    }
}
