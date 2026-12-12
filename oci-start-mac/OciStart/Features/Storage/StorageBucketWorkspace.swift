import SwiftUI
import AppKit

enum BucketWorkspaceTab: String, CaseIterable { case objects, links, settings }

struct StorageBucketWorkspace: View {
    let scope: StorageBucketScope
    let tab: BucketWorkspaceTab
    @ObservedObject var model: StorageViewModel
    @EnvironmentObject private var session: AppSession
    @ObservedObject private var language = LanguageManager.shared
    @State private var details: StorageBucketDetails?
    @State private var links: [StorageParItem]?
    @State private var access = "NoPublicAccess"
    @State private var versioning = ""
    @State private var tiering = "Disabled"
    @State private var busy = false
    @State private var error: String?
    @State private var sequence = UUID()
    private var service: StorageService { StorageService(baseURL: session.serverURL) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    if tab == .links {
                        Text(language.text("预认证外链", "Pre-authenticated requests")).font(.headline)
                        if let links = links {
                            Text(language.text("\(links.filter { !$0.expired }.count) 个有效", "\(links.filter { !$0.expired }.count) active")).font(.caption)
                        }
                        Spacer()
                        AppButton(title: language.text("创建外链", "Create PAR"), systemImage: "plus", kind: .primary, enabled: !busy) {
                            model.activeSheet = .createPar(scope, "")
                        }
                    } else {
                        Text(language.text("属性与配额", "Bucket settings and quota")).font(.headline)
                        Spacer()
                    }
                    AppButton(title: language.text("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary, isLoading: busy) { load() }
                }
                if let error = error { Text(error).foregroundColor(AppTheme.danger).fixedSize(horizontal: false, vertical: true) }
                if tab == .links {
                    if let links = links {
                        if links.isEmpty {
                            Text(language.text("此存储桶暂无预认证外链", "This bucket has no pre-authenticated requests"))
                                .foregroundColor(.secondary).padding(.vertical)
                        }
                        ForEach(links) { link in linkRow(link); Divider() }
                    }
                } else if let details = details { settings(details) }
            }.padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }
        .onAppear { load() }
        .onChange(of: model.parRevision) { _ in if tab == .links { load() } }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in if !busy { load() } }
    }

    private func linkRow(_ link: StorageParItem) -> some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 5) {
                HStack {
                    Text(link.name?.isEmpty == false ? link.name! : link.id).fontWeight(.semibold).lineLimit(1).help(link.id)
                    StatusBadge(text: link.expired ? language.text("已过期", "Expired") : language.text("有效", "Active"),
                                tone: link.expired ? .neutral : .success)
                }
                Text([link.accessType, link.objectName ?? language.text("整桶", "Whole bucket"), link.bucketListingAction].joined(separator: " · ")).lineLimit(1)
                Text(language.text("到期 \(link.timeExpires ?? "—")", "Expires \(link.timeExpires ?? "—")")).font(.caption).foregroundColor(.secondary)
            }
            Spacer()
            AppButton(title: language.text("吊销", "Revoke"), kind: .danger, enabled: !busy) {
                guard AppAlert.confirm(title: language.text("吊销外链", "Revoke request"),
                    message: language.text("吊销 \(link.name ?? link.id) 后，使用此外链的客户端将立即失去访问权限。",
                                           "Clients using \(link.name ?? link.id) will lose access immediately.")) else { return }
                revoke(link)
            }
        }
    }

    private func settings(_ item: StorageBucketDetails) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionCard(title: language.text("容量与免费额度参考", "Usage and free tier reference")) {
                Text("\(item.approximateSize.map(StorageJSON.formatSize) ?? "—") / \(StorageJSON.formatSize(item.freeLimitBytes))").font(.headline)
                if let bytes = item.approximateSize, item.freeLimitBytes > 0 {
                    ProgressView(value: min(1, max(0, Double(bytes) / Double(item.freeLimitBytes))))
                }
                detail(language.text("近似对象数", "Approximate objects"), item.approximateCount.map(String.init) ?? "—")
                detail(language.text("存储层", "Storage tier"), item.storageTier)
                detail(language.text("创建时间", "Created"), item.timeCreated ?? "—")
                if let id = item.id { Button(action: { copyBucketValue(id) }) { Label(id, systemImage: "doc.on.doc").lineLimit(1) }.help(id) }
            }
            SectionCard(title: language.text("访问权限与存储策略", "Visibility and protection policies")) {
                Picker(language.text("公共访问", "Visibility"), selection: $access) {
                    ForEach(["NoPublicAccess", "ObjectRead", "ObjectReadWithoutList"], id: \.self) { Text($0).tag($0) }
                }
                Picker(language.text("版本控制", "Versioning"), selection: $versioning) {
                    Text(language.text("保持现状", "Keep current") + " · " + item.versioning).tag("")
                    Text("Enabled").tag("Enabled")
                    Text("Suspended").tag("Suspended")
                }
                Picker(language.text("自动分层", "Auto-tiering"), selection: $tiering) {
                    Text("Disabled").tag("Disabled"); Text("InfrequentAccess").tag("InfrequentAccess")
                }
                HStack {
                    if item.isReadOnly { Text(language.text("只读桶", "Read-only bucket")).foregroundColor(.secondary) }
                    Spacer()
                    AppButton(title: language.text("保存属性", "Save changes"), kind: .primary, enabled: !busy && !item.isReadOnly) { save() }
                }
            }.disabled(busy || item.isReadOnly)
        }
    }
    private func detail(_ label: String, _ value: String) -> some View {
        HStack { Text(label).foregroundColor(.secondary); Spacer(); Text(value).lineLimit(1).help(value) }
    }
    private func display(_ result: StorageBucketDetails) {
        details = result
        access = result.publicAccessType
        versioning = ["Enabled", "Suspended"].contains(result.versioning) ? result.versioning : ""
        tiering = result.autoTiering
    }
    private func load() {
        let token = UUID()
        sequence = token
        busy = true
        error = nil
        Task { @MainActor in
            do {
                if tab == .links {
                    let rows = try await service.parList(scope)
                    guard token == sequence else { return }
                    links = rows
                } else {
                    let result = try await service.bucketDetails(scope)
                    guard token == sequence else { return }
                    display(result)
                }
            } catch { if token == sequence { self.error = error.localizedDescription } }
            if token == sequence { busy = false }
        }
    }
    private func save() {
        guard !busy, details != nil else { return }
        busy = true
        error = nil
        var patch = ["publicAccessType": access, "autoTiering": tiering]
        if !versioning.isEmpty { patch["versioning"] = versioning }
        let changes = patch
        Task { @MainActor in
            do {
                let updated = try await service.bucketDetails(scope, update: changes)
                display(updated)
                model.applyBucketDetails(updated, scope: scope)
                ToastCenter.shared.success(language.text("存储桶属性已保存", "Bucket settings saved"))
            } catch { self.error = error.localizedDescription }
            busy = false
        }
    }
    private func revoke(_ link: StorageParItem) {
        guard !busy else { return }
        busy = true
        error = nil
        Task { @MainActor in
            do {
                try await service.revokePar(scope, id: link.id)
                let rows = try await service.parList(scope)
                links = rows
                if rows.contains(where: { $0.id == link.id }) {
                    self.error = language.text("已收到吊销回执，该外链仍在列表中，请刷新核对。", "Revocation was acknowledged. The request is still listed. Refresh to check its state.")
                }
            } catch {
                self.error = error.localizedDescription
                links = try? await service.parList(scope)
            }
            busy = false
        }
    }
}

private func copyBucketValue(_ value: String) {
    NSPasteboard.general.clearContents()
    NSPasteboard.general.setString(value, forType: .string)
}

struct StorageParEditor: View {
    let scope: StorageBucketScope
    @ObservedObject var model: StorageViewModel
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var session: AppSession
    @State private var name = ""
    @State private var access: String
    @State private var objectName: String
    @State private var listing = "Deny"
    @State private var ttl = 86400
    @State private var expiration = Date().addingTimeInterval(604800)
    @State private var result: StorageParReceipt?
    @State private var busy = false
    @State private var submitted = false
    @State private var error: String?

    init(scope: StorageBucketScope, objectName: String, model: StorageViewModel) {
        self.scope = scope
        self.model = model
        _access = State(initialValue: objectName.isEmpty ? "AnyObjectRead" : "ObjectRead")
        _objectName = State(initialValue: objectName)
    }

    private var single: Bool { !access.hasPrefix("Any") }
    private var valid: Bool {
        (!single || !objectName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) && (ttl > 0 || expiration.timeIntervalSinceNow > 60)
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(language.text("创建预认证外链", "Create pre-authenticated request")).font(.title2)
            Text(scope.namespace + " / " + scope.name).foregroundColor(.secondary)
            if let result = result {
                Text(language.text("完整链接仅在此处显示一次，请复制保存。", "The full URL is shown once. Copy and save it before closing."))
                TextField("", text: .constant(result.fullUrl)).textFieldStyle(RoundedBorderTextFieldStyle())
                if let expiry = result.timeExpires {
                    Text(language.text("到期时间", "Expires") + " · " + expiry).font(.caption).foregroundColor(.secondary)
                }
                TextField("cURL", text: .constant(result.curlExample(fallbackAccess: access))).textFieldStyle(RoundedBorderTextFieldStyle())
                HStack {
                    AppButton(title: language.text("复制 cURL", "Copy cURL"), systemImage: "doc.on.doc", kind: .secondary) {
                        copyBucketValue(result.curlExample(fallbackAccess: access))
                        ToastCenter.shared.success(language.text("已复制 cURL", "cURL copied"))
                    }
                AppButton(title: language.text("复制链接", "Copy URL"), systemImage: "doc.on.doc", kind: .primary) {
                    copyBucketValue(result.fullUrl)
                    ToastCenter.shared.success(language.text("已复制外链", "URL copied"))
                }
                }
            } else {
                Form {
                    TextField(language.text("名称（可选）", "Name (optional)"), text: $name)
                    Picker(language.text("权限", "Access"), selection: $access) {
                        ForEach(["AnyObjectRead", "AnyObjectWrite", "AnyObjectReadWrite", "ObjectRead", "ObjectWrite", "ObjectReadWrite"], id: \.self) { Text($0).tag($0) }
                    }
                    TextField(single ? language.text("对象名", "Object name") : language.text("对象前缀（可选）", "Object prefix (optional)"), text: $objectName)
                    if !single {
                        Picker(language.text("对象列表", "Bucket listing"), selection: $listing) {
                            Text(language.text("禁止列出", "Deny")).tag("Deny"); Text(language.text("允许列出", "List objects")).tag("ListObjects")
                        }
                    }
                    Picker(language.text("有效期", "Expiration"), selection: $ttl) {
                        Text(language.text("1 小时", "1 hour")).tag(3600); Text(language.text("1 天", "1 day")).tag(86400)
                        Text(language.text("7 天", "7 days")).tag(604800); Text(language.text("30 天", "30 days")).tag(2592000)
                        Text(language.text("1 年", "1 year")).tag(31536000); Text(language.text("自定义", "Custom")).tag(0)
                    }
                    if ttl == 0 { DatePicker(language.text("过期时间", "Expires"), selection: $expiration) }
                }.disabled(busy || submitted)
            }
            if let error = error { Text(error).foregroundColor(AppTheme.danger).fixedSize(horizontal: false, vertical: true) }
            HStack {
                Spacer()
                AppButton(title: language.text("关闭", "Close"), kind: .secondary, enabled: !busy) { model.activeSheet = nil }
                if result == nil && !submitted {
                    AppButton(title: language.text("创建", "Create"), kind: .primary, isLoading: busy, enabled: valid && !busy) { create() }
                }
            }
        }.padding(24).frame(width: 480).frame(minHeight: 290)
    }
    private func create() {
        guard !busy, !submitted, valid else { return }
        busy = true
        var options: [String: Any] = ["accessType": access]
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanObject = objectName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !cleanName.isEmpty { options["name"] = cleanName }
        if !cleanObject.isEmpty { options["objectName"] = cleanObject }
        if !single { options["bucketListingAction"] = listing }
        if ttl > 0 { options["validitySeconds"] = ttl }
        else { options["timeExpires"] = ISO8601DateFormatter().string(from: expiration) }
        let fields = options
        Task { @MainActor in
            do {
                result = try await StorageService(baseURL: session.serverURL).createPar(scope, options: fields)
                submitted = true
            } catch {
                if case APIError.serverMessage = error {
                    self.error = error.localizedDescription
                } else {
                    submitted = true
                    self.error = language.text("未收到有效回执，请关闭并核对外链列表后再操作。", "No valid receipt was received. Close and check the request list before trying again.")
                }
            }
            busy = false
            model.parRevision += 1
        }
    }
}

import PDFKit

/// Stream only the requested object. A redirected login page is never rendered as its contents.
private final class BucketPreviewTransfer: NSObject, ObservableObject, URLSessionDataDelegate {
    @Published private(set) var data: Data?
    @Published private(set) var error: String?
    private var session: URLSession?
    private var bytes = Data()
    private let limit: Int
    private let expected: Int64
    private var failure: String?
    private var compressed = false
    private var announced: Int64 = -1
    init(limit: Int, expected: Int64) { self.limit = limit; self.expected = expected }

    func load(_ url: URL) {
        cancel()
        data = nil; error = nil; failure = nil; bytes = Data(); compressed = false; announced = -1
        guard expected <= Int64(limit) else { error = tooLarge; return }
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = .shared
        config.timeoutIntervalForRequest = 30
        let connection = URLSession(configuration: config, delegate: self, delegateQueue: .main)
        session = connection
        var request = URLRequest(url: url)
        request.setValue("XMLHttpRequest", forHTTPHeaderField: "X-Requested-With")
        connection.dataTask(with: request).resume()
    }
    func cancel() { session?.invalidateAndCancel(); session = nil }
    private var tooLarge: String {
        LanguageManager.shared.text("文件超过预览上限 \(limit / 1048576) MiB", "File exceeds the \(limit / 1048576) MiB preview limit")
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) { completionHandler(nil) }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard self.session === session else { completionHandler(.cancel); return }
        guard let http = response as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            failure = LanguageManager.shared.text("无法读取对象，请检查会话或权限。", "Unable to read this object. Check your session and permissions.")
            completionHandler(.cancel); return
        }
        announced = response.expectedContentLength
        if let encoding = http.value(forHTTPHeaderField: "Content-Encoding") { compressed = !encoding.isEmpty && encoding.lowercased() != "identity" }
        guard announced <= Int64(limit) else { failure = tooLarge; completionHandler(.cancel); return }
        completionHandler(.allow)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard self.session === session, failure == nil else { return }
        guard data.count <= limit - bytes.count else { failure = tooLarge; dataTask.cancel(); return }
        bytes.append(data)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard self.session === session else { return }
        if let failure = failure { self.error = failure }
        else if let error = error { self.error = error.localizedDescription }
        else if !compressed && (Int64(bytes.count) != expected || (announced >= 0 && Int64(bytes.count) != announced)) {
            self.error = LanguageManager.shared.text("对象大小已变化，请刷新文件列表。", "Object size changed. Refresh the object list.")
        } else { data = bytes }
        bytes = Data()
        session.finishTasksAndInvalidate()
        self.session = nil
    }
}

private struct BucketPDFPreview: NSViewRepresentable {
    let document: PDFDocument
    func makeNSView(context: Context) -> PDFView { let view = PDFView(); view.autoScales = true; view.document = document; return view }
    func updateNSView(_ view: PDFView, context: Context) { }
}

struct StorageObjectPreview: View {
    let scope: StorageBucketScope
    let item: StorageObjectItem
    @ObservedObject var model: StorageViewModel
    @StateObject private var transfer: BucketPreviewTransfer
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var session: AppSession
    @State private var requestError: String?
    private let ext: String
    private let textFile: Bool

    init(scope: StorageBucketScope, item: StorageObjectItem, model: StorageViewModel) {
        self.scope = scope; self.item = item; self.model = model
        let fileExtension = (item.name as NSString).pathExtension.lowercased()
        let isText = ["txt", "log", "md", "json", "xml", "html", "htm"].contains(fileExtension)
        ext = fileExtension
        textFile = isText
        let byteLimit = (isText ? 2 : 50) * 1048576
        _transfer = StateObject(wrappedValue: BucketPreviewTransfer(limit: byteLimit, expected: item.size))
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                VStack(alignment: .leading) {
                    Text(item.name).font(.headline).lineLimit(1)
                    Text(scope.name + " · " + item.sizeText).foregroundColor(.secondary)
                }
                Spacer()
                AppButton(title: language.text("下载", "Download"), kind: .secondary) { model.downloadObject(item) }
                AppButton(title: language.text("关闭", "Close"), kind: .secondary) { model.activeSheet = nil }
            }
            Divider()
            if let error = requestError ?? transfer.error {
                Text(error).foregroundColor(AppTheme.danger)
                AppButton(title: language.text("重试", "Retry"), kind: .secondary) { load() }
            } else if let data = transfer.data {
                if textFile {
                    ScrollView([.vertical, .horizontal]) {
                        Text(String(decoding: data, as: UTF8.self)).font(.system(.body, design: .monospaced))
                    }
                } else if ext == "pdf", data.starts(with: Data("%PDF-".utf8)), let document = PDFDocument(data: data) {
                    BucketPDFPreview(document: document)
                } else if ext != "pdf", let image = NSImage(data: data) {
                    Image(nsImage: image).resizable().scaledToFit().frame(maxWidth: .infinity, maxHeight: .infinity)
                } else { Text(language.text("无法解码文件，请下载查看。", "Unable to decode this file. Download it to view it.")) }
            } else { ProgressView() }
            Spacer(minLength: 0)
        }.padding(18).frame(width: 620, height: 435).onAppear { load() }.onDisappear { transfer.cancel() }
    }
    private func load() {
        requestError = nil
        do {
            guard let tenant = Int64(scope.tenantID) else { throw APIError.invalidResponse }
            let url = try StorageService(baseURL: session.serverURL).objectPreviewURL(tenantId: tenant, namespace: scope.namespace, bucketName: scope.name, objectName: item.name)
            transfer.load(url)
        } catch { requestError = error.localizedDescription }
    }
}

struct StorageUploadHistory: View {
    let scope: StorageBucketScope
    @ObservedObject var model: StorageViewModel
    @EnvironmentObject private var session: AppSession
    @ObservedObject private var language = LanguageManager.shared
    @State private var rows: [ResumableUpload]?
    @State private var busy = false
    @State private var error: String?
    private var service: StorageService { StorageService(baseURL: session.serverURL) }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text(language.text("断点续传任务", "Resumable uploads")).font(.title2)
                Spacer()
                AppButton(title: language.text("刷新", "Refresh"), kind: .secondary, isLoading: busy) { reload() }
                AppButton(title: language.text("关闭", "Close"), kind: .secondary, enabled: !busy) { model.activeSheet = nil }
            }
            Text(scope.name).foregroundColor(.secondary)
            if let error = error { Text(error).foregroundColor(AppTheme.danger) }
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if let rows = rows, rows.isEmpty {
                        Text(language.text("此桶没有未完成的分片任务。", "No multipart uploads are pending in this bucket.")).padding(.vertical)
                    }
                    ForEach(rows ?? []) { row in
                        HStack {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(row.objectName).fontWeight(.semibold).lineLimit(1)
                                Text("\(row.completedPartCount) / \(row.totalParts.map(String.init) ?? "—") " + language.text("分片", "parts")).foregroundColor(.secondary)
                            }
                            Spacer()
                            AppButton(title: language.text("选择源文件续传", "Select source file"), kind: .secondary, enabled: row.validSource && !busy) { chooseSource(row) }
                            AppButton(title: language.text("取消任务", "Cancel upload"), kind: .danger, enabled: !busy) { abort(row) }
                        }
                        Divider()
                    }
                }
            }
        }.padding(20).frame(width: 580, height: 385).onAppear { reload() }
    }
    private func reload() {
        guard !busy else { return }
        busy = true; error = nil
        Task { @MainActor in
            do { rows = try await service.resumableUploads(scope) }
            catch { self.error = error.localizedDescription }
            busy = false
        }
    }
    private func chooseSource(_ row: ResumableUpload) {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        guard panel.runModal() == .OK, let url = panel.url else { return }
        let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize
        guard let size = size, Int64(size) == row.totalSize, url.lastPathComponent == (row.objectName as NSString).lastPathComponent else {
            error = language.text("请选择文件名和大小均匹配的原始文件。", "Choose the original file with the same name and size.")
            return
        }
        guard AppAlert.confirm(title: language.text("使用原始文件继续上传", "Resume with the original file"),
            message: language.text("确认是原文件 \(row.objectName)？已上传的分片将保留，只传输缺少的分片。",
                                   "Confirm this is the original file \(row.objectName). Only missing parts will be uploaded.")) else { return }
        model.startUpload(files: [url], resume: row)
    }
    private func abort(_ row: ResumableUpload) {
        guard !busy, let id = Int64(scope.tenantID), AppAlert.confirm(title: language.text("终止分片上传", "Abort multipart upload"),
            message: language.text("将清理 \(row.objectName) 已上传的分片。", "Uploaded parts for \(row.objectName) will be discarded.")) else { return }
        busy = true; error = nil
        Task { @MainActor in
            do { try await service.abortMultipart(tenantId: id, namespace: scope.namespace, bucketName: scope.name, objectName: row.objectName, uploadId: row.id) }
            catch { self.error = error.localizedDescription }
            do {
                let latest = try await service.resumableUploads(scope)
                rows = latest
                if latest.contains(where: { $0.id == row.id }) && self.error == nil {
                    self.error = language.text("任务仍在列表中，请刷新核对。", "The upload is still listed. Refresh to check its state.")
                }
            } catch { self.error = error.localizedDescription }
            model.refreshResumableCount()
            busy = false
        }
    }
}
