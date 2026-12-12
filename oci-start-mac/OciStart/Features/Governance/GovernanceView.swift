import SwiftUI

private struct GovernanceDetail {
    let group: String
    let row: RedwoodRecord
    let parent: RedwoodRecord
}

struct GovernanceView: View {
    let workspace: GovernanceWorkspace
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    @State private var tab: GovernanceTab
    @State private var account = ""
    @State private var region = ""
    @State private var accounts: [TenantRegionOption] = []
    @State private var regions: [TenantRegionOption] = []
    @State private var report: RedwoodRecord = [:]
    @State private var dnsType = "ALL"
    @State private var dnsKeyword = ""
    @State private var history: [GovernanceDetail] = []
    @State private var selectedAction: RedwoodAction?
    @State private var search = ""
    @State private var filter: String
    @State private var secondaryFilter = "ALL"
    @State private var scopeReady = false
    @State private var warning = ""
    @State private var receipt = ""
    @State private var loading = false
    @State private var requestID = UUID()
    @State private var scopeRequestID = UUID()
    @State private var searchResult: RedwoodRecord?
    @State private var lastSearch: RedwoodRecord?

    init(workspace: GovernanceWorkspace) {
        self.workspace = workspace
        _tab = State(initialValue: workspace.tabs[0])
        _filter = State(initialValue:workspace.tabs[0] == .support ? "TECH" : "ALL")
    }
    private var service: RedwoodResourceService { RedwoodResourceService(baseURL: session.serverURL) }
    private var scope: String { region.isEmpty ? account : region }
    private var dark: Bool { appearance.isDarkEffective }
    private var detail: GovernanceDetail? { history.last }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 15) {
                HStack {
                    Text(workspace.title).font(.system(size: 24, weight: .semibold))
                    Spacer()
                    Button(resourceText("刷新", "Refresh")) {
                        if let item = detail, ["zones","incidents","recommendations","problems"].contains(item.group) { loadDetail(item) }
                        else if scopeReady { refresh() } else if account.isEmpty { loadAccounts() } else { changeAccount() }
                    }.disabled(loading)
                }
                if navigation.workspaceScope == nil {
                    HStack {
                    Picker(resourceText("账户", "Account"), selection: $account) {
                        Text(resourceText("选择账户", "Choose account")).tag("")
                        ForEach(accounts, id: \.id) { Text($0.label).tag($0.id) }
                    }
                    if !regions.isEmpty {
                        Picker(resourceText("区域", "Region"), selection: Binding(get:{ region },set:{ region = $0; refresh() })) {
                            Text(resourceText("主区域", "Home region")).tag("")
                            ForEach(regions, id: \.id) { Text($0.region).tag($0.id) }
                        }
                    }
                    }.frame(maxWidth: 720, alignment: .leading)
                } else if let active = accounts.first(where: { $0.id == account }) {
                    Text([active.label, regions.first(where: { $0.id == region })?.region].compactMap { $0 }.joined(separator: " · ")).font(.callout)
                }
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 18) {
                        ForEach(workspace.tabs) { item in
                            Button(action: {
                                if item != tab {
                                    tab = item
                                    filter = item == .support ? "TECH" : "ALL"
                                    secondaryFilter = "ALL"
                                    search = ""
                                    refresh()
                                }
                            }) {
                                Text(item.title).fontWeight(tab == item ? .semibold : .regular)
                                    .padding(.vertical, 8).overlay(Rectangle().fill(tab == item ? AppTheme.brand(dark) : Color.clear).frame(height: 2), alignment: .bottom)
                            }.buttonStyle(PlainButtonStyle())
                        }
                    }
                }
                if !warning.isEmpty { Text(warning).foregroundColor(AppTheme.danger).fixedSize(horizontal: false, vertical: true) }
                if !receipt.isEmpty { Text(receipt).foregroundColor(AppTheme.textSecondary(dark)) }
                if loading { ProgressView().controlSize(.small) }
                if let current = detail {
                    detailBody(current)
                } else if !scope.isEmpty && !report.isEmpty {
                    overviewBody
                } else if scope.isEmpty && !loading && warning.isEmpty {
                    Text(resourceText("请选择一个 OCI 账户。", "Select an OCI account to get started."))
                        .foregroundColor(AppTheme.textSecondary(dark))
                }
            }.padding(24).frame(maxWidth: .infinity, alignment: .topLeading)
        }
        .background(AppTheme.pageBg(dark)).foregroundColor(AppTheme.textPrimary(dark))
        .onAppear { loadAccounts() }
        .onChange(of: account) { _ in changeAccount() }
        .onChange(of: navigation.workspaceScope) { _ in
            if let active = navigation.workspaceScope, accounts.contains(where: { $0.id == active.parentTenantId }) {
                if account != active.parentTenantId { account = active.parentTenantId } else { changeAccount() }
            } else { loadAccounts() }
        }
        .onDisappear { requestID = UUID(); scopeRequestID = UUID() }
        .sheet(item: $selectedAction) { action in
            if action.path.hasSuffix("/support/create") {
                SupportTicketForm(service: service, tenantID: scope, initialType: filter,
                                  cancel: { selectedAction = nil }, saved: { finishAction(action, value: $0) })
            } else {
                ResourceActionForm(action: action, context: (accounts.first { $0.id == account }?.label ?? "") + " · " + tab.title,
                onCancel: { selectedAction = nil },
                submitAction: { body in
                    let request = try GovernanceActions.requestBody(action,body)
                    let value = try await service.write(action.path, request)
                    if action.path.hasSuffix("/query") {
                        guard let result = value as? RedwoodRecord, result["items"] is [RedwoodRecord] else { throw service.invalid }
                        await MainActor.run { lastSearch = request }
                    }
                    return value
                },
                onSaved: { value in finishAction(action, value: value) }, tenant: scope, fieldLabel:governanceLabel)
            }
        }
    }

    private var overviewBody: some View {
        VStack(alignment: .leading, spacing: 16) {
            let totals = report["summary"] as? RedwoodRecord ?? report
            if !report.isEmpty {
                HStack(spacing: 12) {
                    ForEach(tab.totals, id: \.self) { key in
                        VStack(alignment: .leading, spacing: 6) {
                            Text(governanceLabel(key)).font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                            Text(totals.valueText(key).isEmpty ? "—" : totals.valueText(key)).font(.title2)
                        }.frame(maxWidth: .infinity, alignment: .leading).padding(14).background(AppTheme.cardBg(dark))
                        .overlay(RoundedRectangle(cornerRadius: 6).stroke(AppTheme.border(dark)))
                    }
                }
            }
            HStack {
                TextField(resourceText("筛选当前列表", "Filter list"), text: $search).frame(maxWidth: 270)
                if !filterOptions.isEmpty {
                    Picker(filterTitle, selection: Binding(get:{ filter },set:{ filter = $0; refresh() })) {
                        ForEach(filterOptions,id:\.self) { Text($0).tag($0) }
                    }.frame(maxWidth:220)
                }
                if !secondaryOptions.isEmpty {
                    Picker(resourceText("状态","State"),selection:Binding(get:{ secondaryFilter },set:{ secondaryFilter = $0; refresh() })) {
                        ForEach(secondaryOptions,id:\.self) { Text($0).tag($0) }
                    }.frame(maxWidth:200)
                }
                Spacer()
                ForEach(GovernanceActions.available(tab, row: nil, group: "", overview: report)) { action in
                    Button(action.title) { selectedAction = action }
                }
            }
            ForEach(report["warnings"] as? [String] ?? [], id: \.self) { Text($0).font(.callout) }
            if let result = searchResult {
                if !result.valueText("query").isEmpty { Text(result.valueText("query")).font(.system(.callout,design:.monospaced)) }
                rowsTable(GovernanceTable("items",["displayName","resourceType","lifecycleState","compartmentId"]), record: result)
                if !result.valueText("nextPage").isEmpty {
                    Button(resourceText("加载更多结果", "Load more results")) { loadMoreSearch() }.disabled(loading)
                }
            }
            ForEach(tab.tables, id: \.key) { rowsTable($0, record: report) }
        }
    }

    private func rowsTable(_ table: GovernanceTable, record: RedwoodRecord) -> some View {
        let all = record[table.key] as? [RedwoodRecord] ?? []
        let rows = all.filter { row in detail != nil || search.isEmpty || table.columns.contains { display(row[$0]).localizedCaseInsensitiveContains(search) } }
        return VStack(alignment: .leading, spacing: 0) {
            Text(governanceLabel(table.key)).font(.headline).padding(12)
            HStack { ForEach(table.columns, id: \.self) { Text(governanceLabel($0)).font(.caption).fontWeight(.semibold).frame(maxWidth: .infinity, alignment: .leading) }; Spacer().frame(width: 12) }
                .padding(9).background(AppTheme.pageBg(dark))
            if rows.isEmpty && !loading { Text(resourceText("暂无记录", "No records")).padding(14).foregroundColor(AppTheme.textSecondary(dark)) }
            ForEach(rows.indices, id: \.self) { index in
                Button(action: { open(rows[index], group: table.key) }) {
                    HStack {
                        ForEach(table.columns, id: \.self) { key in
                            Text(display(rows[index][key])).font(.system(size: 13)).lineLimit(2).frame(maxWidth: .infinity, alignment: .leading)
                        }
                        Image(systemName: "chevron.right").font(.caption)
                    }.contentShape(Rectangle()).padding(9)
                }.buttonStyle(PlainButtonStyle())
                Divider()
            }
        }.background(AppTheme.cardBg(dark)).overlay(RoundedRectangle(cornerRadius: 6).stroke(AppTheme.border(dark)))
    }

    private func detailBody(_ entry: GovernanceDetail) -> some View {
        let row = entry.row
        return VStack(alignment: .leading, spacing: 12) {
            HStack {
                Button(resourceText("返回", "Back")) { requestID = UUID(); loading = false; _ = history.popLast() }
                Text(row.firstText("displayName","resourceName","title","name","ticketNumber","domain","emailAddress","id")).font(.title3)
                Spacer()
                let actions = GovernanceActions.available(tab, row: row, group: entry.group, overview: report, parent: entry.parent)
                if !actions.isEmpty {
                    Menu(resourceText("操作", "Actions")) {
                        ForEach(actions) { action in Button(action.title) { selectedAction = action } }
                    }.fixedSize()
                }
            }
            if entry.group == "zones" {
                HStack {
                    Picker(governanceLabel("rtype"), selection: Binding(get:{ dnsType }, set:{ dnsType = $0; loadDetail(entry) })) {
                        ForEach(["ALL","A","AAAA","CNAME","TXT","MX","NS","SRV","CAA"],id:\.self) { Text($0).tag($0) }
                    }.frame(maxWidth:200)
                    TextField(resourceText("域名关键词","Filter by domain"),text:$dnsKeyword,onCommit:{ loadDetail(entry) })
                    Button(resourceText("检索记录","Search records")) { loadDetail(entry) }
                }
            }
            ForEach(row.keys.sorted(), id: \.self) { key in
                if let children = row[key] as? [RedwoodRecord], !children.isEmpty {
                    rowsTable(GovernanceTable(key, childColumns(key, rows: children)), record: row)
                } else if !(row[key] is NSNull), !(row[key] is [RedwoodRecord]) {
                    HStack(alignment: .top) {
                        Text(governanceLabel(key)).foregroundColor(AppTheme.textSecondary(dark)).frame(width: 150, alignment: .leading)
                        Text(display(row[key])).fixedSize(horizontal: false, vertical: true)
                    }
                }
            }
        }.padding(16).background(AppTheme.cardBg(dark))
    }

    private var filterTitle: String {
        switch tab {
        case .support: return resourceText("工单类型","Request type")
        case .guardProblems: return resourceText("风险","Risk")
        default: return resourceText("状态","Status")
        }
    }
    private var secondaryOptions: [String] {
        switch tab {
        case .support: return ["ALL","ACTIVE","CLOSED"]
        case .guardProblems: return ["ALL","OPEN","RESOLVED","DISMISSED"]
        default: return []
        }
    }
    private var filterOptions: [String] {
        switch tab {
        case .advisor: return ["ALL","PENDING","DISMISSED","POSTPONED","IMPLEMENTED"]
        case .guardProblems: return ["ALL","CRITICAL","HIGH","MEDIUM","LOW"]
        case .support: return ["TECH","ACCOUNT","LIMIT"]
        default: return []
        }
    }

    private func childColumns(_ key: String, rows: [RedwoodRecord]) -> [String] {
        let preferred: [String]
        switch key {
        case "records": preferred = ["domain","rtype","ttl","rdata"]
        case "activities": preferred = ["activityAuthor","activityType","comments","timeCreated"]
        case "subscriptions": preferred = ["protocol","endpoint","lifecycleState"]
        case "alertRules": preferred = ["displayName","type","threshold","recipients"]
        case "actions": preferred = ["name","resourceType","status","actionType"]
        case "backends": preferred = ["name","ipAddress","port","weight"]
        default: preferred = ["displayName","name","description","lifecycleState","id"]
        }
        let available = preferred.filter { rows.first?[$0] != nil }
        return available.isEmpty ? Array((rows.first?.keys.sorted() ?? []).prefix(4)) : available
    }
    private func display(_ value: Any?) -> String {
        if let object = value as? RedwoodRecord { return object.keys.sorted().map { "\(governanceLabel($0)): \(display(object[$0]))" }.joined(separator: " · ") }
        if let list = value as? [Any] { return list.map { display($0) }.joined(separator: ", ") }
        guard let value = value, !(value is NSNull) else { return "—" }
        return ["value":value].valueText("value")
    }

    private func loadAccounts() {
        let id = UUID(); scopeRequestID = id
        Task { @MainActor in
            do {
                let values = try await service.accounts()
                guard id == scopeRequestID else { return }
                accounts = values
                if let active = navigation.workspaceScope {
                    guard values.contains(where: { $0.id == active.parentTenantId }) else { throw service.invalid }
                    if account == active.parentTenantId { changeAccount() } else { account = active.parentTenantId }
                }
            } catch { if id == scopeRequestID { warning = error.localizedDescription } }
        }
    }
    private func changeAccount() {
        let id = UUID(); scopeRequestID = id
        requestID = UUID()
        scopeReady = false; region = ""; regions = []; search = ""
        refresh()
        guard !account.isEmpty else { return }
        let parent = account
        let requested = navigation.workspaceScope?.regionTenantId ?? ""
        loading = true
        Task { @MainActor in
            do {
                let values = try await service.regions(parent)
                guard scopeRequestID == id else { return }
                regions = values.filter { $0.id != parent }
                if !requested.isEmpty && requested != parent {
                    guard regions.contains(where:{ $0.id == requested }) else {
                        throw APIError.serverMessage(resourceText("此账号下找不到指定区域。","The requested region is unavailable for this account."))
                    }
                    region = requested
                }
                scopeReady = true
                refresh()
            } catch {
                if scopeRequestID == id { warning = error.localizedDescription; loading = false }
            }
        }
    }
    private func refresh() {
        let id = UUID(); requestID = id
        searchResult = nil; lastSearch = nil; history = []; selectedAction = nil; report = [:]; warning = ""; receipt = ""
        guard scopeReady && !scope.isEmpty else { loading = false; return }
        loading = true
        var query = ["tenantId":scope]
        if tab == .support { query["problemType"] = filter; query["lifecycleState"] = secondaryFilter }
        if tab == .guardProblems && secondaryFilter != "ALL" { query["lifecycleDetail"] = secondaryFilter }
        if tab == .advisor && filter != "ALL" { query["status"] = filter }
        if tab == .guardProblems && filter != "ALL" { query["riskLevel"] = filter }
        let currentTab = tab
        let path = currentTab.endpoint
        Task { @MainActor [query] in
            do {
                try await service.requirePermission("BASIC_READ", tenant: query["tenantId"] ?? "")
                guard id == requestID else { return }
                let result = try await service.read(path, query)
                guard id == requestID else { return }
                guard var data = result as? RedwoodRecord,
                      currentTab.tables.allSatisfy({ data[$0.key] is [RedwoodRecord] })
                else { throw service.invalid }
                report = data
                if currentTab == .resources {
                    let types = try? await service.read("/api/oci/resource-search/types",query)
                    guard id == requestID else { return }
                    data["resourceTypes"] = types as? [String]
                    report = data
                } else if currentTab == .events {
                    let notifications = try? await service.read("/api/oci/ons/overview",query)
                    guard id == requestID else { return }
                    data["topics"] = (notifications as? RedwoodRecord)?["topics"]
                    report = data
                }
            } catch { if id == requestID { warning = error.localizedDescription } }
            if id == requestID { loading = false }
        }
    }

    private func open(_ row: RedwoodRecord, group: String) {
        let parent = detail?.row ?? [:]
        var item = row
        if group == "backendSets" { item["loadBalancerId"] = parent["id"] }
        let entry = GovernanceDetail(group:group,row:item,parent:parent)
        if group == "zones" { dnsType = "ALL"; dnsKeyword = "" }
        history.append(entry)
        loadDetail(entry)
    }

    private func loadDetail(_ entry: GovernanceDetail) {
        let id = UUID(); requestID = id; loading = false; warning = ""
        let group = entry.group, row = entry.row
        let path: String, key: String, value: String
        switch group {
        case "problems": (path,key,value) = ("/api/oci/cloud-guard/problem","problemId",row.valueText("id"))
        case "incidents": (path,key,value) = ("/api/oci/support/detail","incidentKey",row.valueText("key"))
        case "recommendations": (path,key,value) = ("/api/oci/advisor/actions","recommendationId",row.valueText("id"))
        case "zones": (path,key,value) = ("/api/oci/dns/records","zoneNameOrId",row.firstText("id","name"))
        default: return
        }
        var query = ["tenantId":scope, key:value]
        if group == "zones" { query["rtype"] = dnsType; query["keyword"] = dnsKeyword.trimmingCharacters(in:.whitespacesAndNewlines) }
        if group == "recommendations" && filter != "ALL" { query["status"] = filter }
        if group == "incidents" { query["problemType"] = row.valueText("problemType") }
        loading = true
        Task { @MainActor [query] in
            do {
                let result = try await service.read(path, query)
                guard id == requestID else { return }
                guard let addition = result as? RedwoodRecord else { throw service.invalid }
                history[history.count - 1] = GovernanceDetail(group: group, row: row.merging(addition) { _, updated in updated }, parent: entry.parent)
            } catch { if id == requestID { warning = error.localizedDescription } }
            if id == requestID { loading = false }
        }
    }

    private func finishAction(_ action: RedwoodAction, value: Any) {
        selectedAction = nil
        if action.path.hasSuffix("/query"), let result = value as? RedwoodRecord {
            searchResult = result
        } else if action.path.hasSuffix("/analyze"), let result = value as? RedwoodRecord {
            history.append(GovernanceDetail(group: "analysis", row: result, parent: [:]))
        } else {
            if action.path.contains("/dns/record/"), let zoneIndex = history.lastIndex(where: { $0.group == "zones" }) {
                let zone = history[zoneIndex]
                history = Array(history.prefix(zoneIndex + 1))
                loadDetail(zone)
            } else if let item = detail, (action.path.hasSuffix("/support/comment") || action.path.hasSuffix("/cloud-guard/problem/status")) {
                loadDetail(item)
            } else { refresh() }
            let result = value as? RedwoodRecord ?? [:]
            var messages = [action.title, result.firstText("messageId","ticketNumber","workRequestId","id")]
            if action.path.hasSuffix("/email-http/send") {
                for key in ["envelopeId","opcRequestId","recipientCount","suppressedRecipients","submittedAt"] where !result.valueText(key).isEmpty {
                    messages.append(governanceLabel(key) + " · " + result.valueText(key))
                }
            }
            let nameservers = result.valueText("nameservers")
            if !nameservers.isEmpty { messages.append(governanceLabel("nameservers") + " · " + nameservers) }
            let alertWarning = result.valueText("alertRuleWarning")
            if !alertWarning.isEmpty { messages.append(alertWarning) }
            receipt = messages.filter { !$0.isEmpty }.joined(separator:"\n")
        }
    }

    private func loadMoreSearch() {
        guard var body = lastSearch, let result = searchResult, !result.valueText("nextPage").isEmpty else { return }
        body["page"] = result.valueText("nextPage")
        let id = UUID(); requestID = id; loading = true
        Task { @MainActor [body] in
            do {
                let value = try await service.write("/api/oci/resource-search/query", body)
                guard id == requestID else { return }
                guard var next = value as? RedwoodRecord, let batch = next["items"] as? [RedwoodRecord] else { throw service.invalid }
                if next.valueText("nextPage") == result.valueText("nextPage") { next.removeValue(forKey:"nextPage") }
                next["items"] = (result["items"] as? [RedwoodRecord] ?? []) + batch
                searchResult = next
            } catch { if id == requestID { warning = error.localizedDescription } }
            if id == requestID { loading = false }
        }
    }
}

private struct SupportTicketForm: View {
    let service: RedwoodResourceService
    let tenantID: String
    let initialType: String
    let cancel: () -> Void
    let saved: (Any) -> Void
    @State private var kind = "TECH"
    @State private var severity = "MEDIUM"
    @State private var categories: [RedwoodRecord] = []
    @State private var category = ""
    @State private var subcategory = ""
    @State private var issue = ""
    @State private var title = ""
    @State private var notes = ""
    @State private var error = ""
    @State private var busy = false
    @State private var saving = false
    @State private var generation = UUID()

    private var subs: [RedwoodRecord] { children(categories, category, "subCategories") }
    private var issues: [RedwoodRecord] { children(subs, subcategory, "issueTypes") }

    private func children(_ options: [RedwoodRecord], _ id: String, _ key: String) -> [RedwoodRecord] {
        options.first { $0.valueText("key") == id }?[key] as? [RedwoodRecord] ?? []
    }
    private func choices(_ label: String, _ selection: Binding<String>, _ rows: [RedwoodRecord]) -> some View {
        Picker(label, selection: selection) {
            ForEach(rows.indices, id: \.self) { i in
                Text(rows[i].firstText("name","key")).tag(rows[i].valueText("key"))
            }
        }
    }
    @ViewBuilder private var classificationFields: some View {
            HStack {
                Picker(resourceText("问题类型", "Problem type"), selection: $kind) {
                    ForEach(["TECH","ACCOUNT","LIMIT"], id: \.self) { Text($0).tag($0) }
                }
                Picker(resourceText("严重程度", "Severity"), selection: $severity) {
                    ForEach(["LOW","MEDIUM","HIGH","CRITICAL"], id: \.self) { Text($0).tag($0) }
                }
            }
            if busy { ProgressView().controlSize(.small) }
            if !categories.isEmpty { choices(resourceText("类别", "Category"), $category, categories) }
            if !subs.isEmpty { choices(resourceText("子类别", "Subcategory"), $subcategory, subs) }
            if !issues.isEmpty { choices(resourceText("问题分类", "Issue"), $issue, issues) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(resourceText("新建支持工单", "Create support request")).font(.title2)
            Divider()
            classificationFields
            if categories.isEmpty && !busy {
                Button(resourceText("重新加载问题类别", "Reload support categories"), action: loadCategories)
            }
            TextField(resourceText("工单标题", "Title"), text: $title)
            Text(resourceText("问题描述", "Description")).font(.callout)
            TextEditor(text: $notes).frame(height: 100)
            if !error.isEmpty { Text(error).foregroundColor(AppTheme.danger) }
            Divider()
            HStack {
                Spacer()
                Button(resourceText("取消", "Cancel"), action: cancel)
                Button(resourceText("创建工单", "Create request"), action: submit)
                    .disabled(busy || category.isEmpty || title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || notes.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
            }
        }.padding(22).frame(width: 510).disabled(saving)
        .onAppear {
            if ["ACCOUNT","LIMIT"].contains(initialType) { kind = initialType } else { loadCategories() }
        }
        .onChange(of: kind) { _ in loadCategories() }
        .onChange(of: category) { _ in subcategory = subs.first?.valueText("key") ?? ""; issue = issues.first?.valueText("key") ?? "" }
        .onChange(of: subcategory) { _ in issue = issues.first?.valueText("key") ?? "" }
        .onDisappear { generation = UUID() }
    }

    private func loadCategories() {
        let token = UUID()
        generation = token
        busy = true
        error = ""
        categories = []
        category = ""; subcategory = ""; issue = ""
        let query = ["tenantId": tenantID, "problemType": kind]
        Task { @MainActor in
            do {
                let value = try await service.read("/api/oci/support/categories", query)
                guard token == generation else { return }
                guard let list = value as? [RedwoodRecord] else { throw service.invalid }
                categories = list
                category = list.first?.valueText("key") ?? ""
            } catch { if token == generation { self.error = error.localizedDescription } }
            if token == generation { busy = false }
        }
    }
    private func submit() {
        guard !saving else { return }
        let token = generation
        saving = true
        let payload: RedwoodRecord = ["tenantId": tenantID, "problemType": kind, "severity": severity,
            "categoryKey": category, "subCategoryKey": subcategory, "issueTypeKey": issue,
            "title": title.trimmingCharacters(in: .whitespacesAndNewlines), "description": notes.trimmingCharacters(in: .whitespacesAndNewlines)]
        Task { @MainActor in
            do {
                let result = try await service.write("/api/oci/support/create", payload)
                if token == generation { saved(result) }
            } catch { if token == generation { self.error = error.localizedDescription } }
            if token == generation { saving = false }
        }
    }
}
