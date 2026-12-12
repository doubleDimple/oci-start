import SwiftUI
import AppKit

private struct ResourceListPosition {
    var child = ""
    var identityTab = "overview"
    var search = ""
    var pageNumber = 0
    var pageSize = 20
    var billingFilter = "ALL"
}

private struct ResourceNode: Identifiable {
    let id = UUID()
    let group: String
    let row: RedwoodRecord
    let parentPosition: ResourceListPosition
    var metricInput: RedwoodRecord? = nil
}

private struct ResourceMetricResponse {
    let query: RedwoodRecord
    let report: RedwoodRecord
}

@MainActor
private final class ResourceBrowser: ObservableObject {
    @Published var accounts: [TenantRegionOption] = []
    @Published var regions: [TenantRegionOption] = []
    @Published var account = ""
    @Published var scope = ""
    @Published var overview: RedwoodRecord = [:]
    @Published var trail: [ResourceNode] = []
    @Published var busy = false
    @Published var error = ""
    @Published var group = ""
    @Published var position = ResourceListPosition()
    private var pending: Task<Void,Never>?
    private var generation = UUID()

    func cancel() {
        pending?.cancel()
        generation = UUID()
        busy = false
    }

    private func run(_ operation: @escaping @MainActor () async throws -> Void) {
        cancel()
        let token = generation
        error = ""
        busy = true
        pending = Task { @MainActor in
            do { try await operation() }
            catch { if self.generation == token { self.error = error.localizedDescription } }
            if self.generation == token { self.busy = false }
        }
    }

    func start(service: RedwoodResourceService, page: RedwoodResourcePage, tenant: String?, region: String?, instance: String?) {
        overview = [:]
        trail = []
        group = page.groups[0]
        accounts = []
        regions = []
        account = ""
        scope = ""
        position = ResourceListPosition(pageSize: position.pageSize)
        run {
            let accounts = try await service.accounts()
            try Task.checkCancellation()
            self.accounts = accounts
            var wanted = tenant ?? ""
            if wanted.isEmpty, page == .instance, let instance = instance, !instance.isEmpty {
                let instances = try await service.instanceRows(tenant:"",match:instance)
                try Task.checkCancellation()
                guard let row = instances.first else { throw APIError.serverMessage(resourceText("找不到指定的实例。","The requested instance could not be found.")) }
                wanted = row.firstText("tenantIdStr","tenantId")
            }
            var parent = wanted
            if !wanted.isEmpty && !accounts.contains(where: { $0.id == wanted }) {
                let subject = try await service.context(wanted)
                try Task.checkCancellation()
                let parentId = subject.firstText("parenIdStr","parenId")
                let matching = accounts.filter { !$0.tenantId.isEmpty && $0.tenantId == subject.valueText("tenantId") }
                parent = accounts.contains(where: { $0.id == parentId }) ? parentId : (matching.count == 1 ? matching[0].id : "")
                guard !parent.isEmpty else { throw APIError.serverMessage(resourceText("找不到指定的账号。","The requested account could not be found.")) }
            }
            guard !parent.isEmpty else { return }
            self.account = parent
            try await self.selectRegion(service, page, parent, desired:region ?? wanted, instance:instance)
        }
    }

    private func selectRegion(_ service: RedwoodResourceService, _ page: RedwoodResourcePage, _ parent: String, desired: String, instance: String?) async throws {
        var regions = try await service.regions(parent)
        try Task.checkCancellation()
        if !regions.contains(where: { $0.id == parent }), let home = accounts.first(where: { $0.id == parent }) { regions.insert(home,at:0) }
        self.regions = regions
        if !desired.isEmpty {
            guard let match = regions.first(where: { $0.id == desired || $0.region == desired }) else {
                throw APIError.serverMessage(resourceText("此账号下找不到指定区域。","The requested region is unavailable for this account."))
            }
            scope = match.id
        } else { scope = parent }
        NavigationState.shared.setWorkspaceScope(PendingTenantListFilter(parentTenantId:parent,regionTenantId:scope))
        try await showOverview(service,page,instance:instance)
    }

    func selectAccount(_ id: String, service: RedwoodResourceService, page: RedwoodResourcePage) {
        guard !id.isEmpty, id != account else { return }
        account = id
        regions = []
        scope = ""
        reset(page)
        run { try await self.selectRegion(service,page,id,desired:"",instance:nil) }
    }

    func selectScope(_ id: String, service: RedwoodResourceService, page: RedwoodResourcePage) {
        guard id != scope, !id.isEmpty else { return }
        scope = id
        NavigationState.shared.setWorkspaceScope(PendingTenantListFilter(parentTenantId:account,regionTenantId:id))
        reset(page)
        run { try await self.showOverview(service,page,instance:nil) }
    }

    private func reset(_ page: RedwoodResourcePage) {
        overview = [:]
        trail = []
        group = page.groups[0]
        position = ResourceListPosition(pageSize: position.pageSize)
    }

    private func showOverview(_ service: RedwoodResourceService, _ page: RedwoodResourcePage, instance: String?) async throws {
        let value = try await service.overview(page:page,tenant:scope,instance:instance)
        try Task.checkCancellation()
        overview = value
        trail = []
        group = page.groups[0]
        position = ResourceListPosition(pageSize: position.pageSize)
        if page == .tenant || (page == .instance && instance?.isEmpty == false) {
            guard let row = RedwoodCatalog.rows(group,in:value).first else {
                throw APIError.serverMessage(resourceText("找不到指定资源。","The requested resource could not be found."))
            }
            try await append(service,page,group:group,row:row)
        }
    }

    func reload(service: RedwoodResourceService, page: RedwoodResourcePage) {
        guard !scope.isEmpty else {
            if !account.isEmpty { run { try await self.selectRegion(service,page,self.account,desired:"",instance:nil) } }
            return
        }
        let nodes = trail
        let currentPosition = position
        let currentGroup = group
        overview = [:]
        trail = []
        run {
            let updated = try await service.overview(page:page, tenant:self.scope)
            try Task.checkCancellation()
            self.overview = updated
            self.trail = []
            var parent = updated
            for node in nodes {
                self.position = node.parentPosition
                if let input = node.metricInput {
                    guard let report = try await service.write("/api/oci/monitoring/metrics/query",input) as? RedwoodRecord else { throw service.invalid }
                    try Task.checkCancellation()
                    self.metrics(ResourceMetricResponse(query:input,report:report))
                } else {
                    func identity(_ row: RedwoodRecord) -> String {
                        let strong = row.firstText("idStr","id","internalInvoiceId","commandId","digest","resourceId","name","index")
                        if !strong.isEmpty { return strong }
                        return RedwoodCatalog.keys(node.group).map { row.valueText($0) }.joined(separator:"|")
                    }
                    let found = RedwoodCatalog.rows(node.group,in:parent).filter { identity($0) == identity(node.row) }
                    guard found.count == 1 else { break }
                    try await self.append(service,page,group:node.group,row:found[0])
                }
                parent = self.trail.last?.row ?? [:]
            }
            self.group = currentGroup
            if self.trail.count == nodes.count { self.position = currentPosition }
        }
    }

    func open(_ group: String, row: RedwoodRecord, service: RedwoodResourceService, page: RedwoodResourcePage) {
        run { try await self.append(service,page,group:group,row:row) }
    }

    private func append(_ service: RedwoodResourceService, _ page: RedwoodResourcePage, group: String, row: RedwoodRecord) async throws {
        var result = try await service.detail(page:page,group:group,row:row,tenant:scope)
        if (page == .tenant || page == .instance) && group == "instances" {
            let id = row.firstText("tenantIdStr","tenantId")
            result["permissionContext"] = try await service.context(id)
            let child: RedwoodRecord = ["id":row.localResourceID, "instanceName":RedwoodCatalog.title(row,group:group),"localInstance":row.localResourceID]
            result["agentConfig"] = [child]
            result["commandHistory"] = [child]
        } else if page == .tenant && group == "tenants" {
            if redwoodGrants(row,"REGION_SUBSCRIBE") {
                result["limits"] = [["id":row.localResourceID,"homeRegion":row.valueText("region")]]
            }
            result["regions"] = overview["regions"]
            result["instances"] = overview["instances"]
        }
        try Task.checkCancellation()
        trail.append(ResourceNode(group:group,row:result,parentPosition:position))
        position = ResourceListPosition(pageSize: position.pageSize)
    }

    func back() {
        cancel()
        error = ""
        guard let node = trail.popLast() else { return }
        if trail.isEmpty { group = node.group }
        position = node.parentPosition
    }

    func metrics(_ response: ResourceMetricResponse) {
        trail.append(ResourceNode(group:"seriesResult",row:response.report,parentPosition:position,metricInput:response.query))
        position = ResourceListPosition(pageSize: position.pageSize)
    }
}

struct RedwoodResourcesView: View {
    let page: RedwoodResourcePage
    let tenantID: String?
    let instanceID: String?
    let region: String?
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    @StateObject private var browser = ResourceBrowser()
    @State private var action: RedwoodAction?
    @State private var resultText = ""
    private var pageSize: Int { browser.position.pageSize }
    private var billingFilter: String { browser.position.billingFilter }
    private func filterBinding<T>(_ key: WritableKeyPath<ResourceListPosition,T>) -> Binding<T> {
        Binding(get: { browser.position[keyPath:key] }, set: { value in
            browser.position[keyPath:key] = value
            browser.position.pageNumber = 0
        })
    }

    init(page: RedwoodResourcePage, tenantID: String? = nil, instanceID: String? = nil, region: String? = nil) {
        self.page = page
        self.tenantID = tenantID
        self.instanceID = instanceID
        self.region = region
    }

    private var service: RedwoodResourceService { RedwoodResourceService(baseURL:session.serverURL) }
    private var dark: Bool { appearance.isDarkEffective }
    private var routeKey: String { [page.rawValue,tenantID ?? "",instanceID ?? "",region ?? "",session.serverURL].joined(separator:"|") }
    private var current: ResourceNode? { browser.trail.last }
    private var identityDetail: Bool {
        (page == .tenant || page == .instance) && (current?.group == "tenants" || current?.group == "instances")
    }
    private var groups: [String] {
        if let node = current { return RedwoodCatalog.groups(in:node.row,among:RedwoodCatalog.children) }
        return page.groups
    }
    private var selectedGroup: String {
        let key = current == nil ? browser.group : browser.position.child
        return groups.contains(key) ? key : groups.first ?? ""
    }
    private var data: RedwoodRecord { current?.row ?? browser.overview }
    private var rows: [RedwoodRecord] {
        var items = RedwoodCatalog.rows(selectedGroup,in:data)
        if current == nil && billingFilter != "ALL" {
            if page == .invoices && selectedGroup == "invoices" { items = items.filter { $0.valueText("invoiceStatus") == billingFilter } }
            if page == .credits && selectedGroup == "credits" { items = items.filter { $0[billingFilter == "PROMO" ? "promotional" : "active"] as? Bool == true } }
        }
        let q = browser.position.search.trimmingCharacters(in:.whitespacesAndNewlines)
        if q.isEmpty { return items }
        return items.filter { row in RedwoodCatalog.keys(selectedGroup).contains { row.valueText($0).localizedCaseInsensitiveContains(q) } }
    }
    private var actions: [RedwoodAction] {
        guard !browser.overview.isEmpty else { return [] }
        return RedwoodAction.available(page:page,group:current?.group ?? selectedGroup,row:current?.row,
                                       ancestry:browser.trail.map { ($0.group,$0.row) },overview:browser.overview)
    }
    private var effectivePageNumber: Int { min(browser.position.pageNumber, max(0,(rows.count-1)/pageSize)) }
    private func start() { resultText = ""; browser.start(service:service,page:page,tenant:tenantID,region:region,instance:instanceID) }

    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            HStack {
                VStack(alignment:.leading,spacing:4) {
                    Text("Oracle Cloud Infrastructure").font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                    Text(page.title).font(.system(size:24,weight:.semibold))
                }
                Spacer()
                if browser.busy { ProgressView().scaleEffect(0.65).frame(width:23,height:23) }
                Button(action: { browser.scope.isEmpty && browser.account.isEmpty ? start() : browser.reload(service:service,page:page) }) {
                    Image(systemName:"arrow.clockwise")
                }.help(resourceText("刷新","Refresh"))
            }
            selectors
            if !browser.error.isEmpty { Text(browser.error).font(.callout).foregroundColor(AppTheme.danger).fixedSize(horizontal:false,vertical:true) }
            if !resultText.isEmpty { Text(resultText).font(.callout).foregroundColor(AppTheme.textSecondary(dark)) }
            ScrollView {
                VStack(alignment:.leading,spacing:14) {
                    if current == nil {
                        statistics
                        if (page == .invoices || page == .credits) && !browser.overview.isEmpty {
                            ResourceBillingPanel(page:page,overview:browser.overview,dark:dark)
                        }
                    }
                    if !browser.overview.isEmpty {
                        if let node = current, identityDetail {
                            RedwoodIdentityPanel(instance:node.group == "instances", row:node.row, navigate:navigate,
                                open:{ browser.open($0,row:$1,service:service,page:page) }, back:{ browser.back() },
                                refresh:{ browser.reload(service:service,page:page) }, metrics:{ queryInstanceMetrics(node.row) }, tab:$browser.position.identityTab)
                        } else if let node = current { recordCard(node) }
                        let warning = browser.overview.firstText(selectedGroup + "Warning","subscriptionWarning")
                        if !warning.isEmpty { Text(warning).font(.callout).foregroundColor(AppTheme.warning(dark)) }
                        if !identityDetail && !groups.isEmpty { collectionCard }
                    } else if !browser.busy && browser.error.isEmpty {
                        Text(browser.accounts.isEmpty ? resourceText("暂无 OCI 账号。","No OCI accounts are available.") : resourceText("选择账号以查看资源。","Select an account to view its resources.")).foregroundColor(AppTheme.textSecondary(dark)).padding()
                    }
                }.frame(maxWidth:.infinity,alignment:.leading)
            }
        }
        .padding(22).frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.topLeading)
        .foregroundColor(AppTheme.textPrimary(dark)).background(AppTheme.pageBg(dark))
        .onAppear { start() }
        .onChange(of:routeKey) { _ in start() }
        .onReceive(NotificationCenter.default.publisher(for:.ociReloadCurrentPage)) { _ in browser.reload(service:service,page:page) }
        .onDisappear { browser.cancel() }
        .sheet(item:$action) { selected in
            ResourceActionForm(action:selected,
                               context:current.map { RedwoodCatalog.title($0.row,group:$0.group) } ?? (browser.regions.first(where:{ $0.id == browser.scope })?.region ?? browser.scope),
                               onCancel:{ action = nil }, submitAction: { body in
                let value = try await service.write(selected.path.hasPrefix("/api/") ? selected.path : page.base + selected.path,body)
                if selected.path.hasSuffix("/metrics/query") {
                    guard let report = value as? RedwoodRecord, report["series"] is [RedwoodRecord] else { throw service.invalid }
                    return ResourceMetricResponse(query:body,report:report)
                }
                return value
            }, onSaved: { value in
                action = nil
                if let record = value as? ResourceMetricResponse {
                    resultText = ""
                    browser.metrics(record)
                } else {
                    resultText = resourceText("已提交更改。","Changes submitted.")
                    browser.reload(service:service,page:page)
                }
            }, tenant:browser.scope, loadQuestions:selected.path == "/api/oci/limits-increase/create" ? service.limitQuestions : nil)
        }
    }

    private var selectors: some View {
        HStack {
            Picker(resourceText("账号","Account"),selection:Binding(get:{ browser.account },set:{
                resultText = ""; browser.selectAccount($0,service:service,page:page)
            })) {
                if browser.account.isEmpty { Text(resourceText("选择账号","Select an account")).tag("") }
                ForEach(browser.accounts) { option in
                    Text(option.userName.isEmpty ? (option.tenancyName.isEmpty ? option.id : option.tenancyName) : option.userName).tag(option.id)
                }
            }
            Picker(resourceText("区域","Region"),selection:Binding(get:{ browser.scope },set:{
                resultText = ""; browser.selectScope($0,service:service,page:page)
            })) {
                if browser.scope.isEmpty { Text("—").tag("") }
                ForEach(browser.regions) { option in Text(option.region.isEmpty ? option.id : option.region).tag(option.id) }
            }
        }.frame(maxWidth:640,alignment:.leading)
    }

    @ViewBuilder private var statistics: some View {
        if let summary = browser.overview["summary"] as? RedwoodRecord {
            HStack(spacing:9) {
                ForEach(page.stats,id:\.self) { key in
                    VStack(alignment:.leading,spacing:6) {
                        Text(RedwoodCatalog.label(key)).font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                        HStack(alignment:.firstTextBaseline,spacing:4) {
                            Text(summary.valueText(key).isEmpty ? "—" : summary.valueText(key)).font(.system(size:20,weight:.semibold))
                            if ["totalAmount","totalDue","totalGranted","totalUsed","totalAvailable"].contains(key) { Text(summary.valueText("currencyCode")).font(.caption) }
                        }
                    }.frame(maxWidth:.infinity,alignment:.leading).padding(12).background(card)
                }
            }
        }
    }

    private var card: some View {
        RoundedRectangle(cornerRadius:AppTheme.cardRadius).fill(AppTheme.cardBg(dark))
            .overlay(RoundedRectangle(cornerRadius:AppTheme.cardRadius).strokeBorder(AppTheme.border(dark),lineWidth:1))
    }

    @ViewBuilder private var actionMenu: some View {
        if !actions.isEmpty {
            Menu(resourceText("操作","Actions")) { ForEach(actions) { item in Button(item.title) { action = item } } }
                .fixedSize().disabled(browser.busy)
        }
    }

    private func recordCard(_ node: ResourceNode) -> some View {
        VStack(alignment:.leading,spacing:12) {
            HStack {
                Button(action:{ browser.back(); resultText = "" }) { Image(systemName:"chevron.left") }.help(resourceText("返回","Back"))
                Text(node.group == "seriesResult" ? resourceText("查询结果","Query results") : RedwoodCatalog.title(node.row,group:node.group)).font(.headline).lineLimit(2)
                Spacer()
                if node.group == "invoices", node.row["isDisplayDownloadPdf"] as? Bool == true, !node.row.valueText("internalInvoiceId").isEmpty {
                    Button(resourceText("保存 PDF","Save PDF")) { saveInvoice(node.row) }
                }
                actionMenu
            }
            Divider()
            ForEach(RedwoodCatalog.keys(node.group).filter { !node.row.valueText($0).isEmpty },id:\.self) { key in
                HStack(alignment:.top) {
                    Text(RedwoodCatalog.label(key)).font(.caption).foregroundColor(AppTheme.textSecondary(dark)).frame(width:140,alignment:.leading)
                    Text(node.row.valueText(key)).font(.callout).fixedSize(horizontal:false,vertical:true)
                }.contextMenu { Button(resourceText("复制","Copy")) { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(node.row.valueText(key),forType:.string) } }
            }
            if node.group == "series", let points = node.row["points"] as? [RedwoodRecord], !points.isEmpty {
                ResourceMetricChart(points:points)
            }
            if node.group == "tenants" || node.group == "regions" {
                Button(resourceText("查看区域实例","View region instances")) {
                    NavigationState.shared.openInstances(parentId:browser.account,regionId:node.group == "regions" ? node.row.localResourceID : browser.scope)
                }
                if node.group == "tenants" {
                    Menu(resourceText("管理账号","Manage account")) {
                        Button(resourceText("账号管理","Account management")) { navigate(.tenantManage) }
                        Button(resourceText("订阅区域","Region subscriptions")) { navigate(.tenantSubscriptions) }
                        Button(resourceText("成本分析","Cost analysis")) { navigate(.tenantCost) }
                        Button(resourceText("流量","Traffic")) { navigate(.tenantTraffic) }
                        Button(resourceText("审计","Audit")) { navigate(.tenantAudit) }
                        Button(resourceText("用户","Users")) { navigate(.tenantUsers) }
                        Button(resourceText("开机任务","Launch jobs")) { NavigationState.shared.openBootTasks(parentId:browser.account,regionId:browser.scope) }
                    }.fixedSize()
                }
            }
        }.padding(16).background(card)
    }

    private var collectionCard: some View {
        VStack(alignment:.leading,spacing:10) {
            HStack {
                if groups.count > 1 {
                    Picker("",selection:Binding(get:{ selectedGroup },set:{
                        if current == nil { browser.group = $0 } else { browser.position.child = $0 }
                        browser.position.search = ""; browser.position.pageNumber = 0
                    })) { ForEach(groups,id:\.self) { key in Text(RedwoodCatalog.label(key)).tag(key) } }.labelsHidden().fixedSize()
                } else { Text(RedwoodCatalog.label(selectedGroup)).font(.headline) }
                Spacer()
                TextField(resourceText("筛选资源","Filter resources"),text:filterBinding(\.search)).frame(maxWidth:190)
                if current == nil { actionMenu }
            }
            if current == nil && ((page == .credits && selectedGroup == "credits") || (page == .invoices && selectedGroup == "invoices")) {
                let choices = page == .credits ? ["ALL","PROMO","ACTIVE"] : ["ALL","OPEN","PAST_DUE","PAYMENT_SUBMITTED","CLOSED"]
                Picker(resourceText("状态","Status"),selection:filterBinding(\.billingFilter)) {
                    ForEach(choices,id:\.self) { choice in Text(ResourceBillingPanel.statusLabel(choice)).tag(choice) }
                }.pickerStyle(SegmentedPickerStyle()).labelsHidden()
            }
            let columns = Array(RedwoodCatalog.keys(selectedGroup).prefix(3))
            HStack {
                ForEach(columns,id:\.self) { key in Text(RedwoodCatalog.label(key)).font(.caption).frame(maxWidth:.infinity,alignment:.leading) }
                Image(systemName:"chevron.right").hidden()
            }.foregroundColor(AppTheme.textSecondary(dark)).padding(8).background(AppTheme.cardSubtle(dark))
            let matches = rows
            let startIndex = effectivePageNumber * pageSize
            ForEach(Array(matches.dropFirst(startIndex).prefix(pageSize).enumerated()),id:\.offset) { entry in
                Button(action:{ browser.open(selectedGroup,row:entry.element,service:service,page:page) }) {
                    HStack {
                        ForEach(columns,id:\.self) { key in
                            Text(entry.element.valueText(key).isEmpty ? "—" : entry.element.valueText(key))
                                .font(.system(size:13)).lineLimit(1).frame(maxWidth:.infinity,alignment:.leading)
                        }
                        Image(systemName:"chevron.right").font(.caption).foregroundColor(AppTheme.brand(dark))
                    }.padding(.horizontal,8).padding(.vertical,5).contentShape(Rectangle())
                }.buttonStyle(PlainButtonStyle()).disabled(browser.busy)
                Divider()
            }
            if matches.isEmpty {
                Text(resourceText("没有匹配的资源。","No matching resources.")).font(.callout).foregroundColor(AppTheme.textSecondary(dark)).padding(8)
            } else {
                HStack {
                    Text("\(matches.count) " + resourceText("条","records")).font(.caption)
                    Spacer()
                    Picker(resourceText("每页","Per page"),selection:filterBinding(\.pageSize)) {
                        ForEach([10,20,50],id:\.self) { size in Text(String(size)).tag(size) }
                    }.fixedSize()
                    Button("‹") { browser.position.pageNumber = max(0,effectivePageNumber-1) }.disabled(effectivePageNumber == 0)
                    Text("\(effectivePageNumber+1) / \((matches.count+pageSize-1)/pageSize)").font(.caption)
                    Button("›") { browser.position.pageNumber = effectivePageNumber+1 }.disabled(startIndex+pageSize >= matches.count)
                }
            }
        }.padding(14).background(card)
    }

    private func queryInstanceMetrics(_ row: RedwoodRecord) {
        var fixed: RedwoodRecord = ["resourceId":row.valueText("instanceId"),"namespace":"oci_computeagent"]
        if !row.valueText("compartmentId").isEmpty { fixed["compartmentId"] = row.valueText("compartmentId") }
        action = RedwoodAction("查询实例指标","Query instance metrics","/api/oci/monitoring/metrics/query",fixed,[
            .choice("metricName",["CpuUtilization","MemoryUtilization","NetworksBytesIn","NetworksBytesOut","DiskBytesRead","DiskBytesWritten"]),
            .choice("statistic",["mean","max","min","sum"]),.choice("interval",["1m","5m","1h"]),ResourceInput("hours",.integer,"24")])
    }

    private func navigate(_ destination: NavID) {
        if destination == .instances { NavigationState.shared.openInstances(parentId:browser.account,regionId:browser.scope); return }
        NavigationState.shared.openWorkspace(PendingTenantListFilter(parentTenantId:browser.account,regionTenantId:browser.scope), destination:destination)
    }

    private func saveInvoice(_ row: RedwoodRecord) {
        let panel = NSSavePanel()
        panel.allowedFileTypes = ["pdf"]
        let number = row.valueText("invoiceNumber").components(separatedBy:CharacterSet.alphanumerics.inverted).filter { !$0.isEmpty }.joined(separator:"-")
        panel.nameFieldStringValue = (number.isEmpty ? "Invoice" : number) + ".pdf"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        let tenant = browser.scope
        let client = service
        Task { @MainActor in
            do { let data = try await client.pdf(tenant:tenant,invoice:row.valueText("internalInvoiceId")); try data.write(to:url,options:.atomic); resultText = resourceText("PDF 已保存。","PDF saved.") }
            catch { browser.error = error.localizedDescription }
        }
    }
}

struct ResourceActionForm: View {
    let action: RedwoodAction
    let context: String
    let onCancel: () -> Void
    let submitAction: (RedwoodRecord) async throws -> Any
    let onSaved: (Any) -> Void
    var tenant: String = ""
    var fieldLabel: (String) -> String = RedwoodCatalog.label
    var loadQuestions: ((RedwoodRecord) async throws -> [RedwoodRecord])? = nil
    @State private var questionScope: [String] = []
    @State private var questions: [RedwoodRecord] = []
    @State private var answers: [String:String] = [:]
    @State private var values: [String:String] = [:]
    @State private var errorText = ""
    @State private var saving = false
    @State private var confirmDelete = false

    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            Text(action.title).font(.title2)
            Text(context).font(.callout).foregroundColor(.secondary)
            Divider()
            ScrollView {
                VStack(alignment:.leading,spacing:12) {
                    ForEach(action.visibleFields(values)) { field in
                        let binding = Binding<String>(get:{ values[field.id] ?? field.initial },set:{ values[field.id] = $0 })
                        VStack(alignment:.leading,spacing:5) {
                            if field.kind == .toggle {
                                Toggle(fieldLabel(field.id),isOn:Binding(get:{ binding.wrappedValue == "true" },set:{ binding.wrappedValue = $0 ? "true" : "false" }))
                            } else {
                                Text(fieldLabel(field.id) + (field.required ? " *" : "")).font(.caption)
                                if field.kind == .choices {
                                    Picker("",selection:binding) {
                                        if !field.required { Text("—").tag("") }
                                        ForEach(field.options) { option in Text(option.title).tag(option.id) }
                                    }.labelsHidden()
                                } else if field.kind == .multipleChoices {
                                    ForEach(field.options) { option in
                                        Toggle(option.title, isOn: Binding(get: {
                                            binding.wrappedValue.components(separatedBy:"\n").contains(option.id)
                                        }, set: { selected in
                                            var choices = binding.wrappedValue.components(separatedBy:"\n").filter { !$0.isEmpty && $0 != option.id }
                                            if selected { choices.append(option.id) }
                                            binding.wrappedValue = choices.joined(separator:"\n")
                                        }))
                                    }
                                } else if field.kind == .multiline {
                                    TextEditor(text:binding).font(.system(size:12,design:.monospaced)).frame(minHeight:80)
                                } else if field.kind == .password {
                                    SecureField("",text:binding)
                                } else {
                                    TextField(field.kind == .list ? resourceText("用逗号分隔","Separate values with commas") : "",text:binding)
                                }
                            }
                        }
                    }
                    if !questions.isEmpty {
                        Text(resourceText("云端附加问卷","Cloud review questionnaire")).font(.headline)
                        ForEach(Array(questions.enumerated()),id:\.offset) { entry in
                            let question = entry.element
                            let key = question.localResourceID
                            let answer = Binding<String>(get:{ answers[key] ?? "" },set:{ answers[key] = $0 })
                            VStack(alignment:.leading,spacing:4) {
                                Text(question.valueText("questionText") + (question["isRequired"] as? Bool == true ? " *" : ""))
                                if let options = question["options"] as? [String:String], !options.isEmpty {
                                    Picker("",selection:answer) {
                                        Text("—").tag("")
                                        ForEach(options.keys.sorted(),id:\.self) { value in Text(options[value] ?? value).tag(value) }
                                    }.labelsHidden()
                                } else { TextField("",text:answer) }
                            }
                        }
                    }
                    if action.destructive {
                        Toggle(resourceText("确认对以上资源执行此操作。","Confirm this action on the resource shown above."),isOn:$confirmDelete)
                    }
                }.frame(maxWidth:.infinity,alignment:.leading)
            }
            if !errorText.isEmpty { Text(errorText).font(.callout).foregroundColor(.red).fixedSize(horizontal:false,vertical:true) }
            HStack { Spacer()
                Button(resourceText("取消","Cancel"),action:onCancel).disabled(saving)
                Button(saving ? resourceText("提交中…","Submitting…") : action.title, action:submit)
                    .disabled(saving || (action.destructive && !confirmDelete))
            }
        }.padding(22).frame(width:460,height:min(570, CGFloat(205 + action.fields.count * 58)))
    }

    private func submit() {
        guard !saving else { return }
        saving = true
        errorText = ""
        Task { @MainActor in
            defer { saving = false }
            do {
                var payload = try action.payload(values:values,tenant:tenant)
                if let load = loadQuestions {
                    let scope = [payload.valueText("tenantId"),payload.valueText("serviceName"),payload.valueText("limitName")]
                    guard payload["value"] as? Int ?? 0 > 0 else { throw APIError.serverMessage(resourceText("请输入大于零的目标限额。","Enter a positive target limit.")) }
                    if questionScope != scope {
                        questions = try await load(payload)
                        answers = [:]
                        questionScope = scope
                        if !questions.isEmpty { errorText = resourceText("请填写下方的云端附加问卷。","Complete the cloud review questionnaire below."); return }
                    }
                    var responses: [RedwoodRecord] = []
                    for question in questions {
                        let id = question.localResourceID
                        let answer = (answers[id] ?? "").trimmingCharacters(in:.whitespacesAndNewlines)
                        if answer.isEmpty && question["isRequired"] as? Bool == true { throw APIError.serverMessage(question.valueText("questionText")) }
                        if !answer.isEmpty { responses.append(["id":id,"answer":answer]) }
                    }
                    if !responses.isEmpty { payload["questionnaireResponses"] = responses }
                }
                let value = try await submitAction(payload)
                onSaved(value)
            } catch { errorText = error.localizedDescription }
        }
    }
}

private struct ResourceMetricChart: View {
    let points: [RedwoodRecord]
    var body: some View {
        let samples = points.compactMap { ($0["value"] as? NSNumber)?.doubleValue }.filter { $0.isFinite }
        VStack(alignment:.leading) {
            if let low = samples.min(), let high = samples.max(), samples.count > 1 {
                HStack { Text(String(format:"%.2f",low)); Spacer(); Text(String(format:"%.2f",high)) }.font(.caption).foregroundColor(.secondary)
                GeometryReader { box in
                    Path { path in
                        for (i,sample) in samples.enumerated() {
                            let x = CGFloat(i) / CGFloat(samples.count-1) * box.size.width
                            let fraction = high == low ? 0.5 : (sample-low)/(high-low)
                            let y = CGFloat(1-fraction) * box.size.height
                            let point = CGPoint(x:x,y:y)
                            if i == 0 { path.move(to:point) } else { path.addLine(to:point) }
                        }
                    }.stroke(AppTheme.sidebarActive,lineWidth:1.8)
                }.frame(height:88)
            }
        }
    }
}

private struct ResourceBillingPanel: View {
    let page: RedwoodResourcePage
    let overview: RedwoodRecord
    let dark: Bool

    static func statusLabel(_ status: String) -> String {
        switch status {
        case "ALL": return resourceText("全部","All")
        case "PROMO": return resourceText("促销赠金","Promotional")
        case "ACTIVE": return resourceText("有效","Active")
        case "OPEN": return resourceText("待支付","Open")
        case "PAST_DUE": return resourceText("已逾期","Past due")
        case "PAYMENT_SUBMITTED": return resourceText("已提交付款","Payment submitted")
        case "CLOSED": return resourceText("已结清","Closed")
        default: return status
        }
    }

    private struct Month: Identifiable {
        let id: String
        var settled = 0.0
        var credited = 0.0
        var due = 0.0
        var total: Double { settled + credited + due }
    }

    private var months: [Month] {
        var buckets: [String:Month] = [:]
        let summary = overview["summary"] as? RedwoodRecord ?? [:]
        let selectedCurrency = summary.valueText("currencyCode")
        for invoice in RedwoodCatalog.rows("invoices",in:overview) {
            if !selectedCurrency.isEmpty && !invoice.valueText("currencyCode").isEmpty && invoice.valueText("currencyCode") != selectedCurrency { continue }
            let raw = invoice.firstText("timeInvoice","timeInvoiceDue")
            let key = raw.count >= 7 ? String(raw.prefix(7)) : resourceText("无日期","Undated")
            func amount(_ field: String) -> Double { max(0,Double(invoice.valueText(field)) ?? 0) }
            let credited = amount("invoiceAmountCredited")
            let due = amount("invoiceAmountDue")
            var bucket = buckets[key] ?? Month(id:key)
            bucket.settled += max(0,amount("invoiceAmount") - credited - due)
            bucket.credited += credited
            bucket.due += due
            buckets[key] = bucket
        }
        return Array(buckets.values.sorted { $0.id < $1.id }.suffix(12))
    }
    private var distribution: [(String,Int)] {
        var counts: [String:Int] = [:]
        for row in RedwoodCatalog.rows("invoices",in:overview) {
            let key = row.valueText("invoiceStatus")
            counts[key.isEmpty ? resourceText("未知","Unknown") : key,default:0] += 1
        }
        return counts.sorted { $0.key < $1.key }.map { ($0.key,$0.value) }
    }
    private func surface<Content:View>(_ title: String,@ViewBuilder content:()->Content) -> some View {
        VStack(alignment:.leading,spacing:9) {
            Text(title).font(.headline)
            content()
        }.padding(14).frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.topLeading)
            .background(RoundedRectangle(cornerRadius:6).fill(AppTheme.cardBg(dark)).overlay(RoundedRectangle(cornerRadius:6).strokeBorder(AppTheme.border(dark),lineWidth:1)))
    }
    private func legend(_ name: String,_ color: Color) -> some View {
        HStack(spacing:4) { Circle().fill(color).frame(width:7,height:7); Text(name).font(.caption) }
    }
    @ViewBuilder var body: some View {
        if page == .invoices && !months.isEmpty {
            let list = months
            let maximum = max(1,list.map { $0.total }.max() ?? 1)
            let currency = (overview["summary"] as? RedwoodRecord)?.valueText("currencyCode") ?? ""
            HStack(alignment:.top,spacing:12) {
                surface(resourceText("月度账单","Monthly invoices") + (currency.isEmpty ? "" : " · " + currency)) {
                    HStack { legend(resourceText("已结清","Settled"),AppTheme.success); legend(resourceText("已抵扣","Credited"),AppTheme.brand(dark)); legend(resourceText("待付","Due"),AppTheme.danger) }
                    HStack(alignment:.bottom,spacing:4) {
                        ForEach(list) { month in
                            VStack(spacing:0) {
                                Rectangle().fill(AppTheme.danger).frame(height:CGFloat(month.due/maximum)*74)
                                Rectangle().fill(AppTheme.brand(dark)).frame(height:CGFloat(month.credited/maximum)*74)
                                Rectangle().fill(AppTheme.success).frame(height:CGFloat(month.settled/maximum)*74)
                            }.frame(maxWidth:30).help([month.id,currency,String(format:"%.2f",month.total)].joined(separator:" · "))
                        }
                        Spacer(minLength:0)
                    }.frame(height:76,alignment:.bottomLeading)
                    HStack { Text(list.first?.id ?? ""); Spacer(); Text(list.last?.id ?? "") }.font(.caption).foregroundColor(.secondary)
                }
                surface(resourceText("发票状态","Invoice status")) {
                    ForEach(distribution.indices,id:\.self) { index in
                        HStack { Text(Self.statusLabel(distribution[index].0)).font(.callout); Spacer(); Text(String(distribution[index].1)).font(.headline) }
                    }
                }
            }.fixedSize(horizontal:false,vertical:true)
        } else if page == .credits, let summary = overview["summary"] as? RedwoodRecord, let raw = Double(summary.valueText("usagePercent")),raw.isFinite {
            surface(resourceText("赠金使用率","Credit utilization")) {
                HStack { ProgressView(value:min(100,max(0,raw)),total:100); Text(String(format:"%.1f%%",raw)).font(.headline) }
                if !summary.valueText("nearestExpireAt").isEmpty { Text(resourceText("最近到期","Next expiry") + "  " + summary.valueText("nearestExpireAt")).font(.caption) }
            }
        }
    }
}
