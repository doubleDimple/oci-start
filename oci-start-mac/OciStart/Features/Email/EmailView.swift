import SwiftUI
import AppKit

/// 原生邮件管理（对齐 Web `/email/management` · `email.ftl`）。
/// 列表类页面：主分区 Tab + FilterBar + 卡片/DataList + PaginationBar（对齐质量管理视觉体系）。
struct EmailView: View {
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @StateObject private var model = EmailViewModel()

    @ObservedObject private var language = LanguageManager.shared
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        PageScaffold(
            title: "邮件管理",
            subtitle: "OCI Email Delivery · 租户服务 / 收件人 / 发送记录",
            systemImage: "envelope",
            toolbar: { EmptyView() },
            content: {
                VStack(spacing: 0) {
                    if let err = model.errorText, !err.isEmpty {
                        errorBanner(err)
                            .padding(.horizontal, 16)
                            .padding(.top, 12)
                    }
                    if model.hasWorkspace { workspaceService.padding(.horizontal, 16).padding(.top, 10) }
                    metrics.padding(.horizontal, 16).padding(.top, 8)
                    mainSectionBar
                        .padding(.horizontal, 16)
                        .padding(.top, 12)
                        .padding(.bottom, 4)
                    filterBar
                    sectionBody
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .appLoading(pageLoading)
            },
            footer: { paginationFooter }
        )
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
        .onAppear { model.start() }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in
            Task { await model.reloadAll() }
        }
        .sheet(item: $model.activeSheet) { sheet in
            EmailSheetHost(sheet: sheet, model: model)
                .environmentObject(appearance)
        }
        .environmentObject(appearance)
    }

    private var pageLoading: Bool {
        switch model.mainSection {
        case .tenants: return model.tenantsLoading && currentTenantEmpty
        case .contacts: return model.contactsLoading && model.contacts.isEmpty
        case .records: return model.recordsLoading && model.visibleRecords.isEmpty
        }
    }

    private var metrics: some View {
        let lang = LanguageManager.shared
        let scoped = model.hasWorkspace && model.useWorkspaceFilter
        let quota = scoped ? model.workspaceConfigs?.first : nil
        return HStack(spacing: 10) {
            ConsoleMetric(title: lang.text("发送记录", "Deliveries"), value: model.recordsLoading ? "—" :
                            (scoped ? String(model.visibleRecords.count) : String(model.recordPage.totalElements)),
                          detail: scoped ? lang.text("当前页匹配所选租户", "Current page matches") : lang.text("历史发送记录总计", "All deliveries"), tone: .info)
            ConsoleMetric(title: lang.text("已开通", "Enabled"), value: scoped ? model.workspaceConfigs.map { String($0.count) } ?? "—" : String(model.enabledTotal),
                          detail: lang.text("发信域名配置", "Sending configurations"), tone: .success)
            ConsoleMetric(title: lang.text("收件人", "Recipients"), value: model.contactsLoading ? "—" : String(model.contactPage.totalElements),
                          detail: lang.text("全局共享通讯录", "Shared address book"), tone: .neutral)
            ConsoleMetric(title: lang.text("今日配额", "Daily quota"), value: quota.map { "\($0.todaySentCount) / \($0.dailyEmailLimit)" } ?? "—",
                          detail: quota?.displaySender ?? lang.text("选择已开通租户", "Select an enabled account"), tone: .warning)
        }
    }

    private var workspaceService: some View {
        HStack(spacing: 12) {
            Image(systemName: "envelope").foregroundColor(AppTheme.sidebarActive)
            if let config = model.workspaceConfigs?.first {
                VStack(alignment: .leading, spacing: 3) {
                    Text(config.tenantName.isEmpty ? "#\(config.tenantId)" : config.tenantName).fontWeight(.semibold)
                    HStack {
                        Text(config.domainName.isEmpty ? "—" : config.domainName)
                        if !config.senderEmail.isEmpty {
                            Button(action: { copyEmail(config.senderEmail) }) {
                                Label(config.senderEmail, systemImage: "doc.on.doc")
                            }.buttonStyle(PlainButtonStyle())
                        }
                    }.foregroundColor(AppTheme.textSecondary(dark)).lineLimit(1)
                }
                StatusBadge(text: language.text("已开通", "Enabled"), tone: .success)
                Spacer()
                AppButton(title: language.text("禁用", "Disable"), kind: .danger) { model.disableConfig(config) }
            } else if let tenant = model.workspaceTenant, model.workspaceConfigs != nil {
                Text(tenant.name)
                StatusBadge(text: language.text("尚未开通", "Not enabled"), tone: .neutral)
                Spacer()
                AppButton(title: language.text("为当前租户开通", "Enable for this tenant"), kind: .primary) { model.openEnableTenant(tenant) }
            } else {
                Text(model.isLoading ? language.text("正在读取邮件服务…", "Loading email service…") : language.text("无法读取当前账号服务", "Account service unavailable"))
                Spacer()
                AppButton(title: language.text("刷新", "Refresh"), kind: .secondary, enabled: !model.isLoading) {
                    Task { await model.reloadAll() }
                }
            }
        }.font(.system(size: 13)).padding(12).background(AppTheme.cardBg(dark))
            .overlay(RoundedRectangle(cornerRadius: AppTheme.cardRadius).stroke(AppTheme.border(dark)))
    }

    private func copyEmail(_ value: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(value, forType: .string)
        ToastCenter.shared.success(language.text("已复制邮箱", "Email address copied"))
    }

    private var currentTenantEmpty: Bool {
        model.tenantTab == .enabled ? model.visibleConfigs.isEmpty : model.visibleTenants.isEmpty
    }

    // MARK: - Toolbar

    private var toolbar: some View {
        HStack(spacing: 8) {
            AppButton(title: "发送邮件", systemImage: "square.and.pencil", kind: .primary) {
                model.openCompose()
            }
            AppButton(
                title: "刷新全部",
                systemImage: "arrow.clockwise",
                kind: .secondary,
                isLoading: model.isLoading || sectionBusy
            ) {
                Task { await model.reloadAll() }
            }
        }
    }

    private var sectionBusy: Bool {
        switch model.mainSection {
        case .tenants: return model.tenantsLoading
        case .contacts: return model.contactsLoading
        case .records: return model.recordsLoading
        }
    }

    // MARK: - Main section tabs

    private var mainSectionBar: some View {
        HStack(spacing: 8) {
            ForEach(EmailMainSection.allCases) { section in
                sectionTab(section)
            }
            if model.hasWorkspace && model.mainSection != .contacts {
                Spacer()
                Toggle(LanguageManager.shared.text("仅显示当前账号", "Current account only"), isOn: $model.useWorkspaceFilter)
                    .toggleStyle(CheckboxToggleStyle()).font(.system(size: 12))
            }
        }
    }

    private func sectionTab(_ section: EmailMainSection) -> some View {
        let active = model.mainSection == section
        let count = sectionBadge(section)
        return Button(action: { model.switchMainSection(section) }) {
            HStack(spacing: 8) {
                Image(systemName: section.systemImage)
                    .font(.system(size: 12, weight: .semibold))
                Text(section.title)
                    .font(.system(size: 14, weight: active ? .semibold : .medium))
                if let count = count {
                    Text("\(count)")
                        .font(.system(size: 14, weight: .bold))
                        .foregroundColor(active ? .white : AppTheme.textSecondary(dark))
                        .padding(.horizontal, 6)
                        .padding(.vertical, 2)
                        .background(
                            Capsule()
                                .fill(active ? AppTheme.sidebarActive : AppTheme.border(dark).opacity(0.55))
                        )
                }
            }
            .foregroundColor(active ? AppTheme.sidebarActive : AppTheme.textSecondary(dark))
            .frame(maxWidth: .infinity)
            .padding(.vertical, 10)
            .background(
                RoundedRectangle(cornerRadius: 10)
                    .fill(active ? AppTheme.sidebarActive.opacity(0.12) : AppTheme.cardBg(dark))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 10)
                    .stroke(
                        active ? AppTheme.sidebarActive.opacity(0.45) : AppTheme.border(dark).opacity(0.7),
                        lineWidth: 1
                    )
            )
        }
        .buttonStyle(PlainButtonStyle())
        .animation(.easeInOut(duration: 0.15), value: active)
    }

    private func sectionBadge(_ section: EmailMainSection) -> Int64? {
        switch section {
        case .tenants:
            return model.tenantTab == .enabled ? model.enabledTotal : model.disabledTotal
        case .contacts:
            return model.contactPage.totalElements
        case .records:
            return model.recordPage.totalElements
        }
    }

    // MARK: - Filter

    private var filterBar: some View {
        FilterBar(
            leading: {
                Group {
                    switch model.mainSection {
                    case .tenants:
                        HStack(spacing: 10) {
                            tenantSubTabs
                            SearchField(
                                text: Binding(
                                    get: { model.tenantSearch },
                                    set: { model.onTenantSearchChanged($0) }
                                ),
                                placeholder: "搜索租户 / 发件地址…",
                                maxWidth: 260
                            )
                            .frame(width: 260)
                        }
                    case .contacts:
                        Text("管理常用收件人，发送邮件时可多选")
                            .font(.system(size: 13))
                            .foregroundColor(AppTheme.textSecondary(dark))
                    case .records:
                        Text("查看历史发送结果与收件明细")
                            .font(.system(size: 13))
                            .foregroundColor(AppTheme.textSecondary(dark))
                    }
                }
            },
            trailing: {
                toolbar
                Group {
                    switch model.mainSection {
                    case .tenants:
                        AppButton(
                            title: "刷新",
                            systemImage: "arrow.clockwise",
                            kind: .secondary,
                            isLoading: model.tenantsLoading
                        ) {
                            model.refreshTenants()
                        }
                    case .contacts:
                        HStack(spacing: 8) {
                            AppButton(title: "添加", systemImage: "plus", kind: .primary) {
                                model.openAddContact()
                            }
                            AppButton(
                                title: "刷新",
                                systemImage: "arrow.clockwise",
                                kind: .secondary,
                                isLoading: model.contactsLoading
                            ) {
                                Task { await model.loadContacts() }
                            }
                        }
                    case .records:
                        HStack(spacing: 8) {
                            AppButton(title: "清空", systemImage: "trash", kind: .danger) {
                                model.batchDeleteRecords()
                            }
                            AppButton(
                                title: "刷新",
                                systemImage: "arrow.clockwise",
                                kind: .secondary,
                                isLoading: model.recordsLoading
                            ) {
                                Task { await model.loadRecords() }
                            }
                        }
                    }
                }
            }
        )
    }

    private var tenantSubTabs: some View {
        HStack(spacing: 0) {
            ForEach(EmailTenantTab.allCases) { tab in
                let active = model.tenantTab == tab
                let count = tab == .enabled ? model.enabledTotal : model.disabledTotal
                Button(action: { model.switchTenantTab(tab) }) {
                    HStack(spacing: 5) {
                        Text(tab.title)
                            .font(.system(size: 14, weight: active ? .semibold : .regular))
                        Text("\(count)")
                            .font(.system(size: 14, weight: .bold))
                            .foregroundColor(active ? .white : AppTheme.textSecondary(dark))
                            .padding(.horizontal, 5)
                            .padding(.vertical, 1)
                            .background(
                                Capsule().fill(active ? AppTheme.sidebarActive : AppTheme.border(dark).opacity(0.5))
                            )
                    }
                    .foregroundColor(active ? AppTheme.sidebarActive : AppTheme.textSecondary(dark))
                    .padding(.horizontal, 12)
                    .padding(.vertical, 7)
                    .background(
                        RoundedRectangle(cornerRadius: 8)
                            .fill(active ? AppTheme.sidebarActive.opacity(0.12) : Color.clear)
                    )
                }
                .buttonStyle(PlainButtonStyle())
            }
        }
        .padding(3)
        .background(
            RoundedRectangle(cornerRadius: 10)
                .fill(AppTheme.pageBg(dark).opacity(0.65))
        )
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(AppTheme.border(dark).opacity(0.55), lineWidth: 1)
        )
    }

    // MARK: - Section body

    @ViewBuilder
    private var sectionBody: some View {
        switch model.mainSection {
        case .tenants:
            tenantsBody
        case .contacts:
            contactsBody
        case .records:
            recordsBody
        }
    }

    // MARK: Tenants

    private var tenantsBody: some View {
        Group {
            if model.tenantsLoading && currentTenantEmpty {
                loadingBox
            } else if currentTenantEmpty {
                EmptyStateView(
                    icon: model.tenantTab == .enabled ? "server.rack" : "checkmark.circle",
                    title: model.tenantTab == .enabled ? "暂无已开启租户" : "全部租户均已开启",
                    subtitle: model.tenantTab == .enabled
                        ? "可在「未开启」中为租户启用邮件服务"
                        : "没有待开启的租户",
                    actionTitle: model.tenantTab == .enabled ? "查看未开启" : nil,
                    action: model.tenantTab == .enabled
                        ? { model.switchTenantTab(.disabled) }
                        : nil
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else if model.tenantTab == .enabled {
                DataList(minimumWidth: 710) {
                    DataListColumnHeader(title: language.text("租户", "Tenant"), width: nil)
                    DataListColumnHeader(title: language.text("发件人", "Sender"), width: 175)
                    DataListColumnHeader(title: language.text("域名", "Domain"), width: 150)
                    DataListColumnHeader(title: language.text("今日配额", "Daily quota"), width: 100)
                    DataListColumnHeader(title: language.text("操作", "Actions"), width: 75, alignment: .trailing)
                } content: {
                    ForEach(model.visibleConfigs) { item in
                        DataListRow {
                            cell(item.tenantName.isEmpty ? "#\(item.tenantId)" : item.tenantName)
                            cell(item.senderEmail, width: 175)
                            cell(item.domainName, width: 150)
                            cell("\(item.todaySentCount) / \(item.dailyEmailLimit)", width: 100)
                            AppButton(title: language.text("禁用", "Disable"), kind: .danger) { model.disableConfig(item) }
                                .frame(width: 75, alignment: .trailing)
                        }
                    }
                }
            } else {
                DataList(minimumWidth: 490) {
                    DataListColumnHeader(title: language.text("租户", "Tenant"), width: nil)
                    DataListColumnHeader(title: language.text("区域", "Region"), width: 190)
                    DataListColumnHeader(title: language.text("操作", "Actions"), width: 90, alignment: .trailing)
                } content: {
                    ForEach(model.visibleTenants) { item in
                        DataListRow {
                            cell(item.name.isEmpty ? "#\(item.id)" : item.name)
                            cell(item.region, width: 190)
                            AppButton(title: language.text("开通", "Enable"), kind: .secondary) { model.openEnableTenant(item) }
                                .frame(width: 90, alignment: .trailing)
                        }
                    }
                }
            }
        }
    }
    private func cell(_ value: String, width: CGFloat? = nil) -> some View {
        Text(value.isEmpty ? "—" : value).lineLimit(1).help(value)
            .frame(minWidth: width, maxWidth: width ?? .infinity, alignment: .leading)
    }

    private var contactsBody: some View {
        Group {
            if model.contactsLoading && model.contacts.isEmpty { loadingBox }
            else if model.contacts.isEmpty {
                EmptyStateView(icon: "person.2", title: language.text("暂无收件人", "No contacts"),
                               subtitle: language.text("添加可复用的收件地址", "Add an address to the shared address book"),
                               actionTitle: language.text("添加", "Add"), action: { model.openAddContact() })
            } else {
                DataList(minimumWidth: 590) {
                    DataListColumnHeader(title: language.text("姓名", "Name"), width: nil)
                    DataListColumnHeader(title: language.text("邮箱", "Email"), width: 205)
                    DataListColumnHeader(title: language.text("创建时间", "Created"), width: 150)
                    DataListColumnHeader(title: language.text("操作", "Actions"), width: 80, alignment: .trailing)
                } content: {
                    ForEach(model.contacts) { item in
                        DataListRow {
                            cell(item.name)
                            Button(action: { copyEmail(item.email) }) {
                                Label(item.email, systemImage: "doc.on.doc").lineLimit(1)
                            }.buttonStyle(PlainButtonStyle()).frame(width: 205, alignment: .leading)
                            cell(item.createTime, width: 150)
                            AppButton(title: language.text("删除", "Delete"), kind: .danger) { model.deleteContact(item) }
                                .frame(width: 80, alignment: .trailing)
                        }
                    }
                }
            }
        }
    }

    // MARK: Records

    private var recordsBody: some View {
        Group {
            if model.recordsLoading && model.visibleRecords.isEmpty {
                loadingBox
            } else if model.visibleRecords.isEmpty {
                EmptyStateView(
                    icon: "envelope",
                    title: "暂无发送记录",
                    subtitle: "发送邮件后将在此显示",
                    actionTitle: "发送邮件",
                    action: { model.openCompose() }
                )
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                DataList(minimumWidth: 900) {
                    DataListColumnHeader(title: "主题", width: nil)
                    DataListColumnHeader(title: "时间", width: 150)
                    DataListColumnHeader(title: "租户", width: 120)
                    DataListColumnHeader(title: "收件", width: 56)
                    DataListColumnHeader(title: "成功", width: 56)
                    DataListColumnHeader(title: "失败", width: 56)
                    DataListColumnHeader(title: "操作", width: 120, alignment: .trailing)
                } content: {
                    ForEach(model.visibleRecords) { r in
                        DataListRow(action: { model.openRecordDetail(r) }) {
                            recordRow(r)
                        }
                    }
                }
            }
        }
    }

    private func recordRow(_ r: EmailBodyItem) -> some View {
        HStack(spacing: 0) {
            VStack(alignment: .leading, spacing: 3) {
                Text(r.subjectText)
                    .font(.system(size: 14, weight: .semibold))
                    .foregroundColor(AppTheme.textPrimary(dark))
                    .lineLimit(1)
                if !r.senderEmail.isEmpty {
                    Text(r.senderEmail)
                        .font(.system(size: 13))
                        .foregroundColor(AppTheme.textSecondary(dark))
                        .lineLimit(1)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)

            Text(r.createTime.isEmpty ? "—" : r.createTime)
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
                .frame(width: 150, alignment: .leading)
                .lineLimit(1)

            Text(r.tenantText)
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
                .frame(width: 120, alignment: .leading)
                .lineLimit(1)

            Text("\(r.receiveTotal)")
                .font(.system(size: 12, weight: .medium, design: .monospaced))
                .frame(width: 56, alignment: .leading)

            Text("\(r.receiveSuccessTotal)")
                .font(.system(size: 12, weight: .semibold, design: .monospaced))
                .foregroundColor(StatusTone.success.color(dark: dark))
                .frame(width: 56, alignment: .leading)

            Text("\(r.receiveFailTotal)")
                .font(.system(size: 12, weight: .semibold, design: .monospaced))
                .foregroundColor(
                    r.receiveFailTotal > 0
                        ? StatusTone.danger.color(dark: dark)
                        : AppTheme.textSecondary(dark)
                )
                .frame(width: 56, alignment: .leading)

            HStack(spacing: 6) {
                AppButton(title: "详情", kind: .secondary) {
                    model.openRecordDetail(r)
                }
                AppButton(title: "删除", systemImage: "trash", kind: .danger) {
                    model.deleteRecord(r)
                }
            }
            .frame(width: 120, alignment: .trailing)
        }
    }

    // MARK: - Pagination

    @ViewBuilder
    private var paginationFooter: some View {
        switch model.mainSection {
        case .tenants:
            if model.tenantTab == .enabled {
                PaginationBar(state: $model.enabledPage) {
                    model.onEnabledPageChange()
                }
            } else {
                PaginationBar(state: $model.disabledPage) {
                    model.onDisabledPageChange()
                }
            }
        case .contacts:
            PaginationBar(state: $model.contactPage) {
                model.onContactPageChange()
            }
        case .records:
            PaginationBar(state: $model.recordPage) {
                model.onRecordPageChange()
            }
        }
    }

    // MARK: - Shared chrome

    private var loadingBox: some View {
        HStack {
            Spacer()
            ProgressView().scaleEffect(0.85)
            Text("加载中…")
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func errorBanner(_ text: String) -> some View {
        HStack(spacing: 8) {
            Image(systemName: "exclamationmark.triangle.fill")
                .foregroundColor(Color(hex: "f85149"))
            Text(text).font(.system(size: 14))
            Spacer()
            Button("重试") { Task { await model.reloadAll() } }
                .buttonStyle(PlainButtonStyle())
        }
        .foregroundColor(Color(hex: "f85149"))
        .padding(12)
        .background(Color(hex: "f85149").opacity(0.1))
        .cornerRadius(8)
    }
}
