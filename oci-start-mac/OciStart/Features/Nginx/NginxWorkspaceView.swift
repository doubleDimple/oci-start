import SwiftUI
import AppKit

private struct NginxOperation: Identifiable {
    let id = UUID()
    let form: RedwoodAction
    let context: String
    let submit: (RedwoodRecord) async throws -> Any
}
private struct NginxEditItem: Identifiable { let id = UUID(); let row: RedwoodRecord }
private struct NginxReport: Identifiable { let id = UUID(); let title: String; let text: String }

@MainActor
private final class NginxWorkspace: ObservableObject {
    @Published var status: RedwoodRecord = [:]
    @Published var rows: [RedwoodRecord] = []
    @Published var files: [RedwoodRecord] = []
    @Published var certificates: [RedwoodRecord] = []
    @Published var busy = false
    @Published var error = ""
    @Published var report: NginxReport?
    @Published var job: RedwoodRecord = [:]
    @Published var message = ""
    private var request: Task<Void,Never>?
    private var polling: Task<Void,Never>?
    private var token = UUID()

    func cancel() { request?.cancel(); polling?.cancel(); token = UUID(); busy = false }
    func work(_ operation: @escaping @MainActor () async throws -> Void) {
        request?.cancel()
        token = UUID()
        let generation = token
        busy = true
        error = ""
        request = Task { @MainActor in
            do { try await operation() }
            catch { if generation == self.token { self.error = error.localizedDescription } }
            if generation == self.token { self.busy = false }
        }
    }
    func refresh(_ page: NginxPage, service: NginxService, reset: Bool = false) {
        if reset { cancel(); rows = []; files = []; certificates = []; status = [:]; report = nil; job = [:]; message = "" }
        work {
            async let runtime = service.object("/ssl/runtime/status")
            do {
                let records = try await service.collection(page == .service ? "/ssl/config/history" : "/ssl/" + page.rawValue)
                try Task.checkCancellation()
                self.rows = records
                if page == .service {
                    let files = try await service.collection("/ssl/config/files")
                    try Task.checkCancellation()
                    self.files = files
                }
            } catch { try Task.checkCancellation(); self.error = error.localizedDescription }
            let status = try await runtime
            try Task.checkCancellation()
            self.status = status
        }
    }

    func watch(_ id: String, page: NginxPage, service: NginxService) {
        polling?.cancel()
        job = ["id":id,"status":"RUNNING"]
        polling = Task { @MainActor in
            do {
                let path = "/ssl/tasks/" + (try NginxService.component(id))
                while !Task.isCancelled {
                    let current = try await service.object(path)
                    try Task.checkCancellation()
                    self.job = current
                    if current.valueText("status") != "RUNNING" { self.refresh(page,service:service); return }
                    try await Task.sleep(nanoseconds:2_000_000_000)
                }
            } catch { if !Task.isCancelled { self.error = error.localizedDescription } }
        }
    }
    func output(_ title: String, _ text: String) {
        report = NginxReport(title:title,text:text.isEmpty ? resourceText("暂无输出。","No output.") : text)
    }
}

struct NginxWorkspaceView: View {
    let page: NginxPage
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    @StateObject private var model = NginxWorkspace()
    @State private var search = ""
    @State private var expiring = false
    @State private var selected: RedwoodRecord?
    @State private var operation: NginxOperation?
    @State private var editor: NginxEditItem?
    @State private var offset = 0
    private var service: NginxService { NginxService(baseURL:session.serverURL) }
    private var dark: Bool { appearance.isDarkEffective }
    private var rows: [RedwoodRecord] {
        model.rows.filter { row in
            if page == .certificates && expiring {
                let close = ["EXPIRING_SOON","EXPIRED"].contains(row.valueText("status")) || (row["daysLeft"] as? Int).map { $0 < 30 } == true
                if !close { return false }
            }
            let text = page.columns + ["remark","aliases","targetUrl","staticRoot","redirectUrl","issuer","domains"]
            let names = RedwoodCatalog.rows("servers",in:row).map { $0.valueText("address") }
            return search.isEmpty || (text.map { row.valueText($0) } + names).contains { $0.localizedCaseInsensitiveContains(search) }
        }
    }
    private var card: some View {
        RoundedRectangle(cornerRadius:6).fill(AppTheme.cardBg(dark)).overlay(RoundedRectangle(cornerRadius:6).strokeBorder(AppTheme.border(dark),lineWidth:1))
    }
    private func reset() {
        selected = nil; operation = nil; editor = nil; search = ""; expiring = false; offset = 0
        model.refresh(page,service:service,reset:true)
    }

    var body: some View {
        VStack(alignment:.leading,spacing:14) {
            HStack {
                VStack(alignment:.leading,spacing:4) {
                    Text("NGINX").font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                    Text(page.title).font(.system(size:24,weight:.semibold))
                }
                Spacer()
                if model.busy { ProgressView().scaleEffect(0.65).frame(width:24,height:24) }
                Button(action:{ selected = nil; model.refresh(page,service:service) }) { Image(systemName:"arrow.clockwise") }.help(resourceText("刷新","Refresh"))
                Menu(resourceText("操作","Actions")) { mainActions }.fixedSize().disabled(model.busy)
            }
            if !model.error.isEmpty { Text(model.error).font(.callout).foregroundColor(AppTheme.danger).fixedSize(horizontal:false,vertical:true) }
            if !model.message.isEmpty { Text(model.message).font(.callout).foregroundColor(AppTheme.textSecondary(dark)) }
            ScrollView {
                VStack(alignment:.leading,spacing:14) {
                    runtime
                    if !model.job.isEmpty { jobCard }
                    if let row = selected { detail(row) }
                    if page == .service && !model.files.isEmpty { fileList }
                    list
                }.frame(maxWidth:.infinity,alignment:.leading)
            }
        }.padding(22).frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.topLeading)
        .foregroundColor(AppTheme.textPrimary(dark)).background(AppTheme.pageBg(dark))
        .onAppear { reset() }.onChange(of:page.rawValue + session.serverURL) { _ in reset() }
        .onChange(of:search) { _ in offset = 0 }.onChange(of:expiring) { _ in offset = 0 }
        .onDisappear { model.cancel() }
        .onReceive(NotificationCenter.default.publisher(for:.ociReloadCurrentPage)) { _ in selected = nil; model.refresh(page,service:service) }
        .sheet(item:$operation) { item in
            ResourceActionForm(action:item.form,context:item.context,onCancel:{ operation = nil },submitAction:item.submit,onSaved:{ value in
                operation = nil; selected = nil
                model.message = resourceText("操作完成。","Operation completed.")
                let result = value as? RedwoodRecord ?? [:]
                if !result.valueText("taskId").isEmpty { model.watch(result.valueText("taskId"),page:page,service:service) }
                if !result.valueText("output").isEmpty { model.output(item.form.title,result.valueText("output")) }
                model.refresh(page,service:service)
            })
        }
        .background(Color.clear.sheet(item:$editor) { item in
            NginxEditor(stream:page == .streams,row:item.row,certificates:model.certificates,host:model.status.valueText("mode") == "HOST",service:service,
                        close:{ editor = nil },saved:{ editor = nil; selected = nil; model.message = resourceText("配置已保存。","Configuration saved."); model.refresh(page,service:service) })
        })
        .background(Color.clear.sheet(item:$model.report) { report in NginxOutputView(report:report,close:{ model.report = nil }) })
    }

    @ViewBuilder private var runtime: some View {
        if !model.status.isEmpty {
            HStack {
                Image(systemName:model.status["running"] as? Bool == true ? "checkmark.circle.fill" : "minus.circle").foregroundColor(model.status["running"] as? Bool == true ? AppTheme.success : AppTheme.warning(dark))
                Text(model.status["running"] as? Bool == true ? resourceText("运行中","Running") : resourceText("已停止","Stopped")).font(.headline)
                Text(model.status.firstText("version","mode")).font(.caption)
                Spacer()
                if model.status["pendingChanges"] as? Bool == true { Text(resourceText("待应用更改","Pending changes")).foregroundColor(AppTheme.warning(dark)) }
                if !model.status.valueText("problem").isEmpty { Text(model.status.firstText("problemDetail","problem")).lineLimit(3) }
            }.font(.callout).padding(12).background(card)
        }
    }
    private var jobCard: some View {
        VStack(alignment:.leading,spacing:6) {
            HStack {
                Text(model.job.firstText("title","id")).font(.headline); Spacer(); Text(model.job.valueText("status")).font(.caption)
                Button(resourceText("任务日志","Task logs")) { model.output(resourceText("任务日志","Task logs"),(model.job["logs"] as? [String] ?? []).joined(separator:"\n")) }
                if model.job.valueText("status") != "RUNNING" { Button("×") { model.job = [:] } }
            }
            ForEach(Array(RedwoodCatalog.rows("steps",in:model.job).enumerated()),id:\.offset) { entry in
                HStack { Text(entry.element.firstText("label","key")); Spacer(); Text(entry.element.valueText("status")).font(.caption) }
            }
            if !model.job.valueText("error").isEmpty { Text(model.job.valueText("error")).foregroundColor(AppTheme.danger) }
        }.padding(12).background(card)
    }
    private var fileList: some View {
        VStack(alignment:.leading,spacing:8) {
            Text(resourceText("当前配置文件","Current configuration files")).font(.headline)
            ForEach(Array(model.files.enumerated()),id:\.offset) { entry in
                Button(entry.element.firstText("name","path")) { model.output(entry.element.firstText("name","path"),entry.element.valueText("content")) }
            }
        }.frame(maxWidth:.infinity,alignment:.leading).padding(14).background(card)
    }
    private var list: some View {
        let items = rows
        let start = min(offset,max(0,(items.count-1)/20))*20
        return VStack(alignment:.leading,spacing:10) {
            HStack {
                Text(page == .service ? resourceText("配置版本","Configuration history") : page.title).font(.headline)
                Spacer()
                if page == .certificates { Toggle(resourceText("即将过期","Expiring"),isOn:$expiring) }
                TextField(resourceText("筛选","Filter"),text:$search).frame(maxWidth:180)
            }
            HStack { ForEach(page.columns,id:\.self) { key in Text(RedwoodCatalog.label(key)).font(.caption).frame(maxWidth:.infinity,alignment:.leading) }; Image(systemName:"chevron.right").hidden() }.padding(8).background(AppTheme.cardSubtle(dark))
            ForEach(Array(items.dropFirst(start).prefix(20).enumerated()),id:\.offset) { entry in
                Button(action:{ open(entry.element) }) {
                    HStack {
                        ForEach(page.columns,id:\.self) { key in Text(entry.element.valueText(key).isEmpty ? "—" : entry.element.valueText(key)).lineLimit(1).frame(maxWidth:.infinity,alignment:.leading) }
                        Image(systemName:"chevron.right").foregroundColor(AppTheme.brand(dark))
                    }.padding(6).contentShape(Rectangle())
                }.buttonStyle(PlainButtonStyle())
                Divider()
            }
            if items.isEmpty { Text(resourceText("没有匹配记录。","No matching records.")).font(.callout).foregroundColor(AppTheme.textSecondary(dark)).padding(8) }
            if items.count > 20 {
                HStack { Spacer()
                    Button("‹") { offset = max(0,start/20-1) }.disabled(start == 0)
                    Text("\(start/20+1) / \((items.count+19)/20)").font(.caption)
                    Button("›") { offset = start/20+1 }.disabled(start+20 >= items.count)
                }
            }
        }.padding(14).background(card)
    }

    private func open(_ row: RedwoodRecord) {
        let client = service
        model.work {
            let id = try NginxService.component(row.localResourceID)
            let value: RedwoodRecord
            if page == .streams { value = row }
            else { value = try await client.object(page == .service ? "/ssl/config/history/" + id : "/ssl/" + page.rawValue + "/" + id) }
            try Task.checkCancellation()
            selected = value
        }
    }
    private func detail(_ row: RedwoodRecord) -> some View {
        let keys = page == .sites ? ["domain","siteType","aliases","targetUrl","staticRoot","redirectUrl","listenPort","httpsPort","enabled","status","remark"]
            : page == .streams ? ["name","protocol","listenPort","method","connectTimeout","proxyTimeout","ipAllow","ipDeny","status","remark"]
            : page == .certificates ? ["domain","domains","issuer","type","keyType","status","issueDate","expireDate","daysLeft","autoRenew","lastError"]
            : ["version","createdAt","reason"]
        return VStack(alignment:.leading,spacing:8) {
            HStack { Text(row.firstText("domain","name","version")).font(.headline); Spacer()
                if page != .service { Menu(resourceText("记录操作","Record actions")) { recordActions(row) }.fixedSize() }
                Button("×") { selected = nil }
            }
            ForEach(keys.filter { !row.valueText($0).isEmpty },id:\.self) { key in
                HStack(alignment:.top) { Text(RedwoodCatalog.label(key)).font(.caption).foregroundColor(.secondary).frame(width:138,alignment:.leading); Text(row.valueText(key)).font(.callout) }
            }
            if page == .service {
                Button(resourceText("显示版本差异","View revision diff")) { model.output(resourceText("版本差异","Revision diff"),row.valueText("diff")) }
                ForEach(Array(RedwoodCatalog.rows("files",in:row).enumerated()),id:\.offset) { entry in Button(entry.element.valueText("name")) { model.output(entry.element.valueText("name"),entry.element.valueText("content")) } }
            }
        }.padding(14).background(card)
    }

    @ViewBuilder private var mainActions: some View {
        switch page {
        case .sites:
            Button(resourceText("创建站点","Create site")) { edit([:]) }
            Button(resourceText("Cloudflare 一键配置","Provision with Cloudflare")) { provision() }
        case .streams:
            Button(resourceText("创建端口转发","Create stream")) { edit([:]) }.disabled(model.status["streamSupported"] as? Bool == false)
        case .certificates:
            Button(resourceText("申请证书","Issue certificate")) {
                let form = RedwoodAction("申请证书","Issue certificate","/ssl/certificates/issue",[:],[ResourceInput("domains",.list),.choice("provider",["LETS_ENCRYPT","CF_ORIGIN"]),.choice("keyType",["EC256","RSA2048"]),ResourceInput("email",required:false),ResourceInput("autoRenew",.toggle,"true")])
                formRequest(form)
            }
            Button(resourceText("导入 PEM 证书","Import PEM certificate")) { importCertificate() }
            Button(resourceText("ACME 设置","ACME settings")) { settings(acme:true) }
        case .service:
            ForEach(["test","reload","restart","start","stop"],id:\.self) { key in
                Button(NginxLabels.label(key)) { formRequest(RedwoodAction(NginxLabels.label(key),NginxLabels.label(key),"/ssl/runtime/action/" + key)) }
                    .disabled(model.status["canManage"] as? Bool != true)
            }
            Button(resourceText("应用配置","Apply configuration")) { formRequest(RedwoodAction("应用配置","Apply configuration","/ssl/runtime/apply")) }
            Button(resourceText("安装 Nginx","Install Nginx")) { formRequest(RedwoodAction("安装 Nginx","Install Nginx","/ssl/runtime/install")) }.disabled(model.status["canInstall"] as? Bool != true)
            Button(resourceText("全局设置","Global settings")) { settings(acme:false) }
            Button(resourceText("刷新 Cloudflare IP","Refresh Cloudflare IPs")) { formRequest(RedwoodAction("刷新 Cloudflare IP","Refresh Cloudflare IPs","/ssl/config/global/refresh-cf-ips")) }
        }
        Divider()
        Button(resourceText("全局访问日志","Global access log")) { logs("/ssl/logs",type:"access") }
        Button(resourceText("全局错误日志","Global error log")) { logs("/ssl/logs",type:"error") }
    }

    @ViewBuilder private func recordActions(_ row: RedwoodRecord) -> some View {
        let path = "/ssl/" + page.rawValue + "/" + row.localResourceID
        if page == .sites || page == .streams {
            Button(resourceText("编辑","Edit")) { edit(row) }
            Button(row["enabled"] as? Bool == true ? resourceText("停用","Disable") : resourceText("启用","Enable")) {
                formRequest(RedwoodAction("更改启用状态","Change enabled state",path + "/toggle",["enabled":row["enabled"] as? Bool != true]),context:row.firstText("name","domain"))
            }
            Button(resourceText("测试上游连接","Test upstream connection")) { probe(path) }
            if page == .sites {
                Button(resourceText("访问日志","Access log")) { logs(path + "/logs",type:"access") }
                Button(resourceText("错误日志","Error log")) { logs(path + "/logs",type:"error") }
                if row.valueText("siteType") == "STATIC" { Button(resourceText("上传静态 ZIP","Upload static ZIP")) { uploadStatic(row) } }
            }
        } else if page == .certificates {
            if row.valueText("type") != "UPLOADED" {
                Button(resourceText("续签","Renew")) { formRequest(RedwoodAction("续签","Renew",path + "/renew"),context:row.valueText("domain")) }
                Button(resourceText("切换自动续签","Toggle auto-renew")) { formRequest(RedwoodAction("切换自动续签","Toggle auto-renew",path + "/auto-renew",["enabled":row["autoRenew"] as? Bool != true]),method:"PUT",context:row.valueText("domain")) }
            }
            Button(resourceText("导出证书 ZIP","Export certificate ZIP")) { exportCertificate(row) }.disabled(row.valueText("status") == "PENDING")
            if !row.valueText("taskId").isEmpty { Button(resourceText("签发进度","Issuance progress")) { model.watch(row.valueText("taskId"),page:page,service:service) } }
        }
        Divider()
        Button(resourceText("删除","Delete")) {
            let form = RedwoodAction("删除","Delete",path + "/delete")
            let client = service
            operation = NginxOperation(form:form,context:row.firstText("domain","name"),submit:{ _ in try await client.request(path,method:"DELETE") })
        }.disabled(page == .certificates && !RedwoodCatalog.rows("usedBy",in:row).isEmpty)
    }

    private func formRequest(_ form: RedwoodAction, method: String = "POST", context: String? = nil) {
        let client = service
        operation = NginxOperation(form:form,context:context ?? page.title,submit:{ body in
            let value = try await client.request(form.path,method:method,body:body)
            if let result = value as? RedwoodRecord, result["ok"] as? Bool == false {
                throw APIError.serverMessage(result.firstText("output","message"))
            }
            return value
        })
    }
    private func edit(_ row: RedwoodRecord) {
        if page == .streams { editor = NginxEditItem(row:row); return }
        let client = service
        model.work {
            let certs = try await client.collection("/ssl/certificates")
            try Task.checkCancellation()
            model.certificates = certs
            editor = NginxEditItem(row:row)
        }
    }
    private func logs(_ path: String,type: String) {
        let client = service
        model.work {
            let result = try await client.object(path,query:["type":type,"lines":"200"])
            try Task.checkCancellation()
            model.output(result.firstText("file"),(result["lines"] as? [String] ?? []).joined(separator:"\n"))
        }
    }
    private func probe(_ path: String) {
        let client = service
        model.work {
            guard let result = try await client.request(path + "/probe",method:"POST") as? RedwoodRecord else { throw APIError.invalidResponse }
            try Task.checkCancellation()
            let items = result["results"] as? [RedwoodRecord] ?? [result]
            let text = items.map { item in
                ["address","reachable","latencyMs","statusCode","error"].compactMap { key in
                    let value = item.valueText(key)
                    return value.isEmpty ? nil : RedwoodCatalog.label(key) + "  " + value
                }.joined(separator:"\n")
            }.joined(separator:"\n\n")
            model.output(resourceText("连接测试","Connection test"),text)
        }
    }
    private func settings(acme: Bool) {
        let client = service
        let path = acme ? "/ssl/certificates/settings" : "/ssl/config/global"
        model.work {
            let previous = try await client.object(path)
            try Task.checkCancellation()
            let fields: [ResourceInput] = acme ? [
                ResourceInput("email",.text,previous.valueText("email"),required:false),ResourceInput("staging",.toggle,previous["staging"] as? Bool == true ? "true" : "false")
            ] : [
                ResourceInput("gzip",.toggle,previous["gzip"] as? Bool == true ? "true" : "false"),ResourceInput("maxBodySize",.text,previous.valueText("maxBodySize")),
                ResourceInput("serverTokens",.toggle,previous["serverTokens"] as? Bool == true ? "true" : "false"),ResourceInput("ipDeny",.list,previous.valueText("ipDeny"),required:false)
            ]
            let form = RedwoodAction(acme ? "ACME 设置" : "全局设置",acme ? "ACME settings" : "Global settings",path,[:],fields)
            operation = NginxOperation(form:form,context:page.title,submit:{ input in
                var data = previous.merging(input) { _,n in n }
                if acme && input["email"] == nil { data["email"] = NSNull() }
                if !acme && input["ipDeny"] == nil { data["ipDeny"] = [String]() }
                return try await client.request(path,method:"PUT",body:data)
            })
        }
    }

    private func provision() {
        let client = service
        model.work {
            let context = try await client.object("/ssl/provision/context")
            let certs = try await client.collection("/ssl/certificates")
            try Task.checkCancellation()
            guard context["cloudflareReady"] as? Bool == true else { throw APIError.serverMessage(context.valueText("cloudflareProblem").isEmpty ? resourceText("请先配置 Cloudflare。","Configure Cloudflare first.") : context.valueText("cloudflareProblem")) }
            let zones = RedwoodCatalog.rows("zones",in:context)
            let fields: [ResourceInput] = [
                .select("zoneId",zones),ResourceInput("subdomain",required:false),ResourceInput("targetUrl"),ResourceInput("dnsEnabled",.toggle,"true"),ResourceInput("ip",.text,context.valueText("publicIpv4"),required:false),ResourceInput("proxied",.toggle,"true"),
                ResourceInput("httpsEnabled",.toggle,"true"),.choice("provider",["AUTO","LETS_ENCRYPT","CF_ORIGIN","EXISTING"]),
                .select("certificateId",certs.map { $0.merging(["displayName":$0.valueText("domain")]) { _,n in n } },required:false),
                ResourceInput("wildcard",.toggle,"false"),ResourceInput("forceHttps",.toggle,"true"),ResourceInput("fixSslMode",.toggle,"true"),ResourceInput("websocket",.toggle,"true"),ResourceInput("cfRealIp",.toggle,"true")
            ]
            let form = RedwoodAction("Cloudflare 一键配置","Provision with Cloudflare","/ssl/provision",[:],fields)
            operation = NginxOperation(form:form,context:page.title,submit:{ body in
                let zoneID = body.valueText("zoneId")
                guard let zone = zones.first(where:{ $0.localResourceID == zoneID }), NginxDraft.validURL(body.valueText("targetUrl")) else { throw APIError.invalidResponse }
                let certID = Int(body.valueText("certificateId"))
                if body["httpsEnabled"] as? Bool == true && body.valueText("provider") == "EXISTING" && certID == nil { throw APIError.serverMessage(resourceText("请选择证书。","Select a certificate.")) }
                let dns: RedwoodRecord = ["enabled":body["dnsEnabled"] ?? false,"ip":body.valueText("ip"),"proxied":body["proxied"] ?? false]
                let https: RedwoodRecord = ["enabled":body["httpsEnabled"] ?? false,"provider":body.valueText("provider"),"certificateId":certID as Any? ?? NSNull(),"wildcard":body["wildcard"] ?? false,"forceHttps":body["forceHttps"] ?? false,"fixSslMode":body["fixSslMode"] ?? false]
                let payload: RedwoodRecord = ["zoneId":zoneID,"zoneName":zone.valueText("name"),"subdomain":body.valueText("subdomain").lowercased(),"targetUrl":body.valueText("targetUrl"),"dns":dns,"https":https,"websocket":body["websocket"] ?? false,"cfRealIp":body["cfRealIp"] ?? false]
                return try await client.request(form.path,method:"POST",body:payload)
            })
        }
    }

    private func openFile(title: String, extensions: [String]) -> URL? {
        let picker = NSOpenPanel()
        picker.title = title
        picker.canChooseDirectories = false
        picker.allowsMultipleSelection = false
        picker.allowedFileTypes = extensions
        return picker.runModal() == .OK ? picker.url : nil
    }

    private func uploadStatic(_ row: RedwoodRecord) {
        guard let file = openFile(title:resourceText("选择静态站点 ZIP","Choose static site ZIP"),extensions:["zip"]) else { return }
        let form = RedwoodAction("替换站点内容","Replace site contents","/static-upload",["action":"delete"])
        let client = service
        operation = NginxOperation(form:form,context:row.valueText("domain") + " · " + file.lastPathComponent,submit:{ _ in
            try await client.upload(site:row.localResourceID,file:file)
        })
    }

    private func importCertificate() {
        guard let cert = openFile(title:resourceText("选择证书链（PEM）","Select certificate chain (PEM)"),extensions:["pem","crt","cer"]),
              let key = openFile(title:resourceText("选择匹配的私钥（PEM）","Select matching private key (PEM)"),extensions:["pem","key"]) else { return }
        let client = service
        let form = RedwoodAction("导入证书","Import certificate","/ssl/certificates/upload")
        operation = NginxOperation(form:form,context:cert.lastPathComponent + " · " + key.lastPathComponent,submit:{ _ in
            func pem(_ file: URL) throws -> String {
                guard let size = try file.resourceValues(forKeys:[.fileSizeKey]).fileSize, size > 0, size <= 1024*1024 else { throw APIError.invalidResponse }
                return try String(contentsOf:file,encoding:.utf8)
            }
            return try await client.request(form.path,method:"POST",body:["certPem":try pem(cert),"keyPem":try pem(key)])
        })
    }
    private func exportCertificate(_ row: RedwoodRecord) {
        let client = service
        let id = row.localResourceID
        let picker = NSSavePanel()
        picker.allowedFileTypes = ["zip"]
        let domain = row.valueText("domain").replacingOccurrences(of:"*.",with:"wildcard.")
        picker.nameFieldStringValue = (NginxDraft.validDomain(domain) ? domain : "nginx") + "-certificate.zip"
        guard picker.runModal() == .OK, let url = picker.url else { return }
        model.work {
            try await TenantsService(baseURL:client.baseURL).sendExportCode()
            try Task.checkCancellation()
            let form = RedwoodAction("验证并导出证书","Verify and export certificate","/download",[:],[ResourceInput("verifyCode",.password)])
            operation = NginxOperation(form:form,context:row.valueText("domain"),submit:{ input in
                try await client.certificateArchive(id:id,code:input.valueText("verifyCode"),destination:url)
                return NSNull()
            })
        }
    }
}

private enum NginxLabels {
    static func label(_ key: String) -> String {
        let chinese = ["test":"校验配置","reload":"重载配置","restart":"重启服务","start":"启动服务","stop":"停止服务","siteType":"站点类型","domain":"域名","aliases":"域名别名","targetUrl":"目标 URL","staticRoot":"静态目录","staticIndex":"首页文件","spaFallback":"SPA 回退","redirectUrl":"重定向 URL","redirectCode":"重定向状态码","redirectKeepPath":"保留请求路径","loadBalance":"负载均衡","balanceEnabled":"启用负载均衡","servers":"上游服务器","locations":"路径规则","users":"认证用户","protocol":"协议","ipAllow":"允许的 IP / CIDR","ipDeny":"拒绝的 IP / CIDR","forceHttps":"强制 HTTPS","httpsEnabled":"启用 HTTPS","listenPort":"监听端口","httpsPort":"HTTPS 端口","certificateId":"证书","extraConfig":"附加 Nginx 配置","proxyTimeout":"代理超时（秒）","connectTimeout":"连接超时（秒）","authEnabled":"启用基本认证","realm":"认证域","username":"用户名","password":"密码","enabled":"启用","weight":"权重","maxFails":"最大失败次数","failTimeout":"失败超时","backup":"备用","down":"停用","address":"地址","method":"负载均衡方法","remark":"备注","name":"名称","hostHeader":"Host 请求头","maxBodySize":"最大请求体","cfRealIp":"使用 Cloudflare 真实 IP","path":"路径","keepalive":"保持连接","gzip":"Gzip 压缩","serverTokens":"显示服务器版本"]
        let english = ["test":"Test configuration","reload":"Reload configuration","restart":"Restart service","start":"Start service","stop":"Stop service"]
        return resourceText(chinese[key] ?? RedwoodCatalog.label(key),english[key] ?? RedwoodCatalog.label(key))
    }
}

private struct NginxOutputView: View {
    let report: NginxReport
    let close: () -> Void
    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            HStack { Text(report.title).font(.headline); Spacer()
                Button(resourceText("复制","Copy")) { NSPasteboard.general.clearContents(); NSPasteboard.general.setString(report.text,forType:.string) }
                Button(resourceText("关闭","Close"),action:close)
            }
            ScrollView([.horizontal,.vertical]) { Text(report.text).font(.system(size:12,design:.monospaced)).frame(maxWidth:.infinity,alignment:.leading) }
        }.padding(18).frame(minWidth:560,idealWidth:700,minHeight:340,idealHeight:460)
    }
}

private struct NginxEditor: View {
    let stream: Bool
    let row: RedwoodRecord
    let certificates: [RedwoodRecord]
    let host: Bool
    let service: NginxService
    let close: () -> Void
    let saved: () -> Void
    @State private var draft: NginxDraft
    @State private var section = "general"
    @State private var message = ""
    @State private var previewText = ""
    @State private var working = false

    init(stream: Bool,row: RedwoodRecord,certificates: [RedwoodRecord],host: Bool,service: NginxService,close: @escaping () -> Void,saved: @escaping () -> Void) {
        self.stream = stream; self.row = row; self.certificates = certificates; self.host = host; self.service = service; self.close = close; self.saved = saved
        _draft = State(initialValue:NginxDraft(stream:stream,row:row))
    }
    private var sections: [String] { stream ? ["general","upstream","access"] : ["general","upstream","tls","access","advanced"] }
    private func sectionName(_ key: String) -> String {
        switch key {
        case "general": return resourceText("基本信息","General")
        case "upstream": return resourceText("上游与路径","Upstreams and paths")
        case "tls": return "TLS"
        case "access": return resourceText("访问控制","Access control")
        default: return resourceText("高级","Advanced")
        }
    }
    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            Text(row.isEmpty ? resourceText("创建配置","Create configuration") : resourceText("编辑配置","Edit configuration")).font(.title2)
            Picker("",selection:$section) { ForEach(sections,id:\.self) { Text(sectionName($0)).tag($0) } }.pickerStyle(SegmentedPickerStyle()).labelsHidden()
            ScrollView {
                VStack(alignment:.leading,spacing:12) {
                    if section == "general" { general }
                    if section == "upstream" { upstream }
                    if section == "tls" { tls }
                    if section == "access" { access }
                    if section == "advanced" { advanced }
                    if !previewText.isEmpty {
                        Divider()
                        Text(resourceText("配置预览","Configuration preview")).font(.headline)
                        Text(previewText).font(.system(size:12,design:.monospaced))
                    }
                }.padding(3).frame(maxWidth:.infinity,alignment:.leading)
            }
            if !message.isEmpty { ScrollView { Text(message).font(.callout).foregroundColor(.red).frame(maxWidth:.infinity,alignment:.leading) }.frame(maxHeight:82) }
            Divider()
            HStack {
                if !stream { Button(resourceText("预览生成配置","Preview configuration")) { submit(preview:true) } }
                Spacer()
                Button(resourceText("取消","Cancel"),action:close)
                Button(resourceText("保存","Save")) { submit(preview:false) }
            }.disabled(working)
        }.padding(20).frame(width:600,height:560)
    }
    private func binding(_ key: String) -> Binding<String> {
        Binding(get:{ draft.values.valueText(key) },set:{ draft.values[key] = $0 })
    }
    private func field(_ key: String, hint: String = "") -> some View {
        VStack(alignment:.leading,spacing:3) { Text(NginxLabels.label(key)).font(.caption); TextField(hint,text:binding(key)) }
    }
    private func flag(_ key: String) -> some View {
        Toggle(NginxLabels.label(key),isOn:Binding(get:{ draft.values[key] as? Bool == true },set:{ draft.values[key] = $0 }))
    }
    private func picker(_ key: String, _ choices: [String]) -> some View {
        Picker(NginxLabels.label(key),selection:binding(key)) { ForEach(choices,id:\.self) { Text($0).tag($0) } }
    }
    @ViewBuilder private var general: some View {
        if stream {
            field("name")
            HStack { picker("protocol",["TCP","UDP","TCP_UDP"]); field("listenPort") }
            HStack { field("connectTimeout"); field("proxyTimeout") }
        } else {
            picker("siteType",["PROXY","STATIC","REDIRECT"])
            field("domain")
            field("aliases",hint:resourceText("以逗号分隔","Separate with commas"))
            if draft.values.valueText("siteType") == "PROXY" { field("targetUrl",hint:"https://"); flag("websocket") }
            else if draft.values.valueText("siteType") == "REDIRECT" {
                field("redirectUrl",hint:"https://"); picker("redirectCode",["301","302","307","308"]); flag("redirectKeepPath")
            } else {
                if host { field("staticRoot") }
                field("staticIndex"); flag("spaFallback")
            }
            field("listenPort")
        }
        field("remark"); flag("enabled")
    }
    @ViewBuilder private var upstream: some View {
        if stream || draft.values.valueText("siteType") == "PROXY" {
            if !stream { flag("balanceEnabled"); field("hostHeader") }
            if stream || draft.values["balanceEnabled"] as? Bool == true {
                picker("method",["ROUND_ROBIN","LEAST_CONN","IP_HASH"])
                if !stream { field("keepalive") }
                nested("servers",text:["address","weight","maxFails","failTimeout"],flags:["backup","down"])
            }
            if !stream { nested("locations",text:["path","targetUrl","hostHeader"],flags:["websocket"]) }
        } else { Text(resourceText("上游设置适用于代理站点。","Upstream settings apply to proxy sites.")) }
    }
    @ViewBuilder private var tls: some View {
        flag("httpsEnabled")
        if draft.values["httpsEnabled"] as? Bool == true {
            Picker(NginxLabels.label("certificateId"),selection:binding("certificateId")) {
                Text("—").tag("")
                ForEach(Array(certificates.enumerated()),id:\.offset) { entry in Text(entry.element.valueText("domain")).tag(entry.element.localResourceID) }
            }
            field("httpsPort"); flag("forceHttps"); flag("hsts")
        }
    }
    @ViewBuilder private var access: some View {
        field("ipAllow",hint:resourceText("以逗号分隔的 IP / CIDR","Comma-separated IPs or CIDRs"))
        field("ipDeny",hint:resourceText("以逗号分隔的 IP / CIDR","Comma-separated IPs or CIDRs"))
        if !stream {
            flag("authEnabled")
            if draft.values["authEnabled"] as? Bool == true { field("realm"); nested("users",text:["username","password"],flags:[]) }
        }
    }
    private var advanced: some View {
        VStack(alignment:.leading,spacing:10) {
            flag("cfRealIp"); field("maxBodySize"); field("proxyTimeout")
            Text(NginxLabels.label("extraConfig")).font(.caption)
            TextEditor(text:binding("extraConfig")).font(.system(size:12,design:.monospaced)).frame(height:125)
        }
    }
    private func subrows(_ group: String) -> [RedwoodRecord] {
        group == "users" ? draft.users : group == "locations" ? draft.locations : draft.servers
    }
    private func assign(_ group: String, _ rows: [RedwoodRecord]) {
        if group == "users" { draft.users = rows } else if group == "locations" { draft.locations = rows } else { draft.servers = rows }
    }
    private func update(_ group: String,_ index: Int,_ key: String,_ value: Any) {
        var items = subrows(group)
        guard items.indices.contains(index) else { return }
        items[index][key] = value
        assign(group,items)
    }
    private func nested(_ group: String, text: [String], flags: [String]) -> some View {
        VStack(alignment:.leading,spacing:7) {
            HStack { Text(NginxLabels.label(group)).font(.headline); Spacer()
                Button("+") { assign(group,subrows(group) + [group == "users" ? ["username":"","password":""] : group == "locations" ? NginxDraft.location : NginxDraft.server]) }
            }
            ForEach(Array(subrows(group).indices),id:\.self) { index in
                VStack(alignment:.leading,spacing:6) {
                    ForEach(text,id:\.self) { key in
                        HStack {
                            Text(NginxLabels.label(key)).font(.caption).frame(width:105,alignment:.leading)
                            let value = Binding<String>(get:{ subrows(group).indices.contains(index) ? subrows(group)[index].valueText(key) : "" },set:{ update(group,index,key,$0) })
                            if key == "password" { SecureField("",text:value) } else { TextField("",text:value) }
                        }
                    }
                    HStack {
                        ForEach(flags,id:\.self) { key in
                            Toggle(NginxLabels.label(key),isOn:Binding(get:{ subrows(group).indices.contains(index) && subrows(group)[index][key] as? Bool == true },set:{ update(group,index,key,$0) }))
                        }
                        Spacer()
                        Button(resourceText("移除","Remove")) {
                            var items = subrows(group); guard items.indices.contains(index) else { return }; items.remove(at:index); assign(group,items)
                        }
                    }
                }.padding(7)
                Divider()
            }
        }
    }
    private func submit(preview: Bool) {
        guard !working else { return }
        working = true; message = ""
        Task { @MainActor in
            defer { working = false }
            do {
                var payload = try draft.payload()
                let id = row.localResourceID
                if preview {
                    if !id.isEmpty { payload["id"] = Int(id) }
                    guard let result = try await service.request("/ssl/sites/preview",method:"POST",body:payload) as? RedwoodRecord else { throw APIError.invalidResponse }
                    previewText = result.valueText("content")
                } else {
                    let base = stream ? "/ssl/streams" : "/ssl/sites"
                    _ = try await service.request(id.isEmpty ? base : base + "/" + (try NginxService.component(id)),method:id.isEmpty ? "POST" : "PUT",body:payload)
                    saved()
                }
            } catch { message = error.localizedDescription }
        }
    }
}
