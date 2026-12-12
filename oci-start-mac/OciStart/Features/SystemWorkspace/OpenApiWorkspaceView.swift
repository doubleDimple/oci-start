import SwiftUI
import AppKit

private struct ApiText: Decodable {
    let zh, en: String
    func value(_ language: LanguageManager) -> String { language.text(zh, en) }
}
private struct ApiParameter: Decodable, Identifiable {
    var id: String { name }
    let name, type: String
    let required: Bool
    let `in`, defaultValue: String?
    let description: ApiText
}
private struct OpenEndpoint: Decodable, Identifiable {
    let id, group, method, path: String
    let summary, description: ApiText
    let parameters, bodyFields: [ApiParameter]
    let bodyText, responseExample: String
    let streamExample: String?
}
private struct OpenApiCatalog: Decodable {
    let groups: [String: ApiText]
    let endpoints: [OpenEndpoint]
    static let url = Bundle.main.url(forResource: "OpenApiCatalog", withExtension: "json")
    static func read() throws -> Data {
        guard let url = url else { throw APIError.invalidResponse }
        return try Data(contentsOf: url)
    }
    static func document(server: String) throws -> Data {
        guard let catalog = try JSONSerialization.jsonObject(with: read()) as? [String: Any],
              var doc = catalog["document"] as? [String: Any] else { throw APIError.invalidResponse }
        doc["servers"] = [["url": server]]
        return try JSONSerialization.data(withJSONObject: doc, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes])
    }
}

/// A bearer-token request owns its connection independently of the administrator login cookie.
private final class OpenApiResponse: NSObject, ObservableObject, URLSessionDataDelegate {
    @Published private(set) var text = ""
    @Published private(set) var status: Int?
    @Published private(set) var duration: Int?
    @Published private(set) var mime = ""
    @Published private(set) var working = false
    private var session: URLSession?
    private var bytes = Data()
    private var began = Date()

    func reset() {
        session?.invalidateAndCancel()
        session = nil
        bytes = Data()
        working = false
        status = nil
        duration = nil
        mime = ""
        text = ""
    }
    func send(_ request: URLRequest) {
        reset()
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.urlCache = nil
        let next = URLSession(configuration: config, delegate: self, delegateQueue: OperationQueue.main)
        session = next
        working = true
        began = Date()
        next.dataTask(with: request).resume()
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        guard session === self.session, let response = response as? HTTPURLResponse else { completionHandler(.cancel); return }
        status = response.statusCode
        mime = response.mimeType ?? ""
        completionHandler(.allow)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard session === self.session else { return }
        bytes.append(data)
        if mime == "text/event-stream", let decoded = String(data: bytes, encoding: .utf8) { text = decoded }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard session === self.session else { return }
        working = false
        duration = Int(Date().timeIntervalSince(began) * 1000)
        if let error = error { text = error.localizedDescription }
        else if let json = try? JSONSerialization.jsonObject(with: bytes),
                let formatted = try? JSONSerialization.data(withJSONObject: json, options: [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]) {
            text = String(decoding: formatted, as: UTF8.self)
        } else { text = String(decoding: bytes, as: UTF8.self) }
        bytes = Data()
        session.finishTasksAndInvalidate()
        self.session = nil
    }
}

struct OpenApiWorkspaceView: View {
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var navigation: NavigationState
    @State private var catalog: OpenApiCatalog?
    @State private var selected: OpenEndpoint?
    @State private var keyword = ""
    @State private var token = ""
    @State private var visible = false
    @State private var fields: [String: String] = [:]
    @State private var bodyText = ""
    @State private var error: String?
    @State private var showExample = true
    @StateObject private var response = OpenApiResponse()
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        PageScaffold(title: language.text("API 文档", "API documentation"), toolbar: {
            AppButton(title: language.text("Token 配置", "Token settings"), systemImage: "chevron.left", kind: .secondary) {
                navigation.select(.apiTokens)
            }
            Spacer()
            if let issue = error { PageErrorIndicator(message: issue) }
            AppButton(title: language.text("导出 OpenAPI", "Export OpenAPI"), systemImage: "square.and.arrow.up", kind: .secondary) {
                exportDocument()
            }
        }) {
            HStack(alignment: .top, spacing: 0) {
                VStack(alignment: .leading, spacing: 12) {
                    SearchField(text: $keyword, placeholder: language.text("查找接口", "Find an endpoint"), onSubmit: {})
                    ScrollView {
                        VStack(alignment: .leading, spacing: 8) {
                            if let catalog = catalog {
                                ForEach(["ai", "storage"], id: \.self) { group in
                                    let list = catalog.endpoints.filter { $0.group == group && matches($0) }
                                    if !list.isEmpty {
                                        Text(catalog.groups[group]?.value(language) ?? group).font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                                        ForEach(list) { entry in
                                            Button { select(entry) } label: {
                                                VStack(alignment: .leading, spacing: 4) {
                                                    Text(entry.method).font(.system(size: 10, weight: .bold, design: .monospaced)).foregroundColor(AppTheme.sidebarActive)
                                                    Text(entry.summary.value(language)).lineLimit(2)
                                                }.padding(8).frame(maxWidth: .infinity, alignment: .leading)
                                                    .background(entry.id == selected?.id ? AppTheme.statusBg(AppTheme.sidebarActive, dark) : Color.clear)
                                                    .cornerRadius(AppTheme.controlRadius)
                                            }.buttonStyle(PlainButtonStyle())
                                        }
                                    }
                                }
                                if !catalog.endpoints.contains(where: matches) { Text(language.text("没有匹配的接口", "No matching endpoints")).font(.caption) }
                            }
                        }.frame(maxWidth: .infinity, alignment: .leading)
                    }
                }.padding(14).frame(minWidth: 155, idealWidth: 200, maxWidth: 225)
                Divider()
                if let entry = selected {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 16) {
                            Text(entry.summary.value(language)).font(.system(size: 21, weight: .semibold))
                            Text("\(entry.method)  \(entry.path)").font(.system(.body, design: .monospaced)).foregroundColor(AppTheme.sidebarActive)
                            Text(entry.description.value(language)).foregroundColor(AppTheme.textSecondary(dark))
                            SectionCard(title: language.text("身份验证", "Authentication")) {
                                HStack {
                                    if visible { TextField("Bearer token", text: $token) }
                                    else { SecureField("Bearer token", text: $token) }
                                    Button { visible.toggle() } label: { Image(systemName: visible ? "eye.slash" : "eye") }
                                        .accessibilityLabel(language.text("切换密钥可见性", "Toggle token visibility"))
                                }
                            }
                            if !entry.parameters.isEmpty || !entry.bodyFields.isEmpty {
                                SectionCard(title: language.text("参数", "Parameters")) {
                                    ForEach(entry.parameters + entry.bodyFields) { field in
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text(field.name + (field.required ? " *" : "") + "  ·  " + field.type).fontWeight(.medium)
                                            Text(field.description.value(language)).font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                                            if field.in != nil {
                                                TextField(field.name, text: Binding(get: { fields[field.name] ?? "" }, set: { fields[field.name] = $0 }))
                                            }
                                        }.padding(.vertical, 3)
                                    }
                                }
                            }
                            if entry.method == "POST" {
                                SectionCard(title: language.text("请求体", "Request body")) {
                                    TextEditor(text: $bodyText).font(.system(.body, design: .monospaced)).frame(minHeight: 125)
                                }
                            }
                            HStack {
                                if response.working {
                                    AppButton(title: language.text("取消", "Cancel"), kind: .secondary) { response.reset() }
                                } else {
                                    AppButton(title: language.text("发送请求", "Send request"), systemImage: "paperplane", kind: .primary) { send(entry) }
                                }
                                Spacer()
                                Picker("", selection: $showExample) {
                                    Text(language.text("示例", "Example")).tag(true)
                                    Text(language.text("实时响应", "Live response")).tag(false)
                                }.labelsHidden().pickerStyle(SegmentedPickerStyle()).frame(width: 210)
                            }
                            SectionCard(title: language.text("响应", "Response")) {
                                if !showExample {
                                    Text([response.status.map { "HTTP \($0)" }, response.duration.map { "\($0) ms" }, response.mime].compactMap { $0 }.joined(separator: "  "))
                                        .font(.caption)
                                }
                                code(showExample ? entry.responseExample : response.text)
                                if showExample, let stream = entry.streamExample { Text("SSE").font(.caption); code(stream) }
                            }
                            SectionCard(title: "cURL") { code(curl(entry)) }
                        }.padding(20).frame(maxWidth: .infinity, alignment: .leading)
                    }
                } else { EmptyStateView(icon: "doc", title: language.text("无法读取 API 目录", "Could not load API catalog")) }
            }
        }
        .onAppear {
            do {
                let loaded = try JSONDecoder().decode(OpenApiCatalog.self, from: OpenApiCatalog.read())
                catalog = loaded
                if let first = loaded.endpoints.first { select(first) }
            } catch { self.error = error.localizedDescription }
        }
        .onDisappear { token = ""; response.reset() }
    }

    private func matches(_ item: OpenEndpoint) -> Bool {
        let q = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        return q.isEmpty || [item.path, item.method, item.summary.zh, item.summary.en, item.description.zh, item.description.en].contains { $0.localizedCaseInsensitiveContains(q) }
    }

    private func select(_ entry: OpenEndpoint) {
        response.reset()
        selected = entry
        fields = Dictionary(uniqueKeysWithValues: entry.parameters.map { ($0.name, $0.defaultValue ?? "") })
        bodyText = entry.bodyText
        showExample = true
        error = nil
    }

    private func target(_ entry: OpenEndpoint) throws -> URL {
        var query = [String: String]()
        for field in entry.parameters where field.in == "query" {
            let value = (fields[field.name] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
            if !value.isEmpty { query[field.name] = value }
        }
        return try APIClient.shared.makeURL(session.serverURL, path: entry.path, query: query)
    }

    private func send(_ entry: OpenEndpoint) {
        let material = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !material.isEmpty else { error = language.text("请输入 API Token", "Enter an API token"); return }
        do {
            for field in entry.parameters where field.required && (fields[field.name] ?? "").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                error = language.text("请填写", "Enter") + " " + field.name
                return
            }
            var request = URLRequest(url: try target(entry))
            request.httpMethod = entry.method
            request.setValue("Bearer " + material, forHTTPHeaderField: "Authorization")
            for field in entry.parameters where field.in == "header" {
                if let value = fields[field.name], !value.isEmpty { request.setValue(value, forHTTPHeaderField: field.name) }
            }
            if entry.method == "POST" {
                let data = Data(bodyText.utf8)
                guard (try? JSONSerialization.jsonObject(with: data)) != nil else {
                    error = language.text("请求体必须是有效 JSON", "Enter valid JSON in the request body")
                    return
                }
                request.httpBody = data
                request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            }
            error = nil
            showExample = false
            response.send(request)
        } catch { self.error = error.localizedDescription }
    }

    private func curl(_ entry: OpenEndpoint) -> String {
        func quote(_ s: String) -> String { "'" + s.replacingOccurrences(of: "'", with: "'\"'\"'") + "'" }
        guard let url = try? target(entry) else { return "" }
        var parts = ["curl --request " + entry.method + " " + quote(url.absoluteString),
                     "--header " + quote("Authorization: Bearer " + (visible && !token.isEmpty ? token : "<YOUR_API_TOKEN>"))]
        for field in entry.parameters where field.in == "header" {
            if let value = fields[field.name], !value.isEmpty { parts.append("--header " + quote(field.name + ": " + value)) }
        }
        if entry.method == "POST" { parts += ["--header 'Content-Type: application/json'", "--data-raw " + quote(bodyText)] }
        return parts.joined(separator: " \\\n  ")
    }

    private func code(_ value: String) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            Text(value.isEmpty ? "—" : value).font(.system(size: 12, design: .monospaced)).fixedSize(horizontal: false, vertical: true)
                .frame(maxWidth: .infinity, alignment: .leading)
            if !value.isEmpty {
                Button(language.text("复制", "Copy")) {
                    NSPasteboard.general.clearContents()
                    NSPasteboard.general.setString(value, forType: .string)
                }
            }
        }
    }

    private func exportDocument() {
        let panel = NSSavePanel()
        panel.nameFieldStringValue = "oci-start-openapi.json"
        guard panel.runModal() == .OK, let url = panel.url else { return }
        do { try OpenApiCatalog.document(server: session.serverURL).write(to: url, options: .atomic) }
        catch { self.error = error.localizedDescription }
    }
}
