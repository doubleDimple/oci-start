import SwiftUI
import AppKit

enum SystemWorkspacePage { case ipBans, apiDocs, author, sysHelp }

struct SystemWorkspaceView: View {
    let page: SystemWorkspacePage
    var instanceID: String? = nil
    var body: some View {
        switch page {
        case .ipBans: IpBansWorkspace()
        case .apiDocs: OpenApiWorkspaceView()
        case .author: ServerAboutWorkspace()
        case .sysHelp: RescueWorkspace(instanceID: instanceID)
        }
    }
}

private struct RescueWorkspace: View {
    let instanceID: String?
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var navigation: NavigationState
    @State private var allowed: Bool?
    @State private var issue: String?
    @State private var read: Task<Void, Never>?

    var body: some View {
        PageScaffold(title: language.text("系统救援", "System rescue")) {
            VStack(alignment: .leading, spacing: 12) {
                if let issue = issue {
                    Text(issue).foregroundColor(AppTheme.danger)
                    AppButton(title: language.text("重试", "Retry"), kind: .secondary) { check() }
                } else if allowed == false {
                    Text(language.text("此账户未授权访问系统救援。", "This account does not have permission to access system rescue."))
                } else if allowed == true || instanceID?.isEmpty != false {
                    Text(language.text("此页面暂未提供救援操作。请返回实例列表查看可用操作。",
                                       "Rescue actions are not available on this page yet. Return to the instance list for available actions."))
                } else { ProgressView() }
                AppButton(title: language.text("返回实例列表", "Back to instances"), systemImage: "chevron.left", kind: .secondary) {
                    navigation.select(.instances)
                }
            }.padding(20).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
        .onAppear { check() }.onChange(of: instanceID) { _ in check() }.onDisappear { read?.cancel() }
    }

    private func check() {
        read?.cancel()
        allowed = nil
        issue = nil
        guard let id = instanceID, !id.isEmpty else { return }
        read = Task { @MainActor in
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/tenants/permissions/instance-context", query: ["instanceId": id])
                let raw = try await api.getJSON(url)
                guard let reply = try JSONSerialization.jsonObject(with: raw) as? [String: Any],
                      reply["success"] as? Bool == true, let context = reply["data"] as? [String: Any] else { throw APIError.invalidResponse }
                guard context["nonOci"] as? Bool == true || ((context["id"] as? String).flatMap(Int64.init) ?? 0) > 0 else { throw APIError.invalidResponse }
                guard !Task.isCancelled else { return }
                allowed = ManagedTenantAccess.allows("INSTANCE_REINSTALL", context: context)
            } catch {
                guard !Task.isCancelled else { return }
                issue = language.text("无法读取实例权限。", "Could not read the instance permissions.")
            }
        }
    }
}

private struct BanRecord: Decodable, Identifiable {
    let id, ipAddress: String
    let status: Int
    let reason, source, operatorName, createTime, unbanTime, unbanOperatorName, unbanReason: String?
}
private struct BanPage: Decodable { let items: [BanRecord]; let total: Int64; let page, size: Int }
private struct BanResult: Decodable { let changed: Bool }

@MainActor
private final class BanModel: ObservableObject {
    @Published var pager = PageState()
    @Published var search = ""
    @Published var status = -1
    @Published var selection: BanRecord?
    @Published private(set) var rows: [BanRecord] = []
    @Published private(set) var error: String?
    @Published private(set) var receipt: String?
    @Published private(set) var loaded = false
    @Published private(set) var loading = false
    @Published private(set) var busy = false
    private var query = ""
    private var read: Task<Void, Never>?
    private let owner = UUID()

    func start() {
        NavigationState.shared.setLeaveGuard(owner: owner) { [weak self] in self?.busy != true }
        load()
    }
    func stop() {
        read?.cancel()
        NavigationState.shared.removeLeaveGuard(owner: owner)
    }
    func searchNow() {
        query = search.trimmingCharacters(in: .whitespacesAndNewlines)
        pager.page = 0
        load()
    }
    func load() {
        guard !busy else { return }
        read?.cancel()
        let number = pager.page + 1, size = pager.size
        var filters = ["page": String(number), "size": String(size)]
        if status == 0 || status == 1 { filters["status"] = String(status) }
        if !query.isEmpty { filters["ip"] = query }
        error = nil
        loading = true
        read = Task { [filters] in
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/api/system/ip-bans", query: filters)
                let raw = try await api.getJSON(url, headers: ["Cache-Control": "no-store"])
                let reply = try JSONDecoder().decode(APIEnvelope<BanPage>.self, from: raw)
                guard reply.success, let result = reply.data, result.page == number, result.size == size, result.total >= 0,
                      Set(result.items.map(\.id)).count == result.items.count, result.items.allSatisfy({
                          (Int64($0.id) ?? 0) > 0 && !$0.ipAddress.isEmpty && (0...1).contains($0.status)
                      }) else { throw APIError.invalidResponse }
                guard !Task.isCancelled else { return }
                pager.apply(totalElements: result.total)
                if pager.page != number - 1 { load(); return }
                loaded = true
                rows = result.items
            } catch {
                guard !Task.isCancelled else { return }
                self.error = error.localizedDescription
            }
            loading = false
        }
    }
    func unban() {
        guard let record = selection, loaded, !busy, !loading, error == nil,
              rows.contains(where: { $0.id == record.id && $0.status == 1 }) else { return }
        busy = true
        receipt = nil
        Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/api/system/ip-bans/\(record.id)/unban")
                let raw = try await api.postJSON(url)
                let reply = try JSONDecoder().decode(APIEnvelope<BanResult>.self, from: raw)
                guard reply.success, let result = reply.data else { throw APIError.invalidResponse }
                receipt = record.ipAddress + " · " + (result.changed ? LanguageManager.shared.text("已解封", "Released")
                                                        : LanguageManager.shared.text("此前已解封", "Already released"))
                busy = false
                selection = nil
                load()
            } catch {
                busy = false
                selection = nil
                self.error = LanguageManager.shared.text("请刷新列表核对解封结果。", "Refresh the list to review the release result.") + " " + error.localizedDescription
            }
        }
    }
}

private struct IpBansWorkspace: View {
    @StateObject private var model = BanModel()
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var appearance: AppearanceController
    var body: some View {
        PageScaffold(title: language.text("封禁管理", "IP bans"), toolbar: {
            AppButton(title: language.text("返回", "Back"), systemImage: "chevron.left", kind: .secondary) { navigation.select(.settings) }
            SearchField(text: Binding(get: { model.search }, set: { model.search = String($0.prefix(64)) }),
                        placeholder: language.text("搜索 IP 地址", "Search IP address"), onSubmit: { model.searchNow() }, maxWidth: 195)
            Picker("", selection: Binding(get: { model.status }, set: { model.status = $0; model.pager.page = 0; model.load() })) {
                Text(language.text("全部状态", "All states")).tag(-1)
                Text(language.text("封禁中", "Active")).tag(1)
                Text(language.text("已解封", "Released")).tag(0)
            }.labelsHidden().frame(width: 110)
            AppButton(title: language.text("搜索", "Search"), kind: .primary) { model.searchNow() }
            Spacer()
            if let error = model.error { PageErrorIndicator(message: error) { model.load() } }
            AppButton(title: language.text("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary) { model.load() }
        }, content: {
            VStack(alignment: .leading) {
                if let message = model.receipt { Text(message).padding(.horizontal, 18).foregroundColor(AppTheme.success) }
                if model.error != nil && model.loaded { Text(language.text("当前显示最近一次成功读取的记录。", "Showing the last successfully loaded records.")).padding(.horizontal, 18) }
                if model.loading && !model.loaded { ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity) }
                else if model.rows.isEmpty {
                    EmptyStateView(icon: "shield", title: model.error == nil ? language.text("暂无封禁记录", "No ban records") : language.text("读取失败", "Could not load records"))
                } else { table }
            }
        }, footer: {
            HStack {
                Picker(language.text("每页数量", "Rows per page"), selection: Binding(get: { model.pager.size }, set: {
                    model.pager.changeSize($0); model.load()
                })) { ForEach([20, 50, 100], id: \.self) { size in Text(String(size)).tag(size) } }.frame(width: 160).padding(.leading, 16)
                PaginationBar(state: $model.pager, showsSizeSelector: false, disabled: model.loading, onChange: { model.load() })
            }.disabled(model.loading || model.busy)
        })
        .disabled(model.busy)
        .onAppear { model.start() }.onDisappear { model.stop() }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in if model.selection == nil { model.load() } }
        .sheet(item: $model.selection) { item in
            AppSheetChrome(title: language.text("确认解封 IP", "Confirm IP release"), width: 450, height: 300, showClose: !model.busy,
                           onClose: { model.selection = nil }, footer: {
                AppButton(title: language.text("取消", "Cancel"), kind: .secondary) { model.selection = nil }.disabled(model.busy)
                AppButton(title: language.text("确认解封", "Release IP"), kind: .primary) { model.unban() }.disabled(model.busy)
            }) {
                VStack(alignment: .leading, spacing: 10) {
                    Text(item.ipAddress).font(.title2)
                    Text(item.reason ?? "—")
                    Text(item.createTime ?? "—")
                    Text(language.text("解封后，此 IP 将可以再次访问服务。", "This IP will be able to access the service again."))
                    if model.busy { ProgressView() }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.environmentObject(appearance)
        }
    }

    private var table: some View {
        DataList(minimumWidth: 1110) {
            DataListColumnHeader(title: "IP", width: 166)
            DataListColumnHeader(title: language.text("状态", "State"), width: 85)
            DataListColumnHeader(title: language.text("原因", "Reason"), width: 220)
            DataListColumnHeader(title: language.text("来源 / 操作人", "Source / operator"), width: 140)
            DataListColumnHeader(title: language.text("封禁时间", "Banned at"), width: 170)
            DataListColumnHeader(title: language.text("解封信息", "Release details"), width: 200)
            DataListColumnHeader(title: language.text("操作", "Actions"))
        } content: {
            ForEach(model.rows) { row in
                HStack(spacing: 0) {
                    Text(row.ipAddress).font(.system(.body, design: .monospaced)).frame(width: 166, alignment: .leading)
                    StatusBadge(text: row.status == 1 ? language.text("封禁中", "Active") : language.text("已解封", "Released"),
                                tone: row.status == 1 ? .danger : .neutral).frame(width: 85, alignment: .leading)
                    Text(row.reason ?? "—").frame(width: 220, alignment: .leading)
                    Text([row.source, row.operatorName].compactMap { $0 }.joined(separator: "\n")).frame(width: 140, alignment: .leading)
                    Text(row.createTime ?? "—").frame(width: 170, alignment: .leading)
                    Text(row.status == 1 ? "—" : [row.unbanTime, row.unbanOperatorName, row.unbanReason].compactMap { $0 }.joined(separator: "\n"))
                        .frame(width: 200, alignment: .leading)
                    if row.status == 1 {
                        AppButton(title: language.text("解封", "Release"), kind: .secondary) { model.selection = row }
                            .disabled(model.loading || model.busy || model.error != nil)
                    } else { Text("—") }
                }.padding(.horizontal, 14).padding(.vertical, 10).frame(maxWidth: .infinity, alignment: .leading)
                Divider()
            }
        }
    }
}

private struct ServerVersion: Decodable {
    let currentVersion, latestVersion, deployType: String?
    let needUpdate: Bool
}
private struct ServerUpdateResponse: Decodable { let success: Bool; let message: String? }

@MainActor
private final class ServerVersionModel: ObservableObject {
    static let shared = ServerVersionModel()
    @Published private(set) var info: ServerVersion?
    @Published private(set) var error: String?
    @Published private(set) var reading = false
    @Published private(set) var sending = false
    @Published private(set) var submitted = false
    @Published private(set) var receipt: String?
    private var base = ""
    private var generation: UInt64?
    private var read: Task<Void, Never>?

    func open() {
        let session = AppSession.shared
        if base != session.serverURL || generation != session.authenticationGeneration {
            read?.cancel()
            base = session.serverURL
            generation = session.authenticationGeneration
            info = nil
            sending = false
            submitted = false
            receipt = nil
            error = nil
        }
        reload()
    }
    func reload() {
        guard !sending else { return }
        read?.cancel()
        reading = true
        error = nil
        read = Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(base, path: "/api/version/check")
                let data = try await api.getJSON(url)
                let version = try JSONDecoder().decode(ServerVersion.self, from: data)
                guard !Task.isCancelled else { return }
                if submitted, !version.needUpdate || (version.currentVersion != nil && version.currentVersion != info?.currentVersion) {
                    submitted = false
                    receipt = nil
                }
                info = version
            } catch {
                guard !Task.isCancelled else { return }
                self.error = error.localizedDescription
            }
            reading = false
        }
    }
    func update() {
        guard info?.needUpdate == true, !reading, !sending, !submitted, error == nil else { return }
        sending = true
        let origin = base, stamp = generation
        Task {
            let language = LanguageManager.shared
            do {
                let api = APIClient.shared
                let url = try api.makeURL(origin, path: "/api/version/execute-update")
                let raw = try await api.postJSON(url)
                let response = try JSONDecoder().decode(ServerUpdateResponse.self, from: raw)
                guard generation == stamp, base == origin else { return }
                if response.success {
                    submitted = true
                    receipt = language.text("服务器已接受更新请求，重启后可重新登录。", "The server accepted the update. Sign in again after it restarts.")
                } else {
                    error = response.message ?? language.text("服务器拒绝了更新请求。", "The server rejected the update.")
                }
            } catch {
                guard generation == stamp, base == origin else { return }
                submitted = true
                receipt = language.text("更新结果未确认。请在服务器恢复后重新读取版本。", "The update result is unknown. Recheck the version when the server returns.")
            }
            sending = false
        }
    }
}

private struct ServerAboutWorkspace: View {
    @StateObject private var model = ServerVersionModel.shared
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var session: AppSession
    @State private var expanded = false
    @State private var showingDetails = true
    @State private var copied = false
    @State private var qr: NSImage?
    @State private var qrError = false
    @State private var qrRequest: Task<Void, Never>?
    @State private var zoom = false
    private let address = "TMHTdWVm6ThvhihWqM1ViSDKMMsGcCBHtT"
    private var dark: Bool { appearance.isDarkEffective }
    var body: some View {
        PageScaffold(title: language.text("关于 Oci-Start", "About Oci-Start")) {
            VStack(alignment: .leading, spacing: 16) {
                Text(language.text("由 doubleDimple 创建", "Created by doubleDimple"))
                HStack {
                    Text(language.text("服务器当前版本", "Current server version"))
                    Spacer()
                    Text(model.info?.currentVersion ?? "—").fontWeight(.semibold)
                }.padding(12).background(AppTheme.inputBg(dark)).cornerRadius(AppTheme.controlRadius)
                AppButton(title: language.text("关于 Oci-Start", "About Oci-Start"), kind: .secondary) { showingDetails = true }
            }.padding(20).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
        .onAppear { model.open() }
        .onDisappear { qrRequest?.cancel() }
        .sheet(isPresented: $showingDetails) {
            AppSheetChrome(title: language.text("关于 Oci-Start", "About Oci-Start"), width: 600, height: 465, showClose: !model.sending,
                           onClose: { showingDetails = false }, footer: {
                AppButton(title: language.text("重新读取", "Read again"), kind: .secondary) { model.reload() }
                    .disabled(model.reading || model.sending)
                AppButton(title: language.text("关闭", "Close"), kind: .secondary) { showingDetails = false }.disabled(model.sending)
                if model.submitted {
                    AppButton(title: language.text("返回登录", "Return to sign in"), kind: .primary) { Task { await session.logout() } }
                } else if model.info?.needUpdate == true {
                    AppButton(title: language.text("更新服务器", "Update server"), kind: .primary) {
                        if AppAlert.confirm(title: language.text("更新服务器", "Update server"),
                                            message: language.text("服务器将下载更新并重启，期间连接可能中断。", "The server will download the update and restart. Connections may be interrupted."),
                                            confirmTitle: language.text("确认更新", "Update")) { model.update() }
                    }.disabled(model.sending || model.reading || model.error != nil)
                }
            }) {
                ScrollView {
                    VStack(alignment: .leading, spacing: 18) {
                        HStack(spacing: 18) {
                            Image(systemName: model.info?.needUpdate == true ? "arrow.up.circle" : "info.circle")
                                .font(.system(size: 50, weight: .light)).foregroundColor(AppTheme.sidebarActive)
                            VStack(alignment: .leading, spacing: 6) {
                                Text("Oci-Start").font(.title2).fontWeight(.semibold)
                                Text(language.text("由 doubleDimple 创建", "Created by doubleDimple")).foregroundColor(AppTheme.textSecondary(dark))
                            }
                            Spacer()
                            if model.reading || model.sending { ProgressView() }
                        }
                        if let error = model.error { Text(error).foregroundColor(AppTheme.danger) }
                        if let result = model.receipt { Text(result) }
                        VStack(spacing: 10) {
                            fact(language.text("当前服务器版本", "Current server version"), model.info?.currentVersion)
                            fact(language.text("最新服务器版本", "Latest server version"), model.info?.latestVersion)
                            fact(language.text("部署方式", "Deployment type"), model.info?.deployType)
                        }
                        HStack(spacing: 18) {
                            Link(language.text("项目仓库", "Repository"), destination: URL(string: "https://github.com/doubleDimple/oci-start")!)
                            Link(language.text("版本发布", "Releases"), destination: URL(string: "https://github.com/doubleDimple/oci-start/releases")!)
                        }
                        Divider()
                        DisclosureGroup(isExpanded: $expanded) {
                            VStack(alignment: .leading, spacing: 10) {
                                HStack {
                                    if let qr = qr {
                                        Button { zoom.toggle() } label: {
                                            Image(nsImage: qr).resizable().aspectRatio(contentMode: .fit).frame(width: 95, height: 95)
                                        }.buttonStyle(PlainButtonStyle()).popover(isPresented: $zoom) {
                                            Image(nsImage: qr).resizable().aspectRatio(contentMode: .fit).frame(width: 300, height: 300).padding()
                                        }
                                    } else if qrError { Text(language.text("二维码无法加载", "QR code unavailable")) }
                                    else { ProgressView() }
                                    Text("Binance · TRC20 · TRX")
                                }
                                Text(address).font(.system(size: 13, design: .monospaced))
                                Button(copied ? language.text("已复制", "Copied") : language.text("复制地址", "Copy address")) {
                                    NSPasteboard.general.clearContents()
                                    copied = NSPasteboard.general.setString(address, forType: .string)
                                }
                            }.padding(.top, 10)
                        } label: { Text(language.text("支持作者", "Support the author")) }
                        .onChange(of: expanded) { open in if open && qr == nil { loadQR() } }
                    }.frame(maxWidth: .infinity, alignment: .leading)
                }
            }.environmentObject(appearance)
        }
    }

    private func fact(_ label: String, _ value: String?) -> some View {
        HStack {
            Text(label).foregroundColor(AppTheme.textSecondary(dark))
            Spacer()
            Text(value ?? "—").fontWeight(.medium)
        }
    }

    private func loadQR() {
        qrRequest?.cancel()
        qrError = false
        qrRequest = Task { @MainActor in
            do {
                let api = APIClient.shared
                let url = try api.makeURL(session.serverURL, path: "/images/binance_qr.jpg")
                let (data, http) = try await api.data(for: URLRequest(url: url))
                guard (200..<300).contains(http.statusCode), let image = NSImage(data: data) else { throw APIError.invalidResponse }
                guard !Task.isCancelled else { return }
                qr = image
            } catch { if !Task.isCancelled { qrError = true } }
        }
    }
}
