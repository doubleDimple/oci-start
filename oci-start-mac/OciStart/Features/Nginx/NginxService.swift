import Foundation

enum NginxPage: String, CaseIterable {
    case sites, certificates, streams, service
    var title: String {
        switch self {
        case .sites: return resourceText("站点管理","Sites")
        case .certificates: return resourceText("SSL 证书","SSL certificates")
        case .streams: return resourceText("端口转发","Port forwarding")
        case .service: return resourceText("服务与配置","Service and configuration")
        }
    }
    var columns: [String] {
        switch self {
        case .sites: return ["domain","siteType","status"]
        case .certificates: return ["domain","expireDate","status"]
        case .streams: return ["name","listenPort","protocol"]
        case .service: return ["version","createdAt","reason"]
        }
    }
}

struct NginxService {
    let baseURL: String
    private var client: APIClient { APIClient.shared }

    func unwrap(_ data: Data) throws -> Any {
        guard let envelope = try JSONSerialization.jsonObject(with:data) as? RedwoodRecord, let ok = envelope["success"] as? Bool else { throw APIError.invalidResponse }
        if !ok {
            var message = envelope.valueText("message")
            if let validation = envelope["data"] as? RedwoodRecord {
                if let line = validation["errorLine"] as? RedwoodRecord {
                    message += "\n" + [line.valueText("file"),line.valueText("line"),line.valueText("message")].filter { !$0.isEmpty }.joined(separator:" · ")
                }
                let output = validation.valueText("nginxOutput")
                if !output.isEmpty { message += "\n" + output }
            }
            throw APIError.serverMessage(message.isEmpty ? resourceText("请求失败","Request failed") : message)
        }
        return envelope["data"] ?? NSNull()
    }

    func request(_ path: String, method: String = "GET", body: RedwoodRecord = [:], query: [String:String] = [:]) async throws -> Any {
        let url = try client.makeURL(baseURL,path:path,query:query)
        var request = URLRequest(url:url)
        request.httpMethod = method
        request.timeoutInterval = 110
        request.setValue("application/json",forHTTPHeaderField:"Accept")
        request.setValue("XMLHttpRequest",forHTTPHeaderField:"X-Requested-With")
        if method == "PUT" || method == "POST" {
            request.setValue("application/json; charset=utf-8",forHTTPHeaderField:"Content-Type")
            request.httpBody = try JSONSerialization.data(withJSONObject:body)
        }
        let (data, response) = try await client.data(for:request,longRunning:true)
        guard (200..<300).contains(response.statusCode) else {
            if let envelope = try? JSONSerialization.jsonObject(with:data) as? RedwoodRecord, envelope["success"] as? Bool == false { _ = try unwrap(data) }
            throw APIError.serverMessage(HTTPURLResponse.localizedString(forStatusCode:response.statusCode))
        }
        return try unwrap(data)
    }

    func collection(_ path: String) async throws -> [RedwoodRecord] {
        guard let data = try await request(path) as? [RedwoodRecord] else { throw APIError.invalidResponse }
        return data
    }

    func object(_ path: String, query: [String:String] = [:]) async throws -> RedwoodRecord {
        guard let data = try await request(path,query:query) as? RedwoodRecord else { throw APIError.invalidResponse }
        return data
    }

    static func component(_ id: String) throws -> String {
        let allowed = CharacterSet(charactersIn:"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-. _").subtracting(CharacterSet.whitespaces)
        guard !id.isEmpty, id != ".", id != "..", id.rangeOfCharacter(from:allowed.inverted) == nil else { throw APIError.invalidResponse }
        return id
    }

    func upload(site: String, file: URL) async throws -> Any {
        let values = try file.resourceValues(forKeys:[.fileSizeKey,.isRegularFileKey])
        guard file.pathExtension.lowercased() == "zip",values.isRegularFile == true, let size = values.fileSize, size > 0, size <= 100*1024*1024 else {
            throw APIError.serverMessage(resourceText("请选择不超过 100 MB 的 ZIP 文件。","Choose a ZIP archive up to 100 MB."))
        }
        let url = try client.makeURL(baseURL,path:"/ssl/sites/" + (try Self.component(site)) + "/static-upload")
        return try unwrap(try await client.postMultipart(url,fields:[:],fileFieldName:"file",fileURL:file))
    }

    func certificateArchive(id: String, code: String, destination: URL) async throws {
        let normalized = code.trimmingCharacters(in:.whitespacesAndNewlines).uppercased()
        guard normalized.range(of:"^[A-Z0-9]{8}$",options:.regularExpression) != nil else {
            throw APIError.serverMessage(resourceText("请输入 8 位导出验证码。","Enter the eight-character export verification code."))
        }
        let url = try client.makeURL(baseURL,path:"/ssl/certificates/" + (try Self.component(id)) + "/download")
        let (data,_,headers) = try await client.downloadWithHeaders(url,headers:["X-Verify-Code":normalized])
        let mime = headers.first(where:{ String(describing:$0.key).lowercased() == "content-type" }).map { String(describing:$0.value).lowercased() } ?? ""
        guard data.starts(with:[0x50,0x4b,0x03,0x04]) && (mime.contains("zip") || mime.contains("octet-stream")) else {
            if let envelope = try? JSONSerialization.jsonObject(with:data) as? RedwoodRecord, envelope["success"] as? Bool == false { _ = try unwrap(data) }
            throw APIError.invalidResponse
        }
        try data.write(to:destination,options:[.atomic])
    }
}

struct NginxDraft {
    var values: RedwoodRecord
    var servers: [RedwoodRecord]
    var locations: [RedwoodRecord]
    var users: [RedwoodRecord]
    let stream: Bool
    static var server: RedwoodRecord { ["address":"","weight":1,"maxFails":1,"failTimeout":10,"backup":false,"down":false] }
    static var location: RedwoodRecord { ["path":"","targetUrl":"","websocket":false,"hostHeader":""] }

    init(stream: Bool, row: RedwoodRecord) {
        self.stream = stream
        let balancer = row["loadBalance"] as? RedwoodRecord ?? [:]
        let auth = row["basicAuth"] as? RedwoodRecord ?? [:]
        let defaults: RedwoodRecord = stream
            ? ["name":"","protocol":"TCP","listenPort":10000,"method":"ROUND_ROBIN","connectTimeout":10,"proxyTimeout":600,"enabled":true]
            : ["domain":"","siteType":"PROXY","targetUrl":"","listenPort":80,"httpsPort":443,"websocket":true,"forceHttps":true,"enabled":true,"staticIndex":"index.html index.htm","redirectCode":301,"redirectKeepPath":true]
        values = defaults
        for key in Self.editableKeys {
            if let value = row[key], !(value is NSNull) { values[key] = value }
        }
        if !stream {
            values["balanceEnabled"] = balancer["enabled"] ?? false
            values["method"] = balancer["method"] ?? "ROUND_ROBIN"
            values["keepalive"] = balancer["keepalive"]
            values["authEnabled"] = auth["enabled"] ?? false
            values["realm"] = auth["realm"]
        }
        servers = (stream ? row["servers"] : balancer["servers"]) as? [RedwoodRecord] ?? (stream ? [Self.server] : [])
        locations = row["locations"] as? [RedwoodRecord] ?? []
        users = (auth["users"] as? [RedwoodRecord] ?? []).map { original in
            ["username":original.valueText("username"),"password":"","hasPassword":original["hasPassword"] as? Bool ?? false]
        }
    }

    static let editableKeys = ["name","protocol","listenPort","method","connectTimeout","proxyTimeout","enabled","remark","ipAllow","ipDeny","domain","siteType","aliases","targetUrl","staticRoot","staticIndex","spaFallback","redirectUrl","redirectCode","redirectKeepPath","websocket","hostHeader","httpsEnabled","certificateId","forceHttps","hsts","cfRealIp","httpsPort","maxBodySize","extraConfig"]
    static func strings(_ value: Any?) -> [String] {
        if let strings = value as? [String] { return strings }
        return (value as? String ?? "").components(separatedBy:CharacterSet(charactersIn:",\n")).map { $0.trimmingCharacters(in:.whitespacesAndNewlines) }.filter { !$0.isEmpty }
    }
    static func validDomain(_ name: String) -> Bool {
        guard name.count <= 253 else { return false }
        let domain = name.hasPrefix("*.") ? String(name.dropFirst(2)) : name
        let parts = domain.split(separator:".",omittingEmptySubsequences:false)
        return parts.count > 1 && parts.allSatisfy { $0.range(of:"^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?$",options:.regularExpression) != nil }
    }
    static func validURL(_ string: String) -> Bool {
        guard let url = URLComponents(string:string), ["http","https"].contains(url.scheme?.lowercased() ?? ""), let host = url.host, !host.isEmpty else { return false }
        return true
    }
    func payload() throws -> RedwoodRecord {
        func bad(_ key: String) -> APIError { APIError.serverMessage(resourceText("请检查","Check") + " · " + RedwoodCatalog.label(key)) }
        func integer(_ source: RedwoodRecord, _ key: String, min: Int = 0, max: Int = Int.max) throws -> Int {
            guard let n = Int(source.valueText(key)), (min...max).contains(n) else { throw bad(key) }
            return n
        }
        func nullable(_ key: String) -> Any {
            let text = values.valueText(key).trimmingCharacters(in:.whitespacesAndNewlines)
            return text.isEmpty ? NSNull() as Any : text
        }
        var result: RedwoodRecord = ["listenPort":try integer(values,"listenPort",min:1,max:65535),"enabled":values["enabled"] as? Bool == true,"remark":nullable("remark"),"ipAllow":Self.strings(values["ipAllow"]),"ipDeny":Self.strings(values["ipDeny"])]
        func upstreams() throws -> [RedwoodRecord] {
            try servers.map { row in
                let address = row.valueText("address").trimmingCharacters(in:.whitespacesAndNewlines)
                guard !address.isEmpty, let parsed = URLComponents(string:"tcp://" + address), parsed.host?.isEmpty == false, let port = parsed.port, (1...65535).contains(port), parsed.path.isEmpty else { throw bad("address") }
                return ["address":address, "weight":try integer(row,"weight",min:1),"maxFails":try integer(row,"maxFails"),"failTimeout":try integer(row,"failTimeout"),"backup":row["backup"] as? Bool == true,"down":row["down"] as? Bool == true]
            }
        }
        if stream {
            let name = values.valueText("name").trimmingCharacters(in:.whitespacesAndNewlines)
            guard !name.isEmpty, !servers.isEmpty else { throw bad(name.isEmpty ? "name" : "servers") }
            result.merge(["name":name,"protocol":values.valueText("protocol"),"method":values.valueText("method"),"servers":try upstreams(),"connectTimeout":try integer(values,"connectTimeout",min:1),"proxyTimeout":try integer(values,"proxyTimeout",min:1)]) { _,n in n }
            return result
        }
        let domain = values.valueText("domain").trimmingCharacters(in:.whitespacesAndNewlines).lowercased()
        let aliases = Self.strings(values["aliases"]).map { $0.lowercased() }
        guard Self.validDomain(domain), aliases.allSatisfy(Self.validDomain), Set(aliases + [domain]).count == aliases.count+1 else { throw bad("domain") }
        result["domain"] = domain
        result["aliases"] = aliases
        let type = values.valueText("siteType")
        let proxy = type == "PROXY"
        if proxy && !Self.validURL(values.valueText("targetUrl")) { throw bad("targetUrl") }
        if type == "REDIRECT" && !Self.validURL(values.valueText("redirectUrl")) { throw bad("redirectUrl") }
        result["siteType"] = type
        for key in ["websocket","spaFallback","redirectKeepPath","httpsEnabled","forceHttps","hsts","cfRealIp"] { result[key] = values[key] as? Bool == true }
        for key in ["maxBodySize","staticRoot","staticIndex","extraConfig"] { result[key] = nullable(key) }
        for key in ["targetUrl","hostHeader"] { result[key] = proxy ? nullable(key) : NSNull() }
        result["redirectUrl"] = type == "REDIRECT" ? nullable("redirectUrl") : NSNull()
        result["redirectCode"] = try integer(values,"redirectCode")
        result["httpsPort"] = try integer(values,"httpsPort",min:1,max:65535)
        result["proxyTimeout"] = values.valueText("proxyTimeout").isEmpty ? NSNull() as Any : try integer(values,"proxyTimeout",min:1)
        result["certificateId"] = values["httpsEnabled"] as? Bool == true ? try integer(values,"certificateId",min:1) as Any : NSNull()
        result["locations"] = proxy ? try locations.map { row -> RedwoodRecord in
            let path = row.valueText("path")
            guard path.hasPrefix("/"), path != "/", Self.validURL(row.valueText("targetUrl")) else { throw bad("locations") }
            return ["path":path,"targetUrl":row.valueText("targetUrl"),"websocket":row["websocket"] as? Bool == true,"hostHeader":row.valueText("hostHeader").isEmpty ? NSNull() as Any : row.valueText("hostHeader")]
        } : []
        if proxy {
            let enabled = values["balanceEnabled"] as? Bool == true
            guard !enabled || !servers.isEmpty else { throw bad("servers") }
            result["loadBalance"] = ["enabled":enabled,"method":values.valueText("method"),"servers":try upstreams(),"keepalive":values.valueText("keepalive").isEmpty ? NSNull() as Any : try integer(values,"keepalive")]
        } else { result["loadBalance"] = NSNull() }
        let auth = values["authEnabled"] as? Bool == true
        if auth && users.isEmpty { throw bad("users") }
        let authUsers: [RedwoodRecord] = try users.map { user in
            let name = user.valueText("username").trimmingCharacters(in:.whitespacesAndNewlines)
            let password = user.valueText("password")
            if auth && (name.isEmpty || (password.isEmpty && user["hasPassword"] as? Bool != true)) { throw bad("users") }
            return ["username":name,"password":password.isEmpty ? NSNull() as Any : password]
        }
        result["basicAuth"] = ["enabled":auth,"realm":nullable("realm"),"users":authUsers]
        return result
    }
}
