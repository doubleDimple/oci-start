import Foundation
import Darwin

enum SecurityProtectionStep: String, CaseIterable, Identifiable {
    case account, tenancy, vault, ipWhitelist
    var id: String { rawValue }
    var title: String {
        let language = LanguageManager.shared
        switch self {
        case .account: return language.text("管理员账号", "Administrator account")
        case .tenancy: return language.text("登录租户门禁", "Login tenancy gate")
        case .vault: return language.text("数据保险库", "Data vault")
        case .ipWhitelist: return language.text("IP 访问白名单", "IP allowlist")
        }
    }
    var symbol: String {
        switch self {
        case .account: return "person.crop.circle"
        case .tenancy: return "building.2"
        case .vault: return "lock"
        case .ipWhitelist: return "network"
        }
    }
    static func accountConfigured(_ username: String) -> Bool {
        let name = username.precomposedStringWithCompatibilityMapping.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let defaults = ["root", "admin", "administrator", "superadmin", "superuser", "system", "guest", "test", "user"]
        return !name.isEmpty && !defaults.contains(name) && name.range(of: #"^(root|admin)[0-9]+$"#, options: .regularExpression) == nil
    }
}

struct VaultStatus: Decodable {
    let enabled: Bool
    let sealed: Bool
    let transitioning: Bool
    let publicKey: String?
    let encryptedFiles: Int?
    let plaintextFiles: Int?
    let h2Encrypted: Bool?
}

enum VaultAction: String, CaseIterable, Identifiable {
    case enable, rotate = "rotate-password", disable, seal, pending = "encrypt-pending"
    var id: String { rawValue }
    var title: String {
        let language = LanguageManager.shared
        switch self {
        case .enable: return language.text("启用加密", "Enable encryption")
        case .rotate: return language.text("更换主密钥", "Rotate master key")
        case .disable: return language.text("关闭加密", "Disable encryption")
        case .seal: return language.text("立即上锁", "Seal vault")
        case .pending: return language.text("加密剩余文件", "Encrypt pending files")
        }
    }
    var needsCurrent: Bool { self == .rotate || self == .disable }
    var needsNew: Bool { self == .rotate || self == .enable }
}

struct AllowlistRule: Codable, Equatable {
    var id: String?
    var cidr: String
    var remark: String
    var createdAt: String?
    var payload: [String: String] {
        var fields = ["cidr": cidr, "remark": remark]
        fields["id"] = id
        fields["createdAt"] = createdAt
        return fields
    }
    static func valid(_ input: String, prefixes: Bool = true) -> Bool {
        let components = input.components(separatedBy: "/")
        guard components.count == 1 || (prefixes && components.count == 2) else { return false }
        let ip = components[0]
        guard !ip.contains("%"), !ip.contains("\0"), !ip.isEmpty else { return false }
        var ipv4 = in_addr(), ipv6 = in6_addr()
        let is4 = inet_pton(AF_INET, ip, &ipv4) == 1
        guard is4 || inet_pton(AF_INET6, ip, &ipv6) == 1 else { return false }
        guard components.count == 2 else { return true }
        let prefix = components[1]
        guard prefix.range(of: #"^[0-9]{1,3}$"#, options: .regularExpression) != nil,
              let bits = Int(prefix), (1...(is4 ? 32 : 128)).contains(bits) else { return false }
        return !(ip.lowercased().hasPrefix("::ffff:") && ip.contains(".") && bits <= 96)
    }
}

struct AllowlistStatus: Decodable {
    let enabled: Bool
    let effectiveEnabled: Bool
    let emergencyBypass: Bool
    let allowLoopback: Bool
    let entries: [AllowlistRule]
    let maxEntries: Int
    let currentClientIp: String
    let currentIpAllowed: Bool
}

struct ProtectionService {
    let baseURL: String
    private let client = APIClient.shared

    private struct Envelope<T: Decodable>: Decodable { let success: Bool; let data: T }
    private struct TenancyState: Decodable { let configured: Bool }
    private struct WhitelistSummary: Decodable { let effectiveEnabled: Bool }
    private struct Match: Decodable { let allowed: Bool }
    private struct VaultResult: Decodable { let success: Bool; let recoveryKey: String? }

    private func read(_ path: String) async throws -> Data {
        let url = try client.makeURL(baseURL, path: path)
        return try await client.getJSON(url)
    }
    private func write(_ path: String, _ fields: [String: Any]) async throws -> Data {
        let url = try client.makeURL(baseURL, path: path)
        return try await client.postJSON(url, body: fields)
    }
    private func unwrap<T: Decodable>(_ type: T.Type, _ data: Data) throws -> T {
        let result = try JSONDecoder().decode(Envelope<T>.self, from: data)
        guard result.success else { throw APIError.invalidResponse }
        return result.data
    }
    func loginGateConfigured() async throws -> Bool {
        try unwrap(TenancyState.self, await read("/api/system/settings/login-tenancy-status")).configured
    }
    func vaultStatus(detailed: Bool) async throws -> VaultStatus {
        try JSONDecoder().decode(VaultStatus.self, from: await read(detailed ? "/api/settings/vault/status" : "/api/vault/status"))
    }
    func effectiveAllowlist() async throws -> Bool {
        try unwrap(WhitelistSummary.self, await read("/api/settings/ip-whitelist/summary")).effectiveEnabled
    }
    func allowlist() async throws -> AllowlistStatus {
        try unwrap(AllowlistStatus.self, await read("/api/settings/ip-whitelist/status"))
    }
    func saveAllowlist(enabled: Bool, loopback: Bool, rules: [AllowlistRule]) async throws -> AllowlistStatus {
        try unwrap(AllowlistStatus.self, await write("/api/settings/ip-whitelist/save", ["enabled": enabled, "allowLoopback": loopback, "entries": rules.map(\.payload)]))
    }
    func matches(ip: String, loopback: Bool, rules: [AllowlistRule]) async throws -> Bool {
        try unwrap(Match.self, await write("/api/settings/ip-whitelist/test", ["ip": ip, "allowLoopback": loopback, "entries": rules.map(\.payload)])).allowed
    }
    static func vaultPayload(_ action: VaultAction, publicKey: String?, current: String, new: String) throws -> [String: Any] {
        var body: [String: Any] = [:]
        func encrypt(_ value: String) throws -> String {
            guard let key = publicKey, !key.isEmpty, let encrypted = RSAHelper.encrypt(plainText: value, publicKeyBase64: key) else {
                throw APIError.serverMessage(LanguageManager.shared.text("请刷新保险库以重新获取加密公钥。", "Refresh vault settings to obtain the encryption key."))
            }
            return encrypted
        }
        if action.needsCurrent { body["encryptedCurrentSecret"] = try encrypt(current) }
        if action.needsNew { body[action == .enable ? "encryptedMasterPassword" : "encryptedNewMasterPassword"] = try encrypt(new) }
        return body
    }
    func changeVault(_ action: VaultAction, publicKey: String?, current: String, new: String) async throws -> String? {
        let body = try Self.vaultPayload(action, publicKey: publicKey, current: current, new: new)
        let data = try await write("/api/settings/vault/" + action.rawValue, body)
        let result = try JSONDecoder().decode(VaultResult.self, from: data)
        guard result.success, !action.needsNew || !(result.recoveryKey ?? "").isEmpty else { throw APIError.invalidResponse }
        return result.recoveryKey
    }
}
