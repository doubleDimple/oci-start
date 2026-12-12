import SwiftUI

/// Direct entry from the account sidebar or tenant tab strip into the existing native workflows.
struct TenantWorkspacePage: View {
    let nav: NavID
    let tenantID: String?
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var appearance: AppearanceController
    @StateObject private var model = TenantsViewModel()
    @State private var tenant: TenantItem?
    @State private var context: RedwoodRecord = [:]
    @State private var error = ""
    @State private var loading = false
    @State private var request = UUID()
    @State private var showLimits = false
    @State private var limitAction: RedwoodAction?
    @State private var limitOverview: RedwoodRecord = [:]
    @State private var limitDetail: RedwoodRecord?
    @State private var limitError = ""
    @State private var limitBusy = false
    @State private var limitRequest = UUID()
    private var service: RedwoodResourceService { RedwoodResourceService(baseURL:session.serverURL) }
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        Group {
            if loading { ProgressView() }
            else if !error.isEmpty {
                VStack(spacing: 12) {
                    Text(error)
                    Button(resourceText("重试", "Retry"), action: load)
                    Button(resourceText("返回租户列表", "Back to tenants")) { navigation.select(.tenants) }
                }
            } else if let account = tenant {
                page(account)
            } else {
                VStack(spacing: 12) {
                    Text(resourceText("请先选择一个 OCI 账户。", "Select an OCI account to continue."))
                    Button(resourceText("租户列表", "Tenants")) { navigation.select(.tenants) }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(AppTheme.pageBg(dark))
        .onAppear(perform: load)
        .onDisappear { request = UUID(); limitRequest = UUID() }
        .sheet(item: $model.activeSheet) { sheet in
            TenantSheetHost(sheet: sheet, model: model).environmentObject(session).environmentObject(appearance)
        }
        .background(Color.clear.sheet(item:$limitAction) { action in
            ResourceActionForm(action:action, context:[tenant?.displayName ?? "",limitOverview.valueText("homeRegion")].filter { !$0.isEmpty }.joined(separator:" · "),
                onCancel:{ limitAction = nil }, submitAction:{ try await service.write(action.path,$0) },
                onSaved:{ _ in limitAction = nil; loadLimits() }, tenant:tenantID ?? "",
                loadQuestions:action.path.hasSuffix("/create") ? service.limitQuestions : nil)
        })
    }

    @ViewBuilder private func page(_ item: TenantItem) -> some View {
        if model.bootPageParent != nil { TenantBootCreateView(model: model) }
        else if model.quotaParent != nil { TenantQuotaView(model: model) }
        else if model.detailParent != nil { TenantDetailView(model: model) }
        else if model.userManageParent != nil { TenantUserManageView(model: model) }
        else if model.regionSubParent != nil { TenantRegionSubView(model: model) }
        else if model.auditParent != nil { TenantAuditLogView(model: model) }
        else if model.costParent != nil { TenantCostView(model: model) }
        else if model.trafficParent != nil { TenantTrafficView(model: model) }
        else if nav == .tenantManage { management(item) }
        else { Color.clear.onAppear {
            if nav == .tenantCreateBoot { navigation.goBack() } else { navigation.select(.tenantDetail) }
        } }
    }

    private var permission: String {
        switch nav {
        case .tenantCreateBoot: return "INSTANCE_CREATE"
        case .tenantCost: return "COST_READ"
        case .tenantUsers: return "USER_READ"
        case .tenantSubscriptions: return "REGION_SUBSCRIBE"
        case .tenantAudit: return "AUDIT_READ"
        case .tenantTraffic: return "TRAFFIC_READ"
        default: return "BASIC_READ"
        }
    }

    private func load() {
        let token = UUID()
        request = token
        error = ""
        guard let id = tenantID, !id.isEmpty else { return }
        loading = true
        Task { @MainActor in
            do {
                var row = try await RedwoodResourceService(baseURL: session.serverURL).context(id)
                guard token == request else { return }
                guard ManagedTenantAccess.allows(permission, context: row) else {
                    throw APIError.serverMessage(resourceText("此账户未授权访问此页面。", "This account does not have permission to access this page."))
                }
                row["id"] = id
                let data = try JSONSerialization.data(withJSONObject: row)
                let item = try JSONDecoder().decode(TenantItem.self, from: data)
                guard item.id > 0 else { throw APIError.serverMessage(resourceText("无法读取租户。", "Could not read the tenancy.")) }
                switch nav {
                case .tenantCreateBoot: model.openBoot(item)
                case .tenantRegions: model.openRegionList(item)
                case .tenantUsers: model.openUsers(item)
                case .tenantSubscriptions: model.openRegionSub(item)
                case .tenantAudit: model.openAudit(item)
                case .tenantCost: model.openCost(item)
                case .tenantTraffic: model.openTrafficPage(item)
                default: break
                }
                context = row
                tenant = item
            } catch { if token == request { self.error = error.localizedDescription } }
            if token == request { loading = false }
        }
    }

    private func management(_ item: TenantItem) -> some View {
        let unmanaged = context.valueText("permissionMode").isEmpty
        return ScrollView {
            VStack(alignment: .leading, spacing: 18) {
                Text(item.displayName).font(.title)
                Text(resourceText("账户管理", "Account management")).font(.title2)
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 244), spacing: 14)], spacing: 14) {
                    if unmanaged { card("chart.bar", "账户配额", "Account quotas") { model.openQuota(item) } }
                    if ManagedTenantAccess.allows("REGION_SUBSCRIBE", context: context) {
                        card("arrow.up.right", "申请扩区与配额提额", "Region and service limit increases") { loadLimits() }
                    }
                    if ManagedTenantAccess.allows("TRAFFIC_READ", context: context) {
                        card("bell", "流量告警", "Traffic alerts") { model.openTraffic(item) }
                    }
                    if unmanaged { card("envelope", "邮箱设置", "Email settings") { model.openEmail(item) } }
                    if ManagedTenantAccess.allows("DOMAIN_SECURITY_MANAGE", context: context) {
                        card("person.2", "社交登录", "Social sign-in") { model.openSocial(item) }
                    }
                    card("square.and.arrow.up", "导出账户", "Export account") { model.openExportOne(item) }
                    card("trash", "删除账户", "Delete account") {
                        model.confirmDelete(item) { navigation.openWorkspace(nil, destination: .tenants) }
                    }
                }
                if showLimits { limitPanel }
            }.padding(22).frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func card(_ icon: String, _ zh: String, _ en: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Image(systemName: icon)
                Text(resourceText(zh, en)).font(.headline)
                Spacer()
                Image(systemName: "chevron.right").font(.caption)
            }.padding(16).frame(minHeight: 65).background(AppTheme.cardBg(dark))
                .overlay(RoundedRectangle(cornerRadius: 6).stroke(AppTheme.border(dark)))
        }.buttonStyle(PlainButtonStyle())
    }

    private var limitPanel: some View {
        let rows = RedwoodCatalog.rows("requests",in:limitOverview)
        return VStack(alignment:.leading,spacing:12) {
            HStack {
                Text(resourceText("配额申请","Limit increase requests")).font(.headline)
                Spacer()
                if limitBusy { ProgressView().scaleEffect(0.65).frame(width:20,height:20) }
                Button(resourceText("刷新","Refresh"),action:loadLimits).disabled(limitBusy)
                if let new = RedwoodAction.available(page:.tenant,group:"limits",row:limitOverview,ancestry:[],overview:[:]).first {
                    Button(new.title) { limitAction = new }.disabled(limitBusy)
                }
            }
            if !limitError.isEmpty { Text(limitError).foregroundColor(AppTheme.danger) }
            if let report = limitDetail {
                Divider()
                HStack {
                    Text(report.firstText("displayName","id")).font(.headline); Spacer()
                    if let cancel = RedwoodAction.available(page:.tenant,group:"requests",row:report,ancestry:[("limits",limitOverview)],overview:[:]).first {
                        Button(cancel.title) { limitAction = cancel }
                    }
                    Button(resourceText("返回列表","Back to list")) { limitRequest = UUID(); limitBusy = false; limitDetail = nil; limitError = "" }
                }
                ForEach(["lifecycleState","justification","timeCreated","timeResolution"].filter { !report.valueText($0).isEmpty },id:\.self) { key in
                    Text(RedwoodCatalog.label(key) + " · " + report.valueText(key))
                }
                ForEach(["items","comments"],id:\.self) { group in
                    ForEach(Array(RedwoodCatalog.rows(group,in:report).enumerated()),id:\.offset) { entry in
                        Text(RedwoodCatalog.keys(group).map { entry.element.valueText($0) }.filter { !$0.isEmpty }.joined(separator:" · "))
                    }
                }
            } else {
                if !limitOverview.valueText("warning").isEmpty { Text(limitOverview.valueText("warning")).foregroundColor(AppTheme.warning(dark)) }
                if !limitOverview.valueText("homeRegion").isEmpty { Text(limitOverview.valueText("homeRegion")).font(.caption) }
                if rows.isEmpty && !limitBusy && limitError.isEmpty { Text(resourceText("暂无申请","No requests")) }
                ForEach(Array(rows.enumerated()),id:\.offset) { entry in
                    Button(action:{ loadLimitDetail(entry.element) }) {
                        HStack { Text(entry.element.firstText("displayName","serviceName","id")); Spacer(); Text(entry.element.valueText("lifecycleState")); Image(systemName:"chevron.right") }
                    }.buttonStyle(PlainButtonStyle())
                    Divider()
                }
            }
        }.padding(14).background(AppTheme.cardBg(dark)).overlay(RoundedRectangle(cornerRadius:6).stroke(AppTheme.border(dark)))
    }

    private func loadLimits() {
        limitOverview = [:]
        limitDetail = nil
        loadLimitDetail(nil)
    }

    private func loadLimitDetail(_ row: RedwoodRecord?) {
        guard let id = tenantID, ManagedTenantAccess.allows("REGION_SUBSCRIBE",context:context) else { return }
        let token = UUID()
        limitRequest = token
        showLimits = true
        limitError = ""
        limitBusy = true
        Task { @MainActor in
            do {
                let response: Any
                if let row = row { response = try await service.read("/api/oci/limits-increase/detail",["tenantId":id,"requestId":row.localResourceID]) }
                else { response = try await service.read("/api/oci/limits-increase/overview",["tenantId":id]) }
                guard token == limitRequest else { return }
                guard let report = response as? RedwoodRecord else { throw service.invalid }
                if row == nil {
                    guard report["requests"] is [RedwoodRecord] else { throw service.invalid }
                    limitOverview = report
                } else { limitDetail = report }
            } catch { if token == limitRequest { limitError = error.localizedDescription } }
            if token == limitRequest { limitBusy = false }
        }
    }
}
