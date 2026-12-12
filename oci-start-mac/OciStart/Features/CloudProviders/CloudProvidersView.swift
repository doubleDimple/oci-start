import SwiftUI
import AppKit

struct CloudComingSoonView: View {
    let title: String
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController

    var body: some View {
        let dark = appearance.isDarkEffective
        VStack(spacing: 10) {
            Image(systemName: "cloud").font(.system(size: 42, weight: .light))
                .foregroundColor(AppTheme.sidebarActive)
            Text(title).font(.system(size: 20, weight: .semibold))
            Text(language.text("该服务暂未开放，请使用侧栏中已支持的服务。",
                               "This service is not available yet. Choose a supported service from the sidebar."))
                .foregroundColor(AppTheme.textSecondary(dark)).multilineTextAlignment(.center)
        }
        .padding(.vertical, 48).padding(.horizontal, 24).frame(maxWidth: .infinity)
        .foregroundColor(AppTheme.textPrimary(dark)).background(AppTheme.cardBg(dark))
        .cornerRadius(AppTheme.cardRadius)
        .overlay(RoundedRectangle(cornerRadius: AppTheme.cardRadius).stroke(AppTheme.border(dark), lineWidth: 1))
        .padding(AppTheme.pagePadding)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .background(AppTheme.pageBg(dark))
    }
}

private struct GcpInstanceRecord: Decodable, Identifiable {
    let bootId: String
    let instanceName, defName, zone, architecture, publicIp, rootPassword: String?
    let cloudType, status: Int?
    let ocpu, memory, disk: Double?
    var id: String { bootId }
}

private struct GcpListResponse: Decodable {
    let success: Bool
    let message: String?
    let content: [GcpInstanceRecord]?
    let number, size, totalPages: Int?
    let totalElements: Int64?
}

private enum GcpAction: String, CaseIterable {
    case changeIp, refresh, delete

    func title(_ language: LanguageManager) -> String {
        switch self {
        case .changeIp: return language.text("更换 IP", "Change IP")
        case .refresh: return language.text("刷新状态", "Refresh state")
        case .delete: return language.text("删除实例", "Delete instance")
        }
    }
}

private struct GcpSelection: Identifiable {
    let id = UUID()
    let row: GcpInstanceRecord
    let action: GcpAction
}

@MainActor
private final class GcpInstancesModel: ObservableObject {
    @Published var page = PageState()
    @Published private(set) var rows: [GcpInstanceRecord] = []
    @Published private(set) var loading = false
    @Published private(set) var error: String?
    @Published private(set) var updated: Date?
    @Published private(set) var sending = false
    @Published private(set) var actionResult: String?
    private var read: Task<Void, Never>?
    private var write: Task<Void, Never>?
    private var displayedPage: Int?
    private var displayedSize: Int?

    func load(_ tenantID: String) {
        read?.cancel()
        guard !sending else { return }
        let queriedPage = page.page
        let queriedSize = page.size
        if displayedPage != queriedPage || displayedSize != queriedSize {
            rows = []
            updated = nil
        }
        loading = true
        error = nil
        read = Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/other/instances/list/json", query: [
                    "cloudType": "2", "tenantId": tenantID, "page": String(queriedPage), "size": String(queriedSize)
                ])
                let data = try await api.getJSON(url)
                let response = try JSONDecoder().decode(GcpListResponse.self, from: data)
                guard response.success else { throw APIError.serverMessage(response.message ?? APIError.invalidResponse.localizedDescription) }
                guard let records = response.content, response.size == queriedSize, response.number == queriedPage,
                      let count = response.totalElements, count >= 0, let pages = response.totalPages, pages >= 0,
                      records.allSatisfy({ !$0.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }),
                      Set(records.map(\.id)).count == records.count else { throw APIError.invalidResponse }
                guard !Task.isCancelled else { return }
                page.apply(totalElements: count, totalPages: pages)
                if page.page != queriedPage {
                    load(tenantID)
                    return
                }
                displayedPage = queriedPage
                displayedSize = queriedSize
                rows = records
                updated = Date()
            } catch {
                guard !Task.isCancelled else { return }
                self.error = error.localizedDescription
            }
            loading = false
        }
    }

    func stop() {
        read?.cancel()
        write?.cancel()
        loading = false
        sending = false
    }

    func prepareAction() { actionResult = nil }

    func execute(_ selection: GcpSelection, tenantID: String) {
        guard !sending, !loading, actionResult == nil, error == nil,
              let current = rows.first(where: { $0.id == selection.row.id }), current.cloudType == 2,
              selection.action != .changeIp || current.status == 2 else { return }
        sending = true
        write = Task {
            let language = LanguageManager.shared
            do {
                let allowed = CharacterSet.alphanumerics.union(CharacterSet(charactersIn: "-._~"))
                guard current.id != ".", current.id != "..", let id = current.id.addingPercentEncoding(withAllowedCharacters: allowed) else {
                    throw APIError.invalidURL
                }
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/other/instances/\(id)/\(selection.action.rawValue)")
                var request = URLRequest(url: url)
                request.httpMethod = "POST"
                request.timeoutInterval = selection.action == .changeIp ? 300 : 90
                request.setValue("application/json", forHTTPHeaderField: "Content-Type")
                request.setValue("application/json", forHTTPHeaderField: "Accept")
                request.setValue("XMLHttpRequest", forHTTPHeaderField: "X-Requested-With")
                request.httpBody = try JSONSerialization.data(withJSONObject: ["tenantId": tenantID, "cloudType": 2])
                let (data, http) = try await api.data(for: request, longRunning: true)
                let result = try JSONDecoder().decode(GcpListResponse.self, from: data)
                guard (200..<300).contains(http.statusCode), result.success else {
                    throw APIError.serverMessage(result.message ?? "HTTP \(http.statusCode)")
                }
                guard !Task.isCancelled else { return }
                actionResult = language.text("服务器已接受请求。下方显示重新读取的实例状态。",
                                             "The server accepted the request. The latest instance state appears below.")
            } catch {
                guard !Task.isCancelled else { return }
                actionResult = language.text("请求结果未确认。", "The result could not be confirmed.") + " " + error.localizedDescription
            }
            sending = false
            load(tenantID)
        }
    }
}

struct GcpInstancesView: View {
    var tenantID = "0"
    var back: (() -> Void)? = nil
    @StateObject private var model = GcpInstancesModel()
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var navigation: NavigationState
    @State private var selection: GcpSelection?
    @State private var deleteAcknowledged = false
    @State private var revealed = Set<String>()
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        PageScaffold(title: language.text("GCP 实例", "GCP instances"), toolbar: {
            AppButton(title: language.text("返回", "Back"), systemImage: "chevron.left", kind: .secondary) {
                if let back = back { back() } else { navigation.select(.gcpAccounts) }
            }
            Text(tenantID == "0" ? language.text("全部账户", "All accounts") : language.text("账户 \(tenantID)", "Account \(tenantID)"))
                .font(.system(size: AppTheme.bodySize, weight: .semibold))
            StatusBadge(text: "GCP")
            Spacer()
            if let date = model.updated {
                Text(DateFormatter.localizedString(from: date, dateStyle: .none, timeStyle: .medium))
                    .font(.caption).foregroundColor(AppTheme.textSecondary(dark))
            }
            if let error = model.error { PageErrorIndicator(message: error) { model.load(tenantID) } }
            AppButton(title: language.text("刷新列表", "Refresh list"), systemImage: "arrow.clockwise", kind: .secondary) {
                model.load(tenantID)
            }.disabled(model.loading || model.sending)
        }, content: {
            if model.rows.isEmpty {
                if model.loading { ProgressView() }
                else if let error = model.error {
                    EmptyStateView(icon: "exclamationmark.triangle", title: language.text("读取实例失败", "Could not load instances"),
                                   subtitle: error, actionTitle: language.text("重试", "Retry")) { model.load(tenantID) }
                } else { EmptyStateView(icon: "server.rack", title: language.text("暂无实例", "No instances")) }
            } else { table }
        }, footer: {
            HStack {
                Picker(language.text("每页数量", "Rows per page"), selection: Binding(get: { model.page.size }, set: { value in
                    model.page.changeSize(value)
                    reloadPage()
                })) {
                    ForEach([10, 20, 50, 100], id: \.self) { value in Text(String(value)).tag(value) }
                }
                .frame(width: 160).padding(.leading, 16)
                PaginationBar(state: $model.page, showsSizeSelector: false, disabled: model.loading || model.sending, onChange: reloadPage)
            }.disabled(model.loading || model.sending)
        })
        .onAppear { model.load(tenantID) }
        .onDisappear { model.stop(); revealed.removeAll() }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in
            if selection == nil { model.load(tenantID) }
        }
        .sheet(item: $selection) { selected in
            operationSheet(selected).environmentObject(appearance)
        }
    }

    private func reloadPage() {
        revealed.removeAll()
        model.load(tenantID)
    }

    private var table: some View {
        DataList(minimumWidth: 1430) {
            DataListColumnHeader(title: language.text("实例名称", "Instance"), width: 155)
            DataListColumnHeader(title: language.text("账户", "Account"), width: 115)
            DataListColumnHeader(title: language.text("云服务", "Cloud"), width: 75)
            DataListColumnHeader(title: language.text("资源", "Resources"), width: 135)
            DataListColumnHeader(title: language.text("架构", "Architecture"), width: 95)
            DataListColumnHeader(title: language.text("磁盘", "Disk"), width: 80)
            DataListColumnHeader(title: language.text("状态", "State"), width: 90)
            DataListColumnHeader(title: language.text("公网 IP", "Public IP"), width: 155)
            DataListColumnHeader(title: language.text("密码", "Password"), width: 180)
            DataListColumnHeader(title: language.text("操作", "Actions"))
        } content: {
            ForEach(model.rows) { row in
                HStack(spacing: 0) {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(row.instanceName ?? "—").fontWeight(.semibold)
                        if let zone = row.zone { Text(zone).font(.caption).foregroundColor(AppTheme.textSecondary(dark)) }
                    }.frame(width: 155, alignment: .leading)
                    cell(row.defName, 115)
                    cell(row.cloudType == 2 ? "GCP" : row.cloudType == 3 ? "Azure" : row.cloudType == 4 ? "AWS" : nil, 75)
                    cell("\(number(row.ocpu)) vCPU · \(number(row.memory)) GB", 135)
                    cell(row.architecture, 95)
                    cell(row.disk.map { number($0) + " GB" }, 80)
                    StatusBadge(text: state(row), tone: row.status == 2 ? .success : row.status == 1 ? .info : .neutral)
                        .frame(width: 90, alignment: .leading)
                    copyValue(row.publicIp, width: 155, secretID: nil)
                    copyValue(row.rootPassword, width: 180, secretID: row.id)
                    HStack(spacing: 6) {
                        ForEach(GcpAction.allCases, id: \.self) { action in
                            AppButton(title: action.title(language), kind: action == .delete ? .danger : .secondary) {
                                deleteAcknowledged = false
                                model.prepareAction()
                                selection = GcpSelection(row: row, action: action)
                            }
                            .disabled(model.loading || model.error != nil || row.cloudType != 2 || (action == .changeIp && row.status != 2))
                        }
                    }
                }
                .lineLimit(1).padding(.horizontal, 14).padding(.vertical, 10)
                .frame(maxWidth: .infinity, alignment: .leading)
                Divider()
            }
        }
    }

    private func state(_ row: GcpInstanceRecord) -> String {
        switch row.status {
        case 0: return language.text("已停止", "Stopped")
        case 1: return language.text("启动中", "Starting")
        case 2: return language.text("运行中", "Running")
        default: return language.text("未知", "Unknown")
        }
    }

    private func number(_ value: Double?) -> String {
        guard let value = value else { return "—" }
        return NumberFormatter.localizedString(from: NSNumber(value: value), number: .decimal)
    }

    private func cell(_ value: String?, _ width: CGFloat) -> some View {
        let display = value.flatMap { $0.isEmpty ? nil : $0 } ?? "—"
        return Text(display).lineLimit(1)
            .frame(width: width, alignment: .leading).help(value ?? "")
    }

    private func copyValue(_ value: String?, width: CGFloat, secretID: String?) -> some View {
        HStack(spacing: 6) {
            if let value = value, !value.isEmpty {
                Text(secretID.map { revealed.contains($0) } == false ? "••••••••" : value)
                    .truncationMode(.middle).lineLimit(1)
                if let id = secretID {
                    Button {
                        if revealed.contains(id) { revealed.remove(id) } else { revealed.insert(id) }
                    } label: {
                        Image(systemName: revealed.contains(id) ? "eye.slash" : "eye")
                    }
                    .accessibilityLabel(revealed.contains(id) ? language.text("隐藏密码", "Hide password") : language.text("显示密码", "Reveal password"))
                }
                Button {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(value, forType: .string)
                } label: { Image(systemName: "doc.on.doc") }
                .accessibilityLabel(language.text("复制", "Copy"))
            } else { Text("—") }
        }
        .buttonStyle(PlainButtonStyle()).padding(.trailing, 8).frame(width: width, alignment: .leading)
    }

    private func operationSheet(_ item: GcpSelection) -> some View {
        AppSheetChrome(title: item.action.title(language), width: 510, height: 332, showClose: !model.sending,
                       onClose: { selection = nil }, footer: {
            AppButton(title: language.text("关闭", "Close"), kind: .secondary) { selection = nil }.disabled(model.sending)
            if model.actionResult == nil {
                AppButton(title: item.action.title(language), kind: item.action == .delete ? .danger : .primary) {
                    model.execute(item, tenantID: tenantID)
                }.disabled(model.sending || (item.action == .delete && !deleteAcknowledged))
            } else {
                AppButton(title: language.text("刷新列表", "Refresh list"), kind: .secondary) { model.load(tenantID) }
                    .disabled(model.loading)
            }
        }) {
            VStack(alignment: .leading, spacing: 15) {
                Text(item.row.instanceName ?? item.row.id).font(.headline)
                Text([item.row.defName, item.row.zone, item.row.publicIp].compactMap { $0 }.joined(separator: " · "))
                    .foregroundColor(AppTheme.textSecondary(dark))
                if let message = model.actionResult {
                    Text(message)
                    if model.loading { ProgressView() }
                    else if let error = model.error { Text(error).foregroundColor(AppTheme.danger) }
                    else if let row = model.rows.first(where: { $0.id == item.row.id }) {
                        Text("\(state(row)) · \(row.publicIp ?? "—")")
                    } else { Text(language.text("当前页中已无此实例。", "This instance is no longer on the current page.")) }
                } else if model.sending {
                    ProgressView(language.text("正在提交请求", "Submitting request"))
                } else {
                    switch item.action {
                    case .changeIp: Text(language.text("更换公网 IP 会中断当前连接。", "Changing the public IP interrupts existing connections."))
                    case .refresh: Text(language.text("从云服务商重新读取此实例的运行状态。", "Read this instance’s state from the cloud provider."))
                    case .delete:
                        Toggle(language.text("我确认从云服务商删除此实例。", "I confirm deletion of this instance from the cloud provider."),
                               isOn: $deleteAcknowledged)
                    }
                }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

struct GcpBootView: View {
    let back: () -> Void
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController

    var body: some View {
        PageScaffold(title: language.text("GCP 开机", "Create GCP instance"), toolbar: {
            AppButton(title: language.text("返回", "Back"), systemImage: "chevron.left", kind: .secondary, action: back)
            Spacer()
        }) {
            Text(language.text("即将推出", "Coming soon"))
                .font(.system(size: AppTheme.secondarySize))
                .foregroundColor(AppTheme.textSecondary(appearance.isDarkEffective))
                .padding(.horizontal, 20).padding(.top, 12)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        }
    }
}

private struct GcpCredential: Decodable {
    let type, project_id, client_email, private_key_id, private_key: String
    var valid: Bool {
        type == "service_account" && [project_id, client_email, private_key_id, private_key].allSatisfy {
            !$0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
    }
}

struct GcpImportView: View {
    let back: (Bool) -> Void
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @State private var text = ""
    @State private var filename = "service-account.json"
    @State private var credential: GcpCredential?
    @State private var accountName = ""
    @State private var project = ""
    @State private var error: String?
    @State private var saving = false
    @State private var saved = false
    @State private var request: Task<Void, Never>?
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        PageScaffold(title: language.text("GCP 凭据导入", "Import GCP credentials"), toolbar: {
            AppButton(title: language.text("返回", "Back"), systemImage: "chevron.left", kind: .secondary) { back(saved) }
                .disabled(saving)
            Text("Google Cloud").fontWeight(.semibold)
            Spacer()
            AppButton(title: language.text("清除", "Clear"), kind: .secondary) { changeText("") }.disabled(saving || saved)
            AppButton(title: language.text("保存", "Save"), systemImage: "checkmark", kind: .primary) { save() }
                .disabled(saving || saved || credential == nil || trimmed(accountName).isEmpty || trimmed(project).isEmpty)
        }) {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if let message = error { Text(message).foregroundColor(AppTheme.danger) }
                    if saved {
                        Label(language.text("凭据已保存", "Credentials saved"), systemImage: "checkmark.circle.fill")
                            .foregroundColor(AppTheme.success)
                    }
                    if saving { ProgressView(language.text("保存中", "Saving")) }
                    SectionCard(title: language.text("服务账户配置", "Service account configuration")) {
                        Text(language.text("粘贴服务账户 JSON，或选择 JSON 文件以读取凭据。", "Paste service account JSON or choose a JSON file to read its credentials."))
                            .font(.system(size: AppTheme.secondarySize)).foregroundColor(AppTheme.textSecondary(dark))
                        TextEditor(text: Binding(get: { text }, set: { changeText($0) }))
                            .font(.system(.body, design: .monospaced))
                            .frame(minHeight: 135).padding(5)
                            .overlay(RoundedRectangle(cornerRadius: AppTheme.controlRadius).stroke(AppTheme.border(dark)))
                            .accessibilityLabel(language.text("服务账户 JSON", "Service account JSON"))
                        HStack {
                            AppButton(title: language.text("选择 JSON 文件", "Choose JSON file"), systemImage: "folder", kind: .secondary) { choose() }
                            AppButton(title: language.text("解析配置", "Read configuration"), kind: .secondary) { parse() }.disabled(text.isEmpty)
                            if credential != nil { Text(filename).font(.caption) }
                        }
                    }
                    if let credentials = credential {
                        SectionCard(title: language.text("账户信息", "Account details")) {
                            input(language.text("显示名称", "Display name"), $accountName)
                            input(language.text("目标项目", "Target project"), $project)
                            FormFieldRow(label: language.text("服务账户邮箱", "Service account email")) { Text(credentials.client_email) }
                            FormFieldRow(label: language.text("私钥 ID", "Private key ID")) { Text(credentials.private_key_id) }
                        }
                    }
                }.padding(20).frame(maxWidth: .infinity, alignment: .leading).disabled(saving || saved)
            }
        }.onDisappear { request?.cancel() }
    }

    private func input(_ title: String, _ binding: Binding<String>) -> some View {
        FormFieldRow(label: title) { TextField("", text: binding).textFieldStyle(RoundedBorderTextFieldStyle()) }
    }

    private func trimmed(_ value: String) -> String { value.trimmingCharacters(in: .whitespacesAndNewlines) }

    private func changeText(_ value: String) {
        text = value
        credential = nil
        filename = "service-account.json"
        accountName = ""
        project = ""
        error = nil
    }

    private func choose() {
        let panel = NSOpenPanel()
        panel.allowedFileTypes = ["json"]
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do {
            changeText(try String(contentsOf: url, encoding: .utf8))
            filename = url.lastPathComponent
            parse()
        } catch {
            self.error = language.text("无法读取所选文件。", "Could not read the selected file.")
        }
    }

    private func parse() {
        credential = nil
        guard let decoded = try? JSONDecoder().decode(GcpCredential.self, from: Data(text.utf8)), decoded.valid else {
            error = language.text("请提供包含项目 ID、服务账户邮箱、私钥 ID 和私钥的服务账户 JSON。",
                                  "Provide service account JSON with a project ID, client email, private key ID and private key.")
            return
        }
        credential = decoded
        accountName = decoded.project_id
        project = decoded.project_id
        error = nil
    }

    private func save() {
        guard let decoded = credential, !saving, !saved,
              !trimmed(accountName).isEmpty, !trimmed(project).isEmpty else { return }
        let fields = ["userName": trimmed(accountName), "tenantId": decoded.client_email, "fingerprint": decoded.private_key_id,
                      "tenancy": trimmed(project), "region": "", "status": "0", "cloudType": "2"]
        saving = true
        error = nil
        request = Task { @MainActor in
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/tenants/save")
                let raw = try await api.postMultipart(url, fields: fields, fileFieldName: "keyFileStr", filename: filename, fileData: Data(text.utf8))
                guard !Task.isCancelled else { return }
                let reply = try JSONDecoder().decode(GcpListResponse.self, from: raw)
                if reply.success {
                    saved = true
                    changeText("")
                } else {
                    error = reply.message ?? language.text("服务器拒绝保存凭据。", "The server rejected the credentials.")
                }
            } catch {
                guard !Task.isCancelled else { return }
                self.error = language.text("无法确认保存结果，请返回账户列表刷新确认。", "Could not confirm the save. Return to the account list and refresh it.")
            }
            saving = false
        }
    }
}
