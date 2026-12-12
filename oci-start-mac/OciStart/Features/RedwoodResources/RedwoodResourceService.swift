import Foundation

struct RedwoodResourceService {
    let baseURL: String
    private var client: APIClient { APIClient.shared }
    var invalid: Error { APIError.serverMessage(resourceText("服务器返回了无法识别的数据。", "The server returned an unexpected response.")) }

    func unwrap(_ data: Data) throws -> Any {
        let value = try JSONSerialization.jsonObject(with: data, options: .fragmentsAllowed)
        guard let object = value as? RedwoodRecord else { return value }
        if object["success"] as? Bool == false || object["status"] as? String == "error" {
            let message = object.firstText("message","error","msg")
            throw APIError.serverMessage(message.isEmpty ? resourceText("请求失败", "The request failed.") : message)
        }
        return object["data"] ?? object
    }

    func read(_ path: String, _ query: [String: String] = [:]) async throws -> Any {
        let url = try client.makeURL(baseURL, path: path, query: query.filter { !$0.value.isEmpty })
        return try unwrap(try await client.getJSON(url, longTimeout: true))
    }

    func write(_ path: String, _ body: RedwoodRecord) async throws -> Any {
        let url = try client.makeURL(baseURL, path: path)
        return try unwrap(try await client.postJSON(url, body: body, longTimeout: true))
    }

    func accounts() async throws -> [TenantRegionOption] {
        let url = try client.makeURL(baseURL, path: "/tenants/listParentTenants")
        return try JSONDecoder().decode([TenantRegionOption].self, from: try await client.getJSON(url))
    }

    func regions(_ account: String) async throws -> [TenantRegionOption] {
        let url = try client.makeURL(baseURL, path: "/tenants/listRegions", query: ["parentId": account])
        return try JSONDecoder().decode([TenantRegionOption].self, from: try await client.getJSON(url))
    }

    func context(_ id: String) async throws -> RedwoodRecord {
        let value = try await read("/tenants/regionList/json", ["tenantId": id])
        guard let rows = value as? [RedwoodRecord], let row = rows.first(where: { $0.localResourceID == id }) else { throw invalid }
        return row
    }

    func instanceRows(tenant: String, match: String? = nil) async throws -> [RedwoodRecord] {
        var page = 0
        var rows: [RedwoodRecord] = []
        repeat {
            let value = try await read("/oci/list/json", ["tenantId": tenant, "page": String(page), "size": "50"])
            guard let response = value as? RedwoodRecord, let list = response["content"] as? [RedwoodRecord],
                  let count = response["totalPages"] as? Int, response["currentPage"] as? Int == page else { throw invalid }
            if let match = match, !match.isEmpty {
                if let hit = list.first(where: { $0.localResourceID == match || $0.valueText("instanceId") == match }) { return [hit] }
            } else { rows.append(contentsOf: list) }
            page += 1
            if page >= count || list.isEmpty { break }
        } while !Task.isCancelled
        try Task.checkCancellation()
        return rows
    }

    func overview(page: RedwoodResourcePage, tenant: String, instance: String? = nil) async throws -> RedwoodRecord {
        switch page {
        case .invoices, .credits: try await requirePermission("COST_READ",tenant:tenant)
        case .network, .blockStorage, .announcements: try await requirePermission("BASIC_READ",tenant:tenant)
        default: break
        }
        switch page {
        case .instance:
            return ["instances": try await instanceRows(tenant: tenant, match: instance)]
        case .tenant:
            var row = try await context(tenant)
            let name = row.valueText("tenancyName")
            if !name.isEmpty, let list = try? await read("/tenants/list/json", ["keyword":name, "cloudType":"1", "page":"0", "size":"10"]) as? RedwoodRecord,
               let match = (list["content"] as? [RedwoodRecord])?.first(where: { $0.localResourceID == tenant }) {
                for key in ["accountCost","activeDays","emailAddress","accountTypeName"] where match[key] != nil { row[key] = match[key] }
            }
            var result: RedwoodRecord = ["tenants":[row]]
            let parent = row.firstText("parenIdStr","parenId")
            do {
                result["regions"] = try await read("/tenants/listRegions", ["parentId": parent.isEmpty || parent == "0" ? tenant : parent])
            } catch { result["regionsWarning"] = error.localizedDescription }
            do { result["instances"] = try await instanceRows(tenant: tenant) }
            catch { result["instancesWarning"] = error.localizedDescription }
            return result
        default:
            let endpoint: String
            switch page {
            case .invoices: endpoint = "/invoices"
            case .credits: endpoint = "/credits"
            case .announcements: endpoint = "/list"
            default: endpoint = "/overview"
            }
            let value = try await read(page.base + endpoint, ["tenantId":tenant])
            guard let record = value as? RedwoodRecord, record[page.groups[0]] is [RedwoodRecord] else { throw invalid }
            return record
        }
    }

    func detail(page: RedwoodResourcePage, group: String, row: RedwoodRecord, tenant: String) async throws -> RedwoodRecord {
        if (page == .instance || page == .tenant) && ["agentConfig","commandHistory","executions","limits","requests"].contains(group) {
            let local = row.valueText("localInstance")
            var args = ["tenantId":tenant]
            let path: String
            switch group {
            case "limits": path = "/api/oci/limits-increase/overview"
            case "requests":
                path = "/api/oci/limits-increase/detail"
                args["requestId"] = row.localResourceID
            default:
                guard let id = Int64(local), id > 0 else { throw invalid }
                args = ["instanceId":local]
                if group == "agentConfig" { path = "/api/oci/instances/" + local + "/agent-config"; args = [:] }
                else if group == "executions" { path = "/api/oci/run-command/execution"; args["commandId"] = row.valueText("commandId") }
                else { path = "/api/oci/run-command/executions"; args["limit"] = "20" }
            }
            guard var value = try await read(path,args) as? RedwoodRecord else { throw invalid }
            if !local.isEmpty {
                value["localInstance"] = local
                for key in ["executions","plugins"] {
                    if let items = value[key] as? [RedwoodRecord] { value[key] = items.map { $0.merging(["localInstance":local]) { _,n in n } } }
                }
            }
            return row.merging(value) { _,n in n }
        }
        var query = ["tenantId":tenant]
        let path: String
        var wrap: String?
        switch (page, group) {
        case (.network, "vcns"):
            path = "/vcn-detail"
            query["vcnId"] = row.localResourceID
            query["compartmentId"] = row.valueText("compartmentId")
        case (.registry, "repositories"):
            path = "/images"
            query["repositoryId"] = row.localResourceID
            query["namespace"] = row.valueText("namespace")
        case (.registry, "images"):
            path = "/image/detail"
            query["imageId"] = row.localResourceID
        case (.nlb, "nlbs"):
            path = "/detail"
            query["nlbId"] = row.localResourceID
        case (.monitoring, "alarms"):
            path = "/alarm/history"
            query["alarmId"] = row.localResourceID
        case (.announcements, "announcements"):
            path = "/detail"
            query["announcementId"] = row.localResourceID
        case (.invoices, "invoices"):
            let id = row.valueText("internalInvoiceId")
            guard !id.isEmpty else { return row }
            path = "/invoice-lines"
            query["internalInvoiceId"] = id
            wrap = "lines"
        default: return row
        }
        let data = try await read(page.base + path, query)
        if let key = wrap {
            guard let rows = data as? [RedwoodRecord] else { throw invalid }
            return row.merging([key:rows]) { _, new in new }
        }
        guard var detail = data as? RedwoodRecord else { throw invalid }
        if page == .registry && group == "repositories" { detail["images"] = detail["items"] }
        if page == .network, let vcn = detail["vcn"] as? RedwoodRecord { detail.merge(vcn) { first, _ in first } }
        return row.merging(detail) { _, new in new }
    }

    func limitQuestions(_ input: RedwoodRecord) async throws -> [RedwoodRecord] {
        guard let response = try await read("/api/oci/limits-increase/questions",["tenantId":input.valueText("tenantId"),"serviceName":input.valueText("serviceName"),"limitName":input.valueText("limitName")]) as? RedwoodRecord,
              let questions = response["questions"] as? [RedwoodRecord], questions.allSatisfy({ !$0.localResourceID.isEmpty }) else { throw invalid }
        return questions
    }

    func pdf(tenant: String, invoice: String) async throws -> Data {
        let url = try client.makeURL(baseURL, path: "/cost/billing/invoice-pdf", query: ["tenantId":tenant,"internalInvoiceId":invoice])
        let (data, _) = try await client.download(url)
        guard data.starts(with: Array("%PDF-".utf8)) else { throw invalid }
        return data
    }
}

func redwoodGrants(_ context: RedwoodRecord?, _ permission: String) -> Bool {
    guard let subject = context else { return false }
    return ManagedTenantAccess.allows(permission,context:subject)
}
