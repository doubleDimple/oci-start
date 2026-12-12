import Foundation
import Combine
import AppKit

/// Local embedded backend vs already-deployed remote server.
enum DeploymentMode: String, CaseIterable {
    case local
    case remote

    var isRemote: Bool { self == .remote }
}

/// Authentication + shell chrome state (no business list caches).
/// Not marked @MainActor on the type: AppDelegate must touch `.shared` on the main
/// thread only. Methods that update @Published should run on main.
final class AppSession: ObservableObject {
    static let shared = AppSession()

    static let localDefaultURL = "http://localhost:9856"

    @Published private(set) var isLoggedIn = false
    private(set) var authenticationGeneration: UInt64 = 0
    private var sessionChecks = Set<AnyCancellable>()
    private var checkingSession = false
    @Published var lastError: String?
    @Published private(set) var isBusy = false
    @Published private(set) var username: String = ""
    @Published private(set) var siteName: String = "OCI-START"
    /// 1 = Oracle, 2 = GCP (align web header provider switch)
    @Published private(set) var cloudProvider: Int = 1
    /// Remembered on disk; login UI can switch smoothly without re-asking each launch.
    @Published private(set) var deploymentMode: DeploymentMode = .local

    private let auth = AuthService()
    private let defaultsKey = "serverURL"
    private let remoteURLKey = "remoteServerURL"
    private let deploymentModeKey = "deploymentMode"
    /// True only after the user has explicitly tapped a deployment option at least once.
    private let deploymentChosenKey = "deploymentModeChosen"
    private let userKey = "lastUsername"
    private let rememberedLoginKey = "rememberedLogin"
    private let cloudKey = "cloudProvider"

    /// First install / never tapped → false. After user picks once → true (auto-apply next launch).
    var hasChosenDeploymentMode: Bool {
        UserDefaults.standard.bool(forKey: deploymentChosenKey)
    }

    var serverURL: String {
        get {
            let raw = UserDefaults.standard.string(forKey: defaultsKey) ?? Self.localDefaultURL
            return Self.normalize(raw)
        }
        set {
            let normalized = Self.normalize(newValue)
            let previous = self.serverURL
            if previous != normalized {
                authenticationGeneration &+= 1
                UserDefaults.standard.removeObject(forKey: rememberedLoginKey)
                APIClient.shared.clearCookies(for: previous)
                if isLoggedIn {
                    sessionChecks.removeAll()
                    isLoggedIn = false
                }
            }
            UserDefaults.standard.set(normalized, forKey: defaultsKey)
            if !Self.isLocalServerURL(normalized) {
                UserDefaults.standard.set(normalized, forKey: remoteURLKey)
            }
            objectWillChange.send()
        }
    }

    /// Last non-local URL so switching Local → Remote restores the address.
    var lastRemoteServerURL: String {
        get {
            let raw = UserDefaults.standard.string(forKey: remoteURLKey) ?? ""
            let n = Self.normalize(raw.isEmpty ? "https://" : raw)
            return Self.isLocalServerURL(n) ? "https://" : n
        }
        set {
            let n = Self.normalize(newValue)
            guard !Self.isLocalServerURL(n) else { return }
            UserDefaults.standard.set(n, forKey: remoteURLKey)
        }
    }

    var isRemoteDeployment: Bool { deploymentMode.isRemote }

    var cloudProviderName: String {
        switch cloudProvider {
        case 2: return "Google Cloud"
        case 3: return "Azure"
        case 4: return "AWS"
        default: return "Oracle Cloud"
        }
    }

    var cloudLandingPage: NavID {
        switch cloudProvider {
        case 2: return .gcpAccounts
        case 3: return .azureVms
        case 4: return .awsEc2
        default: return .tenants
        }
    }

    private init() {
        username = UserDefaults.standard.string(forKey: userKey) ?? ""
        let stored = UserDefaults.standard.integer(forKey: cloudKey)
        cloudProvider = stored == 0 ? 1 : stored
        deploymentMode = Self.loadDeploymentMode()
        // Keep active URL consistent with remembered mode.
        if deploymentMode == .local, !Self.isLocalServerURL(serverURL) {
            lastRemoteServerURL = serverURL
            UserDefaults.standard.set(Self.localDefaultURL, forKey: defaultsKey)
        } else if deploymentMode == .remote, Self.isLocalServerURL(serverURL) {
            let remote = UserDefaults.standard.string(forKey: remoteURLKey) ?? ""
            if !remote.isEmpty, !Self.isLocalServerURL(remote) {
                UserDefaults.standard.set(Self.normalize(remote), forKey: defaultsKey)
            }
        }
    }

    private static func loadDeploymentMode() -> DeploymentMode {
        if let raw = UserDefaults.standard.string(forKey: "deploymentMode"),
           let mode = DeploymentMode(rawValue: raw) {
            return mode
        }
        // Migrate: infer from previously saved server URL.
        let url = UserDefaults.standard.string(forKey: "serverURL") ?? localDefaultURL
        let mode: DeploymentMode = isLocalServerURL(url) ? .local : .remote
        UserDefaults.standard.set(mode.rawValue, forKey: "deploymentMode")
        if mode == .remote, !isLocalServerURL(url) {
            UserDefaults.standard.set(normalize(url), forKey: "remoteServerURL")
        }
        return mode
    }

    /// Switch deployment mode and align `serverURL`. Does not start/stop Java — caller owns backend lifecycle.
    /// - Parameter userChosen: when true (default), marks that the user has picked a mode (persist for next launch).
    @MainActor
    func setDeploymentMode(_ mode: DeploymentMode, userChosen: Bool = true) {
        if userChosen {
            UserDefaults.standard.set(true, forKey: deploymentChosenKey)
        }
        guard mode != deploymentMode else {
            // Still normalize URL for current mode.
            alignServerURL(for: mode)
            return
        }
        if deploymentMode == .remote, mode == .local {
            if !Self.isLocalServerURL(serverURL) {
                lastRemoteServerURL = serverURL
            }
        }
        deploymentMode = mode
        UserDefaults.standard.set(mode.rawValue, forKey: deploymentModeKey)
        alignServerURL(for: mode)
    }

    @MainActor
    private func alignServerURL(for mode: DeploymentMode) {
        switch mode {
        case .local:
            if !Self.isLocalServerURL(serverURL) {
                lastRemoteServerURL = serverURL
            }
            serverURL = Self.localDefaultURL
        case .remote:
            if Self.isLocalServerURL(serverURL) {
                serverURL = lastRemoteServerURL
            }
        }
        objectWillChange.send()
    }

    @MainActor
    func restoreRememberedLogin() async -> Bool {
        let base = serverURL
        let generation = authenticationGeneration
        guard !isLoggedIn, !isBusy,
              let remembered = UserDefaults.standard.dictionary(forKey: rememberedLoginKey),
              remembered["server"] as? String == base,
              let expectedUser = remembered["username"] as? String else { return false }
        do {
            let user = try await APIClient.shared.authenticatedUsername(baseURL: base)
            guard generation == authenticationGeneration, base == serverURL else { return false }
            guard user == expectedUser else {
                forceLogout()
                return false
            }
            completeLogin(username: user)
            return true
        } catch APIError.unauthorized {
            if generation == authenticationGeneration, base == serverURL { forceLogout() }
        } catch {
            // A temporarily unavailable server cannot confirm or revoke the saved session.
        }
        return false
    }

    @MainActor
    private func completeLogin(username: String) {
        self.username = username
        UserDefaults.standard.set(username, forKey: userKey)
        authenticationGeneration &+= 1
        isLoggedIn = true
        startSessionMonitoring()
    }

    @MainActor
    func login(
        username: String,
        password: String,
        verificationCode: String? = nil,
        mfaCode: String? = nil,
        rememberMe: Bool
    ) async throws {
        let base = serverURL
        authenticationGeneration &+= 1
        let generation = authenticationGeneration
        UserDefaults.standard.removeObject(forKey: rememberedLoginKey)
        isBusy = true
        lastError = nil
        defer { isBusy = false }
        do {
            try await auth.login(
                baseURL: base,
                username: username,
                password: password,
                verificationCode: verificationCode,
                mfaCode: mfaCode,
                rememberMe: rememberMe
            )
            guard generation == authenticationGeneration, base == serverURL else { throw CancellationError() }
            if rememberMe {
                UserDefaults.standard.set(["server": base, "username": username], forKey: rememberedLoginKey)
            }
            completeLogin(username: username)
        } catch {
            lastError = error.localizedDescription
            throw error
        }
    }

    @MainActor
    func registerFirstUser(username: String, password: String) async throws {
        isBusy = true
        lastError = nil
        defer { isBusy = false }
        let base = serverURL
        let generation = authenticationGeneration
        try await auth.registerFirstUser(baseURL: base, username: username, password: password)
        guard base == serverURL, generation == authenticationGeneration else { throw CancellationError() }
        // After first register, login immediately
        try await login(username: username, password: password, rememberMe: false)
    }

    func sendLoginCode(username: String) async throws {
        try await auth.sendVerificationCode(baseURL: serverURL, username: username)
    }

    func fetchLoginPageMeta() async throws -> APIClient.LoginPageMeta {
        try await auth.loginPageMeta(baseURL: serverURL)
    }

    @MainActor
    func logout() async {
        guard !isLoggedIn || NavigationState.shared.canLeaveCurrentPage() else { return }
        isBusy = true
        defer { isBusy = false }
        // Close main shell first, then hit logout API / clear cookies.
        let base = serverURL
        UserDefaults.standard.removeObject(forKey: rememberedLoginKey)
        authenticationGeneration &+= 1
        sessionChecks.removeAll()
        isLoggedIn = false
        await auth.logout(baseURL: base)
    }

    @MainActor
    func forceLogout() {
        UserDefaults.standard.removeObject(forKey: rememberedLoginKey)
        authenticationGeneration &+= 1
        sessionChecks.removeAll()
        isLoggedIn = false
        APIClient.shared.clearCookies(for: serverURL)
    }

    @MainActor
    func expireSession(generation: UInt64, baseURL: String) {
        guard isLoggedIn, authenticationGeneration == generation, serverURL == baseURL else { return }
        lastError = "登录已过期，请重新登录"
        forceLogout()
    }

    @MainActor
    private func startSessionMonitoring() {
        sessionChecks.removeAll()
        Timer.publish(every: 30, on: .main, in: .common).autoconnect()
            .sink { [weak self] _ in
                guard NSApp.isActive else { return }
                guard let session = self else { return }
                Task { @MainActor in await session.checkSession() }
            }.store(in: &sessionChecks)
        NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)
            .sink { [weak self] _ in
                guard let session = self else { return }
                Task { @MainActor in await session.checkSession() }
            }
            .store(in: &sessionChecks)
    }

    /// A network failure is not proof of expiration. APIClient handles confirmed 401s.
    @MainActor
    func checkSession() async {
        guard isLoggedIn, !checkingSession else { return }
        checkingSession = true
        defer { checkingSession = false }
        guard let url = try? APIClient.shared.makeURL(serverURL, path: "/api/userInfo") else { return }
        _ = try? await APIClient.shared.getJSON(url, headers: ["Cache-Control": "no-cache, no-store"])
    }

    /// Local embedded backend (localhost) vs remote deployment.
    static func isLocalServerURL(_ raw: String) -> Bool {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.isEmpty { return true }
        if !s.hasPrefix("http://") && !s.hasPrefix("https://") {
            s = "http://\(s)"
        }
        guard let host = URL(string: s)?.host?.lowercased() else { return true }
        return host == "localhost"
            || host == "127.0.0.1"
            || host == "0.0.0.0"
            || host == "::1"
            || host == "[::1]"
    }

    @MainActor
    func setCloudProvider(_ type: Int) {
        guard (1...4).contains(type), type != cloudProvider, NavigationState.shared.canLeaveCurrentPage() else { return }
        cloudProvider = type
        UserDefaults.standard.set(type, forKey: cloudKey)
        MenuBuilder.rebuildNavigationMenu()
        // Web header: if current page not available for this cloud, go to default landing
        NavigationState.shared.resetProvider(to: cloudLandingPage)
    }

    /// Update username from `/api/userInfo` without re-login.
    func applyRemoteUsername(_ name: String) {
        guard !name.isEmpty else { return }
        let apply = { [weak self] in
            self?.username = name
            UserDefaults.standard.set(name, forKey: self?.userKey ?? "lastUsername")
        }
        if Thread.isMainThread { apply() } else { DispatchQueue.main.async(execute: apply) }
    }

    /// Update site logo name (安全管理页保存 Logo 后刷新顶栏).
    func applySiteName(_ name: String) {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        if Thread.isMainThread {
            siteName = trimmed
        } else {
            DispatchQueue.main.async { [weak self] in
                self?.siteName = trimmed
            }
        }
    }

    func fetchLoginFactors() async -> APIClient.LoginFactorConfig {
        await auth.loginFactorConfig(baseURL: serverURL)
    }

    static func normalize(_ raw: String) -> String {
        var s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if s.isEmpty { return "http://localhost:9856" }
        // Keep an empty remote address editable; never turn the scheme into a hostname.
        if ["https:", "https:/", "https://"].contains(s.lowercased()) { return "https://" }
        if ["http:", "http:/", "http://"].contains(s.lowercased()) { return "http://" }
        if !s.hasPrefix("http://") && !s.hasPrefix("https://") {
            s = "http://\(s)"
        }
        while s.hasSuffix("/") && !s.hasSuffix("://") { s.removeLast() }
        // 用户常从浏览器地址栏粘贴带路径的 URL（/login、/index、/tenants…），
        // 若保留 path，后续 makeURL 会拼成 /tenants/boot/... 导致整站 404 Not Found。
        if var comps = URLComponents(string: s), comps.host != nil {
            let path = comps.path.trimmingCharacters(in: CharacterSet(charactersIn: "/"))
            if !path.isEmpty {
                comps.path = ""
                comps.query = nil
                comps.fragment = nil
                if let rebuilt = comps.string {
                    s = rebuilt
                    while s.hasSuffix("/") { s.removeLast() }
                }
            }
        }
        return s
    }
}
