import Foundation

enum ManagedTenantAccess {
    // Accounts imported before managed grants were introduced retain their original access.
    static func allows(_ permission: String, context: RedwoodRecord) -> Bool {
        guard context["nonOci"] as? Bool != true else { return false }
        guard let mode = context["permissionMode"], !(mode is NSNull) else { return true }
        if mode as? String == "" { return true }
        guard mode as? String == "managed-v1",
              let raw = context["permissionsJson"] as? String,
              let grants = try? JSONDecoder().decode([String].self, from: Data(raw.utf8))
        else { return false }
        return grants.contains("BASIC_READ") && grants.contains(permission)
    }
}

extension RedwoodResourceService {
    func requirePermission(_ permission: String, tenant: String) async throws {
        guard !tenant.isEmpty, ManagedTenantAccess.allows(permission, context: try await context(tenant)) else {
            throw APIError.serverMessage(resourceText("此账户未授权访问此页面。", "This account does not have permission to access this page."))
        }
    }
}
