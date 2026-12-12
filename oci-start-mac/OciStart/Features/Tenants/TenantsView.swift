import SwiftUI
import AppKit

/// 原生租户管理（AppKit 壳 + SwiftUI 内容，与 Dashboard/Regions 同一路径）。
struct TenantsView: View {
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var navigation: NavigationState
    @State private var revealedNames: Set<Int64> = []
    @StateObject private var model = TenantsViewModel()

    private var dark: Bool { appearance.isDarkEffective }

    // 固定列（合计外的剩余宽度分给名称/自定义名/主区域）
    /// 代理绑定护盾列（对齐 Web：替换原 # 序号列）
    private let wProxy: CGFloat = 40
    private let wCost: CGFloat = 56
    private let wDays: CGFloat = 56
    private let wTask: CGFloat = 72
    private let wMulti: CGFloat = 56
    private let wType: CGFloat = 96
    private let wCreate: CGFloat = 68
    private let wTime: CGFloat = 128
    private let wStatus: CGFloat = 56
    private let wAction: CGFloat = 52
    private let hPad: CGFloat = 12
    private let minNameHidden: CGFloat = 88
    private let minNameShownFloor: CGFloat = 160
    private let minDefHidden: CGFloat = 96
    private let minDefShown: CGFloat = 72
    private let minRegionHidden: CGFloat = 88
    private let minRegionShown: CGFloat = 68

    /// 显示全名时压缩固定列，把宽度让给名称（单行不换行）
    private func colMetrics(namesHidden: Bool) -> (
        cost: CGFloat, days: CGFloat, task: CGFloat, multi: CGFloat,
        type: CGFloat, create: CGFloat, time: CGFloat,
        minName: CGFloat, minDef: CGFloat, minRegion: CGFloat
    ) {
        if namesHidden {
            return (wCost, wDays, wTask, wMulti, wType, wCreate, wTime,
                    minNameHidden, minDefHidden, minRegionHidden)
        }
        return (48, 48, 64, 44, 72, 52, 100,
                minNameShownFloor, minDefShown, minRegionShown)
    }

    /// 按 14pt 列表正文估算完整租户名单行宽度。
    private func estimatedNameWidth(for items: [TenantItem], floor: CGFloat) -> CGFloat {
        let longest = items.map(\.displayName).max(by: { $0.count < $1.count }) ?? ""
        // 中文偏宽、英文偏窄，取折中系数
        let estimated = CGFloat(longest.count) * 9.5 + 12
        return max(floor, min(estimated, 720))
    }

    private func fixedColsWidth(m: (
        cost: CGFloat, days: CGFloat, task: CGFloat, multi: CGFloat,
        type: CGFloat, create: CGFloat, time: CGFloat,
        minName: CGFloat, minDef: CGFloat, minRegion: CGFloat
    )) -> CGFloat {
        wProxy + m.cost + m.days + m.task + m.multi + m.type + m.create + m.time
            + wStatus + wAction + m.minName + m.minDef + m.minRegion + hPad * 2
    }

    var body: some View {
        Group {
            if model.showGcpBoot {
                GcpBootView { model.showGcpBoot = false }
            } else if let id = model.gcpInstancesTenantID {
                GcpInstancesView(tenantID: id, back: { model.gcpInstancesTenantID = nil }).id(id)
            } else if model.showGcpImport {
                GcpImportView { saved in
                    model.showGcpImport = false
                    if saved { Task { await model.reload() } }
                }
            } else if model.bootPageParent != nil {
                TenantBootCreateView(model: model).consolePageBack { model.closeBootCreate() }
            } else if model.userManageParent != nil {
                TenantUserManageView(model: model).consolePageBack { model.closeUserManage() }
            } else if model.regionSubParent != nil {
                TenantRegionSubView(model: model).consolePageBack { model.closeRegionSub() }
            } else if model.detailParent != nil {
                // Web 整页：/tenants/regionList → 租户详情
                TenantDetailView(model: model).consolePageBack { model.closeDetail() }
            } else if model.trafficParent != nil {
                // Web 整页：/monitor/homePage → 实例流量监控
                TenantTrafficView(model: model).consolePageBack { model.closeTrafficPage() }
            } else if model.auditParent != nil {
                // 审计日志：从弹框改为整页（对齐用户管理/流量查询）
                TenantAuditLogView(model: model).consolePageBack { model.closeAudit() }
            } else if model.costParent != nil {
                // Web 整页：/cost/costPage → 费用统计
                TenantCostView(model: model).consolePageBack { model.closeCost() }
            } else if model.quotaParent != nil {
                // 账号配额：从弹框改为整页（对齐审计日志/费用统计）
                TenantQuotaView(model: model).consolePageBack { model.closeQuota() }
            } else {
                listPage
            }
        }
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
        .onAppear { model.start() }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in
            if model.showGcpBoot || model.showGcpImport || model.gcpInstancesTenantID != nil { return }
            if let p = model.userManageParent {
                Task { await model.loadUsersAndGroups(p) }
            } else if let p = model.regionSubParent {
                Task { await model.refreshRegionSub(p) }
            } else if model.detailParent != nil {
                Task { await model.reloadDetail() }
            } else if let t = model.trafficParent {
                Task { await model.queryTraffic(t) }
            } else if model.auditParent != nil {
                model.reloadAudit()
            } else if let t = model.costParent {
                Task { await model.queryCost(t) }
            } else if model.quotaParent != nil {
                // 账号配额不自动查询，需用户点击「查询」
            } else {
                Task { await model.reload() }
            }
        }
        .sheet(item: $model.activeSheet) { sheet in
            TenantSheetHost(sheet: sheet, model: model)
                .environmentObject(appearance)
                .environmentObject(session)
        }
        .environmentObject(appearance)
    }

    private var listPage: some View {
        GeometryReader { proxy in
            PageScaffold(
                title: session.cloudProvider == 2 ? "GCP 账户" : "租户管理",
                systemImage: "person.2",
                content: {
                    VStack(spacing: 0) {
                        filterBar(width: proxy.size.width - AppTheme.pagePadding * 2)
                        listBody
                        PaginationBar(state: $model.pageState, disabled: model.isLoading) {
                            Task { await model.reload() }
                        }
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
            )
        }
    }

    // MARK: - Toolbar

    private var toolbar: some View {
        HStack(spacing: 8) {
            if let error = model.errorText, !error.isEmpty {
                PageErrorIndicator(message: error, retry: { Task { await model.reload() } })
            }
            PageToolbarIcon(title: model.namesHidden ? "显示名称" : "隐藏名称",
                            systemImage: model.namesHidden ? "eye" : "eye.slash") { model.namesHidden.toggle() }
            AppButton(title: resourceText("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary) {
                Task { await model.reload() }
            }.disabled(model.isLoading)
            if session.cloudProvider == 1 {
                Menu {
                    Button("导出全部") { model.openExportAll() }
                    Button("导入 JSON") { model.importJSON() }
                    Button("账号检测") { model.startAccountCheck() }
                } label: {
                    Text(resourceText("批量工具", "Bulk tools")).font(.system(size: 13, weight: .semibold)).padding(.horizontal, 8).frame(height: 32)
                }
                .menuStyle(BorderlessButtonMenuStyle()).fixedSize().help("更多操作")
            }
            AppButton(title: resourceText("添加 API", "Add API"), systemImage: "plus", kind: .primary) { model.openAdd() }
        }
    }

    private func filterBar(width: CGFloat) -> some View {
        AdaptiveListToolbar(
            compactBelow: 640,
            availableWidth: width,
            filters: {
                SearchField(
                    text: $model.searchText,
                    placeholder: resourceText("搜索租户别名、Tenancy 或主区域", "Search alias, tenancy or home region"),
                    onSubmit: { model.onSearchSubmit() },
                    maxWidth: 220
                )
                .onChange(of: model.searchText) { _ in model.onSearchChanged() }
            },
            actions: {
                toolbar
                if model.isLoading {
                    ProgressView().scaleEffect(0.7).frame(width: 20, height: AppInputStyle.height)
                } else {
                    Color.clear.frame(width: 1, height: AppInputStyle.height)
                }
            }
        )
        .zIndex(40)
    }


    // MARK: - List（铺满内容区）

    @ViewBuilder
    private var listBody: some View {
        if model.rows.isEmpty && !model.isLoading {
            EmptyStateView(
                icon: "person.2",
                title: "暂无租户",
                subtitle: model.searchText.isEmpty ? (session.cloudProvider == 2 ? "点击「API 导入」添加 GCP 凭据" : "点击「API 导入」添加 OCI 凭据") : "无匹配结果",
                actionTitle: model.searchText.isEmpty ? "API 导入" : "清除搜索",
                action: {
                    if model.searchText.isEmpty { model.openAdd() }
                    else { model.searchText = ""; model.onSearchSubmit() }
                }
            )
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(tableCardBackground)
        } else if model.rows.isEmpty && model.isLoading {
            VStack(spacing: 10) {
                Spacer()
                ProgressView()
                Text("加载中…")
                    .font(.system(size: 13))
                    .foregroundColor(AppTheme.textSecondary(dark))
                Spacer()
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(tableCardBackground)
        } else if session.cloudProvider == 1 {
            redwoodTenantsTable
        } else {
            GeometryReader { geo in
                let m = colMetrics(namesHidden: model.namesHidden)
                let nameNeed: CGFloat = model.namesHidden
                    ? m.minName
                    : estimatedNameWidth(for: model.rows, floor: m.minName)
                // 固定列用压缩后的值；名称列至少吃到单行全名所需宽度
                let baseFixed = fixedColsWidth(m: m) - m.minName + nameNeed
                let totalW = max(geo.size.width, baseFixed)
                let flexPool = max(0, totalW - baseFixed)
                // 剩余宽度：遮罩时名称/自定义名/区域分；展开时优先名称
                let nameShare: CGFloat = model.namesHidden ? 0.40 : 0.70
                let defShare: CGFloat = model.namesHidden ? 0.35 : 0.18
                let regionShare: CGFloat = 1 - nameShare - defShare
                let wName = nameNeed + flexPool * nameShare
                let wDef = m.minDef + flexPool * defShare
                let wRegion = m.minRegion + flexPool * regionShare
                let cols = TenantColWidths(
                    proxy: wProxy, name: wName, def: wDef, cost: m.cost, days: m.days,
                    task: m.task, region: wRegion, multi: m.multi, type: m.type,
                    create: m.create, time: m.time, status: wStatus, action: wAction, hPad: hPad
                )
                // 表头固定在顶部 + 仅纵向滚动。禁止双轴 ScrollView：内容矮于视口时
                // macOS 会把表格竖直居中，搜索栏和分页之间出现大块空白。
                let table = VStack(spacing: 0) {
                    headerRow(cols: cols, width: totalW)
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(Array(model.rows.enumerated()), id: \.element.id) { idx, row in
                                tenantRow(index: idx, item: row, cols: cols, width: totalW)
                            }
                        }
                    }
                }
                .frame(width: totalW, alignment: .topLeading)

                NativeFixedTrailingTable(contentWidth: totalW, viewportWidth: geo.size.width, height: geo.size.height) { table }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            .background(tableCardBackground)
        }
    }

    private var redwoodTenantsTable: some View {
        GeometryReader { geometry in
            let width = max(1000, geometry.size.width)
            let accountWidth = width - 866
            NativeFixedTrailingTable(contentWidth: width, viewportWidth: geometry.size.width, height: geometry.size.height) {
                VStack(spacing: 0) {
                    HStack(spacing: 0) {
                        colHeader(resourceText("代理 / 租户别名 / Tenancy", "Proxy / alias / tenancy"), accountWidth)
                        colHeader(resourceText("成本 / 活跃", "Cost / activity"), 82)
                        colHeader(resourceText("主区域", "Home region"), 130)
                        colHeader(resourceText("其他区域", "Other regions"), 88)
                        colHeader(resourceText("开机任务", "Boot tasks"), 86)
                        colHeader(resourceText("账户类型", "Account type"), 95)
                        colHeader(resourceText("API 权限", "API access"), 84)
                        colHeader(resourceText("状态", "Status"), 75)
                        Color.clear.frame(width: 198, height: 1)
                    }.padding(.horizontal, 14).frame(height: 40)
                    .background(AppTheme.inputBg(dark))
                    .modifier(NativeFixedTableActions(width: 198, trailingPadding: 14, background: AppTheme.inputBg(dark)) {
                        colHeader(resourceText("操作", "Actions"), 198)
                    })
                    ScrollView {
                        LazyVStack(spacing: 0) {
                            ForEach(model.rows) { item in redwoodRow(item, accountWidth: accountWidth) }
                        }
                    }
                }.frame(width: width, alignment: .topLeading)
            }
        }.background(AppTheme.cardBg(dark))
        .onChange(of: model.namesHidden) { _ in revealedNames.removeAll() }
    }

    private func openWorkspace(_ item: TenantItem, _ nav: NavID = .tenantDetail) {
        let id = String(item.id)
        navigation.openWorkspace(PendingTenantListFilter(parentTenantId: id, regionTenantId: id), destination: nav)
    }

    private func redwoodRow(_ item: TenantItem, accountWidth: CGFloat) -> some View {
        let display = model.namesHidden == revealedNames.contains(item.id)
        let mode = item.permissionMode.isEmpty ? resourceText("普通", "Standard") :
            (item.permissionMode == "managed-v1" ? resourceText("受限", "Restricted") : resourceText("未知", "Unknown"))
        return VStack(spacing: 0) {
            HStack(spacing: 0) {
                HStack(spacing: 6) {
                    proxyShieldCell(item, width: 20)
                    VStack(alignment: .leading, spacing: 4) {
                        HStack(spacing: 6) {
                            Button(item.defName.isEmpty ? (display ? item.displayName : item.maskedName) : item.defName) { openWorkspace(item) }
                                .foregroundColor(AppTheme.brand(dark)).font(.system(size: 14, weight: .semibold)).lineLimit(1)
                            Button(action: { model.openEditName(item) }) { Image(systemName: "pencil") }
                        }
                        Button(action: {
                            if !revealedNames.insert(item.id).inserted { revealedNames.remove(item.id) }
                        }) {
                            HStack(spacing: 5) {
                                Text(display ? item.displayName : item.maskedName).lineLimit(1)
                                Image(systemName: display ? "eye" : "eye.slash")
                            }.font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                        }
                    }
                }.frame(width: accountWidth, alignment: .leading)
                VStack(alignment: .leading, spacing: 3) {
                    costCell(item, width: 82)
                    Text(resourceText("活跃 ", "Active ") + item.activeDaysText + resourceText(" 天", " days")).font(.caption)
                }.frame(width: 82, alignment: .leading)
                Button(action: { openWorkspace(item) }) {
                    HStack(spacing: 4) {
                        Text(resourceText("主区", "Home")).font(.caption).foregroundColor(AppTheme.warning(dark))
                        Text(item.region.isEmpty ? "—" : item.region).font(.system(size: 11, design: .monospaced)).lineLimit(1)
                    }.padding(.horizontal, 5).frame(height: 24)
                        .overlay(RoundedRectangle(cornerRadius: 4).stroke(AppTheme.border(dark)))
                }.frame(width: 130, alignment: .leading)
                Button(item.hasChildren ? resourceText("查看区域", "View regions") : "—") { openWorkspace(item, .tenantRegions) }
                    .disabled(!item.hasChildren).frame(width: 88, alignment: .leading)
                StatusBadge(text: item.openTaskText, tone: item.openBootFlag ? .success : .neutral).frame(width: 86, alignment: .leading)
                typeCell(item, width: 95)
                StatusBadge(text: mode, tone: .neutral).frame(width: 84, alignment: .leading)
                StatusBadge(text: item.statusText, tone: item.isActive ? .success : .danger).frame(width: 75, alignment: .leading)
                Color.clear.frame(width: 198)
            }
            .buttonStyle(PlainButtonStyle()).padding(.horizontal, 14).frame(height: 57)
            .modifier(NativeFixedTableActions(width: 198, trailingPadding: 14, background: AppTheme.cardBg(dark)) {
                HStack(spacing: 5) {
                    tableAction(resourceText("管理", "Manage"), color: AppTheme.success) { openWorkspace(item) }
                    tableAction(resourceText("开机", "Boot"), color: AppTheme.textPrimary(dark)) { model.openBoot(item) }
                    tableAction(resourceText("删除", "Delete"), color: AppTheme.danger) { model.confirmDelete(item) }
                    actionCell(item, width: 30)
                }.frame(width: 198, alignment: .leading)
            })
            Divider()
        }
    }

    private func tableAction(_ title: String, color: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title).font(.system(size: 12, weight: .medium)).padding(.horizontal, 7).frame(height: 27)
                .foregroundColor(color).overlay(RoundedRectangle(cornerRadius: 4).stroke(color.opacity(0.5)))
        }.buttonStyle(PlainButtonStyle())
    }

    private var tableCardBackground: some View {
        AppTheme.cardBg(dark)
    }

    private func headerRow(cols: TenantColWidths, width: CGFloat) -> some View {
        HStack(spacing: 0) {
            HStack(spacing: 0) {
                // 对齐 Web：盾牌图标表头（绑定代理）
                Image(systemName: "shield.fill")
                    .font(.system(size: 11))
                    .foregroundColor(AppTheme.textSecondary(dark))
                    .frame(width: cols.proxy, alignment: .center)
                    .help("绑定代理")
                colHeader("名称", cols.name)
                colHeader("自定义名", cols.def)
                colHeader("费用", cols.cost)
                colHeader("活跃天", cols.days)
                colHeader("开机任务", cols.task)
                colHeader("主区域", cols.region)
            }
            HStack(spacing: 0) {
                colHeader("多区域", cols.multi)
                colHeader("类型", cols.type)
                colHeader("创建", cols.create)
                colHeader("创建时间", cols.time)
                colHeader("状态", cols.status)
                Color.clear.frame(width: cols.action, height: 1)
            }
        }
        .padding(.horizontal, cols.hPad)
        .padding(.vertical, 9)
        .frame(width: width, alignment: .leading)
        .background(AppTheme.inputBg(dark))
        .modifier(NativeFixedTableActions(width: cols.action, trailingPadding: cols.hPad, background: AppTheme.inputBg(dark)) {
            colHeader("操作", cols.action, align: .center)
        })
        .overlay(
            Rectangle().frame(height: 1).foregroundColor(AppTheme.border(dark).opacity(0.5)),
            alignment: .bottom
        )
    }

    private func tenantRow(index: Int, item: TenantItem, cols: TenantColWidths, width: CGFloat) -> some View {
        HStack(alignment: .center, spacing: 0) {
            HStack(alignment: .center, spacing: 0) {
                proxyShieldCell(item, width: cols.proxy)
                nameCell(item, width: cols.name)
                defNameCell(item, width: cols.def)
                costCell(item, width: cols.cost)
                cell(item.activeDaysText, cols.days)
                StatusBadge(text: item.openTaskText, tone: item.openBootFlag ? .success : .neutral)
                    .frame(width: cols.task, alignment: .leading)
                cell(item.region.isEmpty ? "—" : item.region, cols.region)
            }
            HStack(alignment: .center, spacing: 0) {
                cell(item.multiRegionText, cols.multi)
                typeCell(item, width: cols.type)
                bootCell(item, width: cols.create)
                cell(item.createdAt.isEmpty ? "—" : item.createdAt, cols.time, muted: true)
                StatusBadge(text: item.statusText, tone: item.isActive ? .success : .danger)
                    .frame(width: cols.status, alignment: .leading)
                Color.clear.frame(width: cols.action, height: 28)
            }
        }
        .padding(.horizontal, cols.hPad)
        .padding(.vertical, 9)
        .frame(width: width, alignment: .leading)
        .contentShape(Rectangle())
        .overlay(
            Rectangle().frame(height: 1).foregroundColor(AppTheme.border(dark).opacity(0.3)),
            alignment: .bottom
        )
        .background(
            (index % 2 == 1)
                ? AppTheme.hover(dark).opacity(0.18)
                : Color.clear
        )
        .modifier(NativeFixedTableActions(width: cols.action, trailingPadding: cols.hPad,
                                         background: index % 2 == 1 ? AppTheme.mix(AppTheme.hover(dark), fraction: 0.18, with: AppTheme.cardBg(dark)) : AppTheme.cardBg(dark)) {
            actionCell(item, width: cols.action)
        })
    }

    // MARK: - Cells

    /// 代理绑定护盾：橙=强制代理，绿=已绑定，灰=未绑定；点击快捷配置
    private func proxyShieldCell(_ item: TenantItem, width: CGFloat) -> some View {
        let color: Color
        let tip: String
        if item.proxyForce {
            color = Color(hex: dark ? "e67e22" : "d35400")
            tip = "强制代理已开启 · 点击配置"
        } else if item.proxyBound {
            color = Color(hex: dark ? "1abc9c" : "16a085")
            tip = "已绑定专属代理 · 点击配置"
        } else {
            color = Color(hex: dark ? "8b949e" : "95a5a6").opacity(dark ? 0.55 : 0.65)
            tip = "未绑定专属代理 · 点击配置"
        }
        return Button(action: { model.openProxyQuick(item) }) {
            Image(systemName: "shield.fill")
                .font(.system(size: 13))
                .foregroundColor(color)
                .frame(width: width, height: 28, alignment: .center)
                .contentShape(Rectangle())
        }
        .buttonStyle(PlainButtonStyle())
        .help(tip)
    }

    private func nameCell(_ item: TenantItem, width: CGFloat) -> some View {
        let shown = !model.namesHidden
        return Button(action: { model.namesHidden.toggle() }) {
            Text(shown ? item.displayName : item.maskedName)
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(AppTheme.textPrimary(dark))
                // 始终单行；展开时靠加宽名称列完整显示，禁止换行
                .lineLimit(1)
                .truncationMode(.tail)
                .frame(width: width, alignment: .leading)
                .frame(height: 28, alignment: .center)
        }
        .buttonStyle(PlainButtonStyle())
        .help(item.displayName)
    }

    private func defNameCell(_ item: TenantItem, width: CGFloat) -> some View {
        Button(action: { model.openEditName(item) }) {
            Text(item.defNameText)
                .font(.system(size: 14))
                .foregroundColor(AppTheme.sidebarActive)
                .lineLimit(1)
                .frame(width: width, alignment: .leading)
        }
        .buttonStyle(PlainButtonStyle())
    }

    private func costCell(_ item: TenantItem, width: CGFloat) -> some View {
        Button(action: { model.openEditCost(item) }) {
            Text(item.costText)
                .font(.system(size: 14))
                .foregroundColor(AppTheme.sidebarActive)
                .lineLimit(1)
                .frame(width: width, alignment: .leading)
        }
        .buttonStyle(PlainButtonStyle())
    }

    @ViewBuilder
    private func typeCell(_ item: TenantItem, width: CGFloat) -> some View {
        if item.accountTypeName != "未知", !item.accountTypeName.isEmpty {
            Button(action: { model.activeSheet = .accountDetail(item) }) {
                Text(item.typeText)
                    .font(.system(size: 14))
                    .foregroundColor(AppTheme.sidebarActive)
                    .lineLimit(1)
                    .frame(width: width, alignment: .leading)
            }
            .buttonStyle(PlainButtonStyle())
        } else {
            cell(item.typeText, width, muted: true)
        }
    }

    @ViewBuilder
    private func bootCell(_ item: TenantItem, width: CGFloat) -> some View {
        if item.cloudType == 1 {
            Button(action: { model.openBoot(item) }) {
                Text("创建")
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(.white)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 4)
                    .background(AppTheme.sidebarActive)
                    .cornerRadius(6)
            }
            .buttonStyle(PlainButtonStyle())
            .frame(width: width, alignment: .leading)
        } else {
            cell("—", width, muted: true)
        }
    }

    /// AppKit 三点按钮 + 窗内浮层（不使用 NSPopover，避免超出应用窗口）
    private func actionCell(_ item: TenantItem, width: CGFloat) -> some View {
        TenantActionEllipsisButton(dark: dark, item: item, model: model)
            .environmentObject(appearance)
            .frame(width: 30, height: 30)
            .frame(width: width, height: 30)
    }

    private func colHeader(_ title: String, _ w: CGFloat, align: Alignment = .leading) -> some View {
        Text(title)
            .lineLimit(1)
            .font(.system(size: AppTheme.bodySize, weight: .semibold))
            .foregroundColor(AppTheme.textSecondary(dark))
            .frame(width: w, alignment: align)
    }

    private func cell(_ text: String, _ w: CGFloat, bold: Bool = false, muted: Bool = false) -> some View {
        Text(text)
            .font(.system(size: muted ? 13 : 14, weight: bold ? .semibold : .regular))
            .foregroundColor(muted ? AppTheme.textSecondary(dark) : (AppTheme.textPrimary(dark)))
            .lineLimit(1)
            .frame(width: w, alignment: .leading)
    }
}

// MARK: - Column widths

private struct TenantColWidths {
    let proxy, name, def, cost, days, task, region, multi, type, create, time, status, action, hPad: CGFloat
}

// MARK: - AppKit ellipsis + 窗内浮层（绝不使用 NSPopover，保证在应用窗口内）

private enum TenantActionMenuLayout {
    static let width: CGFloat = 340
    static let vPad: CGFloat = 12
    static let titleH: CGFloat = 18
    static let gridGap: CGFloat = 8
    static let rowH: CGFloat = 36
    static let cols = 2
    static let margin: CGFloat = 10
    static let minHeight: CGFloat = 140
    static let gap: CGFloat = 6

    static func idealHeight(actionCount: Int) -> CGFloat {
        let rows = max(1, Int(ceil(Double(actionCount) / Double(cols))))
        let gridH = CGFloat(rows) * rowH + CGFloat(max(0, rows - 1)) * gridGap
        return vPad * 2 + titleH + 8 + gridH
    }

    /// 在 `container`（窗口 contentView）坐标系内计算面板 frame，严格夹紧不越界。
    static func panelFrame(button: NSView, in container: NSView, actionCount: Int) -> NSRect {
        let ideal = idealHeight(actionCount: actionCount)
        let btn = button.convert(button.bounds, to: container)
        let bounds = container.bounds.insetBy(dx: margin, dy: margin)

        var h = min(ideal, bounds.height)
        h = max(minHeight, h)

        // 水平：优先按钮左侧；不够则右侧；再夹紧
        var x = btn.minX - width - gap
        if x < bounds.minX {
            x = btn.maxX + gap
        }
        if x + width > bounds.maxX {
            x = bounds.maxX - width
        }
        x = max(bounds.minX, x)

        // 垂直：底部行优先向上展开（面板底对齐按钮上沿附近）；顶部行向下；中间居中。再夹紧。
        let spaceAbove = bounds.maxY - btn.maxY
        let spaceBelow = btn.minY - bounds.minY
        var y: CGFloat

        if spaceBelow < h * 0.35 {
            // 靠近底部：面板在按钮上方，底边贴近按钮顶
            y = btn.maxY + gap
            if y + h > bounds.maxY {
                h = max(minHeight, bounds.maxY - y)
            }
            if y + h > bounds.maxY {
                y = bounds.maxY - h
            }
        } else if spaceAbove < h * 0.35 {
            // 靠近顶部：面板在按钮下方
            y = btn.minY - h - gap
            if y < bounds.minY {
                y = bounds.minY
                h = max(minHeight, min(ideal, btn.minY - gap - bounds.minY))
            }
        } else {
            // 相对按钮垂直居中
            y = btn.midY - h / 2
            if y < bounds.minY { y = bounds.minY }
            if y + h > bounds.maxY { y = bounds.maxY - h }
        }

        // 最终夹紧
        if h > bounds.height { h = bounds.height }
        if y < bounds.minY { y = bounds.minY }
        if y + h > bounds.maxY { y = bounds.maxY - h }

        return NSRect(x: x, y: y, width: width, height: h)
    }
}

/// 全局单例：窗内操作菜单（列表页 / 租户详情页共用）。
/// 禁止全窗 ClickCatcher——若 dismiss 失败会整窗假死（控制台/侧栏全点不动）。
@MainActor
final class TenantActionMenuPresenter {
    static let shared = TenantActionMenuPresenter()

    /// 强引用直到 dismiss，避免 weak 丢失后浮层残留
    private var panelHost: NSView?
    private var keyMonitor: Any?
    private var mouseMonitor: Any?

    private init() {}

    var isPresented: Bool { panelHost != nil }

    func dismiss() {
        if let monitor = keyMonitor {
            NSEvent.removeMonitor(monitor)
            keyMonitor = nil
        }
        if let monitor = mouseMonitor {
            NSEvent.removeMonitor(monitor)
            mouseMonitor = nil
        }
        panelHost?.removeFromSuperview()
        panelHost = nil
    }

    /// 租户列表行菜单
    func toggle(
        from button: NSButton,
        item: TenantItem,
        model: TenantsViewModel,
        appearance: AppearanceController,
        dark: Bool
    ) {
        present(
            from: button,
            title: item.displayName,
            dark: dark,
            appearance: appearance,
            actions: TenantActionPanel.actions(for: item, model: model)
        )
    }

    /// 租户详情页行菜单（对齐 Web region_list dropdown）
    func toggleDetail(
        from button: NSButton,
        item: TenantItem,
        model: TenantsViewModel,
        appearance: AppearanceController,
        dark: Bool
    ) {
        present(
            from: button,
            title: item.displayName,
            dark: dark,
            appearance: appearance,
            actions: TenantActionPanel.detailActions(for: item, model: model)
        )
    }

    private func present(
        from button: NSButton,
        title: String,
        dark: Bool,
        appearance: AppearanceController,
        actions: [TenantActionItem]
    ) {
        if isPresented {
            dismiss()
            return
        }
        guard let window = button.window, let content = window.contentView else { return }
        dismiss()

        let frame = TenantActionMenuLayout.panelFrame(
            button: button,
            in: content,
            actionCount: actions.count
        )

        let root = TenantActionMenuContent(
            title: title,
            dark: dark,
            panelHeight: frame.height,
            actions: actions,
            onDismiss: { [weak self] in self?.dismiss() }
        )
        .environmentObject(appearance)

        let host = NSHostingView(rootView: root)
        host.frame = frame
        host.wantsLayer = true
        if let layer = host.layer {
            layer.cornerRadius = 12
            layer.masksToBounds = false
            layer.borderWidth = 1
            layer.borderColor = (dark
                ? NSColor(calibratedWhite: 1, alpha: 0.12)
                : NSColor(calibratedWhite: 0, alpha: 0.10)).cgColor
            layer.shadowColor = NSColor.black.cgColor
            layer.shadowOpacity = Float(dark ? 0.45 : 0.18)
            layer.shadowRadius = 14
            layer.shadowOffset = CGSize(width: 0, height: -3)
        }

        content.addSubview(host)
        panelHost = host

        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            if event.keyCode == 53 {
                self?.dismiss()
                return nil
            }
            return event
        }

        // 只监视、不吞事件，避免挡死顶栏/侧栏/返回
        mouseMonitor = NSEvent.addLocalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown]) { [weak self] event in
            guard let self = self, let host = self.panelHost else { return event }
            let loc = event.locationInWindow
            let frameInWindow = host.convert(host.bounds, to: nil)
            if !frameInWindow.contains(loc) {
                DispatchQueue.main.async { self.dismiss() }
            }
            return event
        }
    }
}

private struct TenantActionEllipsisButton: NSViewRepresentable {
    let dark: Bool
    let item: TenantItem
    @ObservedObject var model: TenantsViewModel
    @EnvironmentObject var appearance: AppearanceController

    func makeCoordinator() -> Coordinator {
        Coordinator(item: item, model: model, appearance: appearance, dark: dark)
    }

    func makeNSView(context: Context) -> NSButton {
        let button = TableActionButton(dark: dark)
        button.target = context.coordinator
        button.action = #selector(Coordinator.toggleMenu(_:))
        context.coordinator.button = button
        return button
    }

    func updateNSView(_ nsView: NSButton, context: Context) {
        context.coordinator.item = item
        context.coordinator.model = model
        context.coordinator.appearance = appearance
        context.coordinator.dark = dark
        (nsView as? TableActionButton)?.updateAppearance(dark: dark)
    }

    final class Coordinator: NSObject {
        var item: TenantItem
        var model: TenantsViewModel
        var appearance: AppearanceController
        var dark: Bool
        weak var button: NSButton?

        init(item: TenantItem, model: TenantsViewModel, appearance: AppearanceController, dark: Bool) {
            self.item = item
            self.model = model
            self.appearance = appearance
            self.dark = dark
        }

        @objc func toggleMenu(_ sender: NSButton) {
            let btn = sender
            let it = item
            let m = model
            let ap = appearance
            let d = dark
            DispatchQueue.main.async {
                TenantActionMenuPresenter.shared.toggle(
                    from: btn, item: it, model: m, appearance: ap, dark: d
                )
            }
        }
    }
}

// MARK: - 操作菜单数据 / UI

struct TenantActionItem: Identifiable {
    let id: String
    let title: String
    let systemImage: String
    let isDanger: Bool
    let action: () -> Void
}

@MainActor
enum TenantActionPanel {
    /// 租户列表操作栏
    static func actions(for item: TenantItem, model: TenantsViewModel) -> [TenantActionItem] {
        var list: [TenantActionItem] = []
        if item.cloudType == 1, !item.isTransferred {
            // 暂停租户 AI 对话入口，待服务恢复后再启用。
            // if item.supportAI == 1 {
            //     list.append(TenantActionItem(id: "ai", title: "AI", systemImage: "sparkles", isDanger: false) {
            //         model.openAI(item)
            //     })
            // }
            list.append(contentsOf: [
                TenantActionItem(id: "boot", title: "创建开机", systemImage: "plus.circle", isDanger: false) { model.openBoot(item) },
                TenantActionItem(id: "upd", title: "更新信息", systemImage: "arrow.clockwise", isDanger: false) { model.updateTenantSSE(item) },
                TenantActionItem(id: "region", title: "租户详情", systemImage: "info.circle", isDanger: false) { model.openRegionList(item) },
                TenantActionItem(id: "sub", title: "区域订阅", systemImage: "globe", isDanger: false) { model.openRegionSub(item) },
                TenantActionItem(id: "users", title: "用户管理", systemImage: "person.2", isDanger: false) { model.openUsers(item) },
                TenantActionItem(id: "traffic", title: "流量预警", systemImage: "bell", isDanger: false) { model.openTraffic(item) },
                TenantActionItem(id: "tsearch", title: "流量查询", systemImage: "chart.bar", isDanger: false) { model.openTrafficPage(item) },
                TenantActionItem(id: "audit", title: "审计日志", systemImage: "doc.text", isDanger: false) { model.openAudit(item) },
                TenantActionItem(id: "cost", title: "账号费用", systemImage: "creditcard", isDanger: false) {
                    model.openCost(item)
                },
                TenantActionItem(id: "export", title: "导出租户", systemImage: "square.and.arrow.down", isDanger: false) { model.openExportOne(item) },
                TenantActionItem(id: "email", title: "邮箱服务", systemImage: "envelope", isDanger: false) { model.openEmail(item) },
                TenantActionItem(id: "social", title: "社媒配置", systemImage: "link", isDanger: false) { model.openSocial(item) },
                TenantActionItem(id: "quota", title: "查看配额", systemImage: "chart.bar", isDanger: false) { model.openQuota(item) }
            ])
        } else if item.cloudType == 2 {
            list.append(TenantActionItem(id: "detail", title: "租户详情", systemImage: "info.circle", isDanger: false) {
                model.openRegionList(item)
            })
        }
        list.append(TenantActionItem(id: "del", title: "删除", systemImage: "trash", isDanger: true) {
            model.confirmDelete(item)
        })
        return list
    }

    /// 租户详情页行菜单（Web tenant_region_list dropdown）
    static func detailActions(for item: TenantItem, model: TenantsViewModel) -> [TenantActionItem] {
        var list: [TenantActionItem] = []
        if item.cloudType == 1 {
            // 暂停租户 AI 对话入口，待服务恢复后再启用。
            // if item.supportAI == 1 {
            //     list.append(TenantActionItem(id: "ai", title: "AI", systemImage: "sparkles", isDanger: false) {
            //         model.openAI(item)
            //     })
            // }
            list.append(contentsOf: [
                TenantActionItem(id: "sync", title: "同步", systemImage: "arrow.2.circlepath", isDanger: false) {
                    model.syncDetailRow(item)
                },
                TenantActionItem(id: "boot", title: "创建开机", systemImage: "plus.circle", isDanger: false) {
                    model.openBoot(item)
                },
                TenantActionItem(id: "findboot", title: "抢机任务", systemImage: "play.circle", isDanger: false) {
                    model.openBootTaskList(item)
                },
                TenantActionItem(id: "vol", title: "磁盘管理", systemImage: "externaldrive", isDanger: false) {
                    model.openVolumes(item)
                },
                TenantActionItem(id: "rules", title: "安全规则", systemImage: "shield", isDanger: false) {
                    model.openSecurityRules(item)
                },
                TenantActionItem(id: "ins", title: "实例列表", systemImage: "desktopcomputer", isDanger: false) {
                    model.openInstancesList(item)
                },
                TenantActionItem(id: "mysql", title: "数据库", systemImage: "cylinder", isDanger: false) {
                    model.openMysql(item)
                }
            ])
        } else if item.cloudType == 2 {
            list.append(contentsOf: [
                TenantActionItem(id: "boot", title: "创建开机", systemImage: "plus.circle", isDanger: false) {
                    model.openBoot(item)
                },
                TenantActionItem(id: "sync", title: "同步", systemImage: "arrow.2.circlepath", isDanger: false) {
                    model.syncDetailRow(item)
                }
            ])
        }
        return list
    }
}

/// 窗内菜单内容（两列网格，限高可滚动）
struct TenantActionMenuContent: View {
    var title: String = ""
    let dark: Bool
    var panelHeight: CGFloat = 420
    let actions: [TenantActionItem]
    let onDismiss: () -> Void

    @EnvironmentObject private var appearance: AppearanceController

    private let columns = [
        GridItem(.flexible(), spacing: 8),
        GridItem(.flexible(), spacing: 8)
    ]

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            if !title.isEmpty {
                Text(title)
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(AppTheme.textSecondary(dark))
                    .lineLimit(1)
                    .padding(.horizontal, 2)
            }

            ScrollView {
                LazyVGrid(columns: columns, spacing: 8) {
                    ForEach(actions) { act in
                        Button(action: {
                            onDismiss()
                            DispatchQueue.main.asyncAfter(deadline: .now() + 0.08) {
                                act.action()
                            }
                        }) {
                            HStack(spacing: 6) {
                                Image(systemName: act.systemImage)
                                    .font(.system(size: 11, weight: .semibold))
                                    .frame(width: 14)
                                Text(act.title)
                                    .font(.system(size: 14, weight: .medium))
                                    .lineLimit(1)
                                Spacer(minLength: 0)
                            }
                            .foregroundColor(act.isDanger ? Color(hex: "f85149") : (AppTheme.textPrimary(dark)))
                            .padding(.horizontal, 10)
                            .padding(.vertical, 9)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .background(
                                RoundedRectangle(cornerRadius: 8)
                                    .fill(act.isDanger
                                          ? Color(hex: "f85149").opacity(0.1)
                                          : AppTheme.hover(dark).opacity(dark ? 0.55 : 0.7))
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 8)
                                    .stroke(AppTheme.border(dark).opacity(0.55), lineWidth: 1)
                            )
                        }
                        .buttonStyle(PlainButtonStyle())
                    }
                }
            }
        }
        .padding(12)
        .frame(width: TenantActionMenuLayout.width, height: panelHeight, alignment: .topLeading)
        .background(AppTheme.pageBg(dark))
        .cornerRadius(12)
    }
}

// MARK: - Shared table trailing column (macOS 11)

private struct NativeTableTrailingInset: EnvironmentKey {
    static let defaultValue: CGFloat = 0
}
private extension EnvironmentValues {
    var nativeTableTrailingInset: CGFloat {
        get { self[NativeTableTrailingInset.self] }
        set { self[NativeTableTrailingInset.self] = newValue }
    }
}

/// Retains the existing single vertical scroll view. The native clip bounds
/// supply the trailing overlay offset; row heights never need syncing.
struct NativeFixedTrailingTable<Content: View>: View {
    let contentWidth: CGFloat
    let viewportWidth: CGFloat
    let height: CGFloat
    @ViewBuilder var content: () -> Content
    @State private var measuredTrailingInset: CGFloat?

    private var overflow: CGFloat { max(0, contentWidth - viewportWidth) }
    private var trailingInset: CGFloat { overflow > 0.5 ? (measuredTrailingInset ?? overflow) : 0 }

    var body: some View {
        NativeHorizontalTable(contentWidth: contentWidth, viewportWidth: viewportWidth, height: height) {
            content()
                .background(NativeTableScrollProbe { inset in
                    // Hover transitions must not animate scroll compensation.
                    var transaction = Transaction()
                    transaction.animation = nil
                    transaction.disablesAnimations = true
                    withTransaction(transaction) { measuredTrailingInset = inset }
                })
        }
        .environment(\.nativeTableTrailingInset, trailingInset)
    }
}

/// On macOS 11, a SwiftUI named coordinate space can retain its original frame
/// while the containing NSClipView scrolls. Observe the actual clip instead.
private struct NativeTableScrollProbe: NSViewRepresentable {
    let onChange: (CGFloat) -> Void

    func makeNSView(context: Context) -> NativeTableScrollProbeView {
        let view = NativeTableScrollProbeView()
        view.onChange = onChange
        return view
    }

    func updateNSView(_ view: NativeTableScrollProbeView, context: Context) {
        view.onChange = onChange
        view.refresh()
    }

    static func dismantleNSView(_ view: NativeTableScrollProbeView, coordinator: ()) {
        view.stopObserving()
        view.onChange = nil
    }
}

private final class NativeTableScrollProbeView: NSView {
    var onChange: ((CGFloat) -> Void)?
    private weak var observedScroll: NSScrollView?
    private var measurementQueued = false
    private var lastInset: CGFloat?

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func viewDidMoveToSuperview() {
        super.viewDidMoveToSuperview()
        refresh()
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        if window == nil { stopObserving() } else { refresh() }
    }

    override func layout() {
        super.layout()
        refresh()
    }

    func refresh() {
        guard !measurementQueued else { return }
        measurementQueued = true
        // Coalesce clip notifications and publish outside SwiftUI's layout pass.
        DispatchQueue.main.async { [weak self] in
            guard let self = self else { return }
            self.measurementQueued = false
            guard self.window != nil else { return }
            self.attachToHorizontalScroll()
            guard let scroll = self.observedScroll, let document = scroll.documentView else { return }
            let clip = scroll.contentView
            let overflow = max(0, document.bounds.width - clip.bounds.width)
            let inset = max(0, min(overflow, document.bounds.maxX - clip.bounds.maxX))
            if let previous = self.lastInset, abs(previous - inset) < 0.01 { return }
            self.lastInset = inset
            self.onChange?(inset)
        }
    }

    private func attachToHorizontalScroll() {
        var ancestor = superview
        var horizontalScroll: NSScrollView?
        while let view = ancestor {
            if let scroll = view as? NSScrollView,
               scroll.hasHorizontalScroller || (scroll.documentView?.bounds.width ?? 0) > scroll.contentView.bounds.width + 0.5 {
                horizontalScroll = scroll
                break
            }
            ancestor = view.superview
        }
        guard horizontalScroll !== observedScroll else { return }
        stopObserving()
        guard let scroll = horizontalScroll else { return }
        observedScroll = scroll
        let clip = scroll.contentView
        clip.postsBoundsChangedNotifications = true
        clip.postsFrameChangedNotifications = true
        let center = NotificationCenter.default
        center.addObserver(self, selector: #selector(clipGeometryDidChange(_:)), name: NSView.boundsDidChangeNotification, object: clip)
        center.addObserver(self, selector: #selector(clipGeometryDidChange(_:)), name: NSView.frameDidChangeNotification, object: clip)
        if let document = scroll.documentView {
            document.postsFrameChangedNotifications = true
            center.addObserver(self, selector: #selector(clipGeometryDidChange(_:)), name: NSView.frameDidChangeNotification, object: document)
        }
    }

    @objc private func clipGeometryDidChange(_ notification: Notification) { refresh() }

    func stopObserving() {
        NotificationCenter.default.removeObserver(self)
        observedScroll = nil
        lastInset = nil
    }

    deinit { NotificationCenter.default.removeObserver(self) }
}

/// The real action controls live here once. The scrolling row reserves their
/// width using a noninteractive spacer, so the overlay never duplicates actions.
struct NativeFixedTableActions<Actions: View>: ViewModifier {
    let width: CGFloat
    let trailingPadding: CGFloat
    let background: Color
    @ViewBuilder var actions: () -> Actions
    @Environment(\.nativeTableTrailingInset) private var inset
    @EnvironmentObject private var appearance: AppearanceController

    func body(content: Content) -> some View {
        content.overlay(
            actions()
                .frame(width: width)
                .padding(.trailing, trailingPadding)
                .frame(maxHeight: .infinity)
                .background(background)
                .overlay(Rectangle().fill(AppTheme.border(appearance.isDarkEffective).opacity(0.3)).frame(height: 1), alignment: .bottom)
                .overlay(
                    Rectangle().fill(Color.black.opacity(inset > 0.5 ? 0.08 : 0)).frame(width: 1),
                    alignment: .leading
                )
                .offset(x: -inset)
                .zIndex(1),
            alignment: .trailing
        )
    }
}
