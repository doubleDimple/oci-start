import SwiftUI
import AppKit

private struct ProbeReport: Decodable, Hashable {
    let serverId: String
    let serverIp, totalUploadTraffic, totalDownloadTraffic, lastCheckTime, lastConnectionTime: String?
    let online: Bool?
    let cpuUsage, memoryUsage, diskUsage, totalMemory, totalDisk: Double?
    let cpuCores: Int?
    var validID: Bool { !serverId.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !serverId.contains("\0") }

    enum CodingKeys: String, CodingKey {
        case serverId, serverIp, totalUploadTraffic, totalDownloadTraffic, lastCheckTime, lastConnectionTime
        case online, cpuUsage, memoryUsage, diskUsage, totalMemory, totalDisk, cpuCores
    }
    init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        func text(_ key: CodingKeys) -> String? { try? c.decode(String.self, forKey: key) }
        func number(_ key: CodingKeys, max: Double = .greatestFiniteMagnitude) -> Double? {
            guard let n = try? c.decode(Double.self, forKey: key), n.isFinite, n >= 0, n <= max else { return nil }
            return n
        }
        serverId = text(.serverId) ?? ""
        serverIp = text(.serverIp)
        totalUploadTraffic = text(.totalUploadTraffic)
        totalDownloadTraffic = text(.totalDownloadTraffic)
        lastCheckTime = text(.lastCheckTime)
        lastConnectionTime = text(.lastConnectionTime)
        online = try? c.decode(Bool.self, forKey: .online)
        cpuUsage = number(.cpuUsage, max: 100)
        memoryUsage = number(.memoryUsage, max: 100)
        diskUsage = number(.diskUsage, max: 100)
        totalMemory = number(.totalMemory)
        totalDisk = number(.totalDisk)
        cpuCores = (try? c.decode(Int32.self, forKey: .cpuCores)).flatMap { $0 >= 0 ? Int($0) : nil }
    }
}

private struct ProbeRow: Identifiable {
    enum ID: Hashable { case single(String), duplicate(ProbeReport, Int) }
    let id: ID
    let report: ProbeReport

    static func indexed(_ reports: [ProbeReport]) -> [ProbeRow] {
        let counts = Dictionary(grouping: reports, by: \.serverId)
        var occurrences = [ProbeReport: Int]()
        return reports.map { report in
            if counts[report.serverId]?.count == 1 { return ProbeRow(id: .single(report.serverId), report: report) }
            let occurrence = occurrences[report, default: 0]
            occurrences[report] = occurrence + 1
            return ProbeRow(id: .duplicate(report, occurrence), report: report)
        }
    }
}

@MainActor
private final class ProbeMetricsModel: ObservableObject {
    enum Result { case idle, confirmed, unknown }
    @Published private(set) var rows: [ProbeRow] = []
    @Published private(set) var loading = false
    @Published private(set) var updated: Date?
    @Published private(set) var readError: String?
    @Published private(set) var result: Result = .idle
    @Published private(set) var writing = false
    @Published private(set) var target: ProbeRow?
    @Published var automatic = true { didSet { syncPolling() } }
    @Published var foreground = true { didSet { syncPolling() } }
    private var visible = false
    private var timer: Task<Void, Never>?
    private var read: Task<Void, Never>?
    private let owner = UUID()

    func start() {
        visible = true
        NavigationState.shared.setLeaveGuard(owner: owner) { [weak self] in self?.writing != true }
        refresh()
    }
    func stop() {
        visible = false
        timer?.cancel()
        read?.cancel()
        loading = false
        NavigationState.shared.removeLeaveGuard(owner: owner)
    }
    func refresh() {
        guard visible, !writing, !loading else { return }
        timer?.cancel()
        loading = true
        readError = nil
        read = Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/api/metrics/status")
                let raw = try await api.getJSON(url, headers: ["Cache-Control":"no-cache", "Pragma":"no-cache"])
                let reports = try JSONDecoder().decode([ProbeReport].self, from: raw)
                guard !Task.isCancelled else { return }
                rows = ProbeRow.indexed(reports)
                updated = Date()
            } catch {
                guard !Task.isCancelled else { return }
                readError = error.localizedDescription
            }
            loading = false
            schedule()
        }
    }
    private func syncPolling() {
        timer?.cancel()
        if visible && automatic && foreground && target == nil { refresh() }
    }
    private func schedule() {
        timer?.cancel()
        guard visible, automatic, foreground, target == nil else { return }
        timer = Task { [weak self] in
            do { try await Task.sleep(nanoseconds: 5_000_000_000) } catch { return }
            self?.refresh()
        }
    }
    func open(_ row: ProbeRow) {
        guard target == nil, !writing, row.report.validID else { return }
        timer?.cancel()
        read?.cancel()
        loading = false
        result = .idle
        target = row
    }
    func close() {
        guard !writing else { return }
        target = nil
        result = .idle
        syncPolling()
    }
    func remove() {
        guard let row = target, row.report.validID, visible, !writing, result == .idle else { return }
        let opaqueID = row.report.serverId
        writing = true
        Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/api/metrics/deleteMetrics", query: ["serverId": opaqueID])
                var request = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 86_400)
                request.setValue("application/json", forHTTPHeaderField: "Accept")
                request.setValue("no-cache, no-store", forHTTPHeaderField: "Cache-Control")
                request.setValue("no-cache", forHTTPHeaderField: "Pragma")
                request.setValue("XMLHttpRequest", forHTTPHeaderField: "X-Requested-With")
                let (data, http) = try await api.data(for: request, longRunning: true)
                struct Receipt: Decodable { let success: Bool }
                guard (200..<300).contains(http.statusCode), try JSONDecoder().decode(Receipt.self, from: data).success else { throw APIError.invalidResponse }
                guard visible else { return }
                result = .confirmed
                rows.removeAll { $0.report.serverId == opaqueID }
            } catch {
                guard visible else { return }
                result = .unknown
            }
            writing = false
            refresh()
        }
    }
}

struct ProbeMetricsView: View {
    var back: (() -> Void)? = nil
    @StateObject private var model = ProbeMetricsModel()
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var navigation: NavigationState
    @State private var search = ""
    @State private var status = -1
    private var dark: Bool { appearance.isDarkEffective }
    private var filtered: [ProbeRow] {
        let q = search.trimmingCharacters(in: .whitespacesAndNewlines)
        return model.rows.filter {
            let data = $0.report
            return (q.isEmpty || data.serverId.localizedCaseInsensitiveContains(q) || (data.serverIp ?? "").localizedCaseInsensitiveContains(q))
                && (status == -1 || (data.online.map { $0 ? 1 : 0 } ?? 2) == status)
        }
    }
    var body: some View {
        PageScaffold(title: language.text("监控管理", "Monitoring"), toolbar: {
            AppButton(title: language.text("返回", "Back"), systemImage: "chevron.left", kind: .secondary) {
                if let back = back { back() } else { navigation.select(.instances) }
            }.disabled(model.writing)
            SearchField(text: $search, placeholder: language.text("搜索上报标识或 IP", "Search reported ID or IP"), onSubmit: {}, maxWidth: 220)
            Picker("", selection: $status) {
                Text(language.text("全部状态", "All states")).tag(-1)
                Text(language.text("在线", "Online")).tag(1)
                Text(language.text("离线", "Offline")).tag(0)
                Text(language.text("未知", "Unknown")).tag(2)
            }.labelsHidden().frame(width: 110)
            Spacer()
            if let error = model.readError { PageErrorIndicator(message: error) { model.refresh() } }
            AppButton(title: language.text("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary) { model.refresh() }
                .disabled(model.writing || model.loading)
        }, content: {
            if filtered.isEmpty {
                if model.updated == nil && model.loading { ProgressView() }
                else {
                    EmptyStateView(icon: "waveform.path.ecg",
                                   title: model.readError != nil && model.updated == nil ? language.text("读取失败", "Could not load probes")
                                     : model.rows.isEmpty ? language.text("暂无探针上报", "No probe reports") : language.text("没有匹配的探针", "No matching probes"),
                                   actionTitle: !search.isEmpty || status != -1 ? language.text("清除筛选", "Clear filters") : nil) { search = ""; status = -1 }
                }
            } else {
                VStack(alignment: .leading, spacing: 8) {
                    if model.readError != nil { Text(language.text("显示上次成功读取的探针快照。", "Showing the last successful probe snapshot.")).padding(.horizontal, 14) }
                    if model.rows.contains(where: { if case .duplicate = $0.id { return $0.report.validID }; return false }) {
                        Text(language.text("多个报告使用同一标识。删除会影响此标识的所有记录。", "Multiple reports use the same ID. Deletion affects all records with that ID.")).padding(.horizontal, 14)
                    }
                    table
                }
            }
        }, footer: {
            HStack {
                Text("\(filtered.count) / \(model.rows.count)")
                if let date = model.updated { Text(DateFormatter.localizedString(from: date, dateStyle: .none, timeStyle: .medium)) }
                Spacer()
                if model.automatic && (!model.foreground || model.target != nil) {
                    Text(language.text("自动刷新已暂停", "Auto refresh paused")).foregroundColor(AppTheme.textSecondary(dark))
                }
                Toggle(language.text("每 5 秒刷新", "Refresh every 5 seconds"), isOn: $model.automatic)
            }.font(.caption).padding(14)
        })
        .onAppear { model.foreground = NSApp.isActive; model.start() }
        .onDisappear { model.stop() }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didResignActiveNotification)) { _ in model.foreground = false }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in model.foreground = true }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in model.refresh() }
        .sheet(item: Binding(get: { model.target }, set: { if $0 == nil { model.close() } })) { row in
            deletion(row).environmentObject(appearance)
        }
    }

    private var table: some View {
        DataList(minimumWidth: 1320) {
            DataListColumnHeader(title: language.text("上报标识", "Reported ID"), width: 190)
            DataListColumnHeader(title: "IP", width: 145)
            DataListColumnHeader(title: language.text("状态", "State"), width: 80)
            DataListColumnHeader(title: "CPU", width: 125)
            DataListColumnHeader(title: language.text("内存", "Memory"), width: 125)
            DataListColumnHeader(title: language.text("磁盘", "Disk"), width: 125)
            DataListColumnHeader(title: language.text("累计上传", "Total upload"), width: 115)
            DataListColumnHeader(title: language.text("累计下载", "Total download"), width: 115)
            DataListColumnHeader(title: language.text("上报时间", "Last report"), width: 170)
            DataListColumnHeader(title: language.text("操作", "Actions"))
        } content: {
            ForEach(filtered) { row in
                let data = row.report
                HStack(spacing: 0) {
                    Text(data.validID ? data.serverId : language.text("未提供标识", "No reported ID")).frame(width: 190, alignment: .leading)
                    Text(data.serverIp ?? "—").frame(width: 145, alignment: .leading)
                    StatusBadge(text: data.online.map { $0 ? language.text("在线", "Online") : language.text("离线", "Offline") } ?? language.text("未知", "Unknown"),
                                tone: data.online == true ? .success : .neutral).frame(width: 80, alignment: .leading)
                    usage(data.cpuUsage, detail: data.cpuCores.map { "\($0) " + language.text("核", "cores") })
                    usage(data.memoryUsage, detail: data.totalMemory.map { number($0) + " GB" })
                    usage(data.diskUsage, detail: data.totalDisk.map { number($0) + " GB" })
                    Text(data.totalUploadTraffic ?? "—").frame(width: 115, alignment: .leading)
                    Text(data.totalDownloadTraffic ?? "—").frame(width: 115, alignment: .leading)
                    Text(data.lastCheckTime ?? "—").frame(width: 170, alignment: .leading)
                    AppButton(title: language.text("删除", "Delete"), kind: .danger) { model.open(row) }
                        .disabled(!data.validID || model.writing)
                }.lineLimit(1).padding(.horizontal, 14).padding(.vertical, 10).frame(maxWidth: .infinity, alignment: .leading)
                Divider()
            }
        }
    }

    private func number(_ value: Double) -> String {
        NumberFormatter.localizedString(from: NSNumber(value: value), number: .decimal)
    }
    private func usage(_ value: Double?, detail: String?) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text((value.map { number($0) + "%" } ?? "—") + " · " + (detail ?? "—")).lineLimit(1).font(.caption)
            if let value = value { ProgressView(value: value, total: 100).progressViewStyle(LinearProgressViewStyle()) }
        }.frame(width: 108, alignment: .leading).frame(width: 125, alignment: .leading)
    }
    private func deletion(_ row: ProbeRow) -> some View {
        AppSheetChrome(title: language.text("删除探针记录", "Delete probe records"), width: 500, height: 315, showClose: !model.writing,
                       onClose: { model.close() }, footer: {
            AppButton(title: language.text("关闭", "Close"), kind: .secondary) { model.close() }.disabled(model.writing)
            if model.result == .idle {
                AppButton(title: language.text("确认删除", "Confirm deletion"), kind: .danger) { model.remove() }.disabled(model.writing)
            } else if model.readError != nil {
                AppButton(title: language.text("重新读取", "Read again"), kind: .secondary) { model.refresh() }.disabled(model.loading)
            }
        }) {
            VStack(alignment: .leading, spacing: 12) {
                Text(row.report.serverId).font(.headline)
                Text(language.text("将删除此标识下的全部本地监控记录。探针仍可继续上报并创建新记录。",
                                   "All local monitoring records for this ID will be removed. The probe can still report and recreate them."))
                if model.writing { ProgressView() }
                if model.result == .unknown { Text(language.text("删除结果未确认。", "Could not confirm the deletion.")).foregroundColor(AppTheme.warning(dark)) }
                if model.result == .confirmed {
                    Text(language.text("已收到删除回执。", "Deletion acknowledged."))
                    if !model.loading && model.readError == nil && model.rows.contains(where: { $0.report.serverId == row.report.serverId }) {
                        Text(language.text("刷新后再次发现此标识的记录。", "A record with this ID appeared again after refresh."))
                    }
                }
                if let issue = model.readError { Text(issue).foregroundColor(AppTheme.danger) }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}
