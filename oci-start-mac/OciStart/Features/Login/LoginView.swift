import SwiftUI
import AppKit

/// Native presentation of the Vue login layout; authentication stays in AppSession.
struct LoginView: View {
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var backend: BackendController
    @EnvironmentObject private var appearance: AppearanceController

    @StateObject private var model = LoginFormModel()
    @State private var countdownTask: Task<Void, Never>?
    // 忘记密码已停用。
    // @State private var resetCountdownTask: Task<Void, Never>?
    @State private var metaGeneration = 0

    private var dark: Bool { appearance.isShellDark }

    var body: some View {
        LoginRightPanel(
            model: model,
            dark: dark,
            backend: backend,
            onLogin: { Task { await doLogin() } },
            onRegister: { Task { await doRegister() } },
            onSendCode: { Task { await doSendCode() } },
            onOAuth: { provider in Task { await doOAuth(provider) } },
            onTenancy: { reset in Task { await changeTenancy(reset: reset) } },
            onVerifySecurityQuestion: { Task { await submitSecurityQuestion() } },
            onServerCommit: { applyServerAndLoadMeta() },
            onDeploymentMode: { mode in Task { await switchDeploymentMode(mode) } },
            onLocale: { LanguageManager.shared.setLocale($0) }
        )
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
        .disabled(session.isBusy)
        // .animation(.easeOut(duration: 0.18), value: model.showForgotPassword)
        .onAppear {
            model.deploymentMode = session.deploymentMode
            model.serverURL = session.serverURL
            model.hasPersistedChoice = session.hasChosenDeploymentMode
            if !session.username.isEmpty { model.username = session.username }
            if let raw = UserDefaults.standard.string(forKey: "appLocale"),
               let loc = AppLocale(rawValue: raw) {
                model.locale = loc == .enUS ? .enUS : .zhCN
            }
            // First install: wait for explicit pick.
            // Already chosen before: restore last mode and start/connect automatically.
            if session.hasChosenDeploymentMode {
                Task { await applyRememberedDeployment() }
            } else {
                model.modeActivated = false
            }
        }
        .onReceive(backend.$state) { state in
            if case .ready = state, model.modeActivated, model.deploymentMode == .local {
                Task { await loadMeta(force: false) }
            }
        }
        .onDisappear {
            metaGeneration += 1
            countdownTask?.cancel()
            // resetCountdownTask?.cancel()
        }
    }

    // MARK: - Meta

    @MainActor
    private func loadMeta(force: Bool) async {
        guard model.modeActivated else { return }

        let mode = model.deploymentMode
        session.serverURL = model.serverURL
        let target = session.serverURL

        if mode == .local, !backend.isReadyForLogin {
            return
        }
        // Remote with empty/placeholder host — wait for user to Connect.
        if mode == .remote {
            let host = URL(string: target)?.host ?? ""
            if host.isEmpty { return }
        }

        let skip = !force && model.metaLoadedURL == target && !model.isLoadingMeta
        if skip { return }
        metaGeneration += 1
        let generation = metaGeneration
        if model.metaLoadedURL != target {
            model.clearTenancy()
            model.metaLoadedURL = nil
            model.tab = .login
        }

        await MainActor.run {
            withAnimation(.easeInOut(duration: 0.2)) {
                model.isLoadingMeta = true
                model.metaError = nil
                model.infoText = nil
                model.errorText = nil
            }
        }

        do {
            if await session.restoreRememberedLogin() { return }
            guard !session.isLoggedIn, generation == metaGeneration, session.serverURL == target else { return }
            let meta = try await APIClient.shared.fetchLoginPageMeta(baseURL: target)
            let factors: APIClient.LoginFactorConfig
            if let current = meta.factors {
                factors = current
            } else {
                factors = await APIClient.shared.fetchLoginFactorConfig(baseURL: target)
            }
            await MainActor.run {
                guard generation == metaGeneration, model.deploymentMode == mode,
                      AppSession.normalize(model.serverURL) == target, model.modeActivated else { return }
                withAnimation(.easeInOut(duration: 0.28)) {
                    model.allowRegister = meta.allowRegister
                    if !meta.allowRegister { model.tab = .login }
                    model.tenancyGateEnabled = meta.tenancyGateEnabled
                    model.tenancyVerified = meta.tenancyVerified
                    model.verifiedTenancyName = meta.verifiedTenancyName
                    model.loginBlocked = meta.loginBlocked
                    model.loginBlockedMessage = meta.loginBlockedMessage
                    model.securityQuestionRequired = meta.securityQuestionRequired
                    model.securityQuestion = meta.securityQuestion
                    model.securityQuestionRemainingAttempts = meta.securityQuestionRemainingAttempts
                    model.turnstileEnabled = meta.turnstileEnabled
                    model.githubEnabled = meta.githubEnabled
                    model.googleEnabled = meta.googleEnabled
                    model.messageEnabled = factors.messageEnabled
                    model.mfaEnabled = factors.mfaEnabled
                    if factors.messageEnabled && !factors.mfaEnabled {
                        model.verifyMethod = .message
                    } else if factors.mfaEnabled && !factors.messageEnabled {
                        model.verifyMethod = .mfa
                    }
                    model.metaLoadedURL = target
                    model.isLoadingMeta = false
                    if model.isRemoteServer {
                        model.infoText = model.locale == .enUS ? "Remote server connected" : "已连接远程服务器"
                    }
                }
            }
        } catch {
            await MainActor.run {
                guard generation == metaGeneration, model.deploymentMode == mode,
                      AppSession.normalize(model.serverURL) == target, model.modeActivated else { return }
                withAnimation(.easeInOut(duration: 0.22)) {
                    model.isLoadingMeta = false
                    model.metaLoadedURL = nil
                    model.clearTenancy()
                    model.metaError = error.localizedDescription
                    model.allowRegister = false
                    model.githubEnabled = false
                    model.googleEnabled = false
                    model.messageEnabled = false
                    model.mfaEnabled = false
                    if model.isRemoteServer {
                        model.errorText = (model.locale == .enUS ? "Cannot reach server: " : "无法连接远程服务器：")
                            + error.localizedDescription
                    }
                }
            }
        }
    }

    /// Restore last user-chosen mode (skip pick screen).
    @MainActor
    private func applyRememberedDeployment() async {
        let mode = session.deploymentMode
        metaGeneration += 1
        withAnimation(.easeInOut(duration: 0.22)) {
            model.deploymentMode = mode
            model.modeActivated = true
            model.hasPersistedChoice = true
            model.errorText = nil
            model.infoText = nil
            model.metaError = nil
            model.metaLoadedURL = nil
            model.clearTenancy()
            model.isLoadingMeta = false
        }
        // Align URL only; do not re-write "chosen" flag.
        session.setDeploymentMode(mode, userChosen: false)
        model.serverURL = session.serverURL

        if mode == .remote {
            // No local Java; load meta if remote URL already known.
            await loadMeta(force: false)
        } else {
            await backend.start()
            guard model.deploymentMode == mode else { return }
            await loadMeta(force: true)
        }
    }

    /// User taps a mode — persist choice and start local Java or enable remote form.
    @MainActor
    private func switchDeploymentMode(_ mode: DeploymentMode) async {
        // Ignore only if already active same mode (re-tap after restore / pick).
        if model.modeActivated, model.deploymentMode == mode { return }
        metaGeneration += 1

        withAnimation(.easeInOut(duration: 0.22)) {
            model.deploymentMode = mode
            model.modeActivated = true
            model.hasPersistedChoice = true
            model.errorText = nil
            model.infoText = nil
            model.metaError = nil
            model.metaLoadedURL = nil
            model.clearTenancy()
            model.allowRegister = false
            model.githubEnabled = false
            model.googleEnabled = false
            model.messageEnabled = false
            model.mfaEnabled = false
            model.isLoadingMeta = false
        }

        session.setDeploymentMode(mode, userChosen: true)
        model.serverURL = session.serverURL

        if mode == .remote {
            // Free local Java if previously started this session.
            await Task.detached(priority: .userInitiated) {
                BackendController.shared.stop()
            }.value
            guard model.deploymentMode == mode else { return }
            // User connects via「连接」when URL ready; auto-try if host already filled.
            await loadMeta(force: false)
        } else {
            await backend.start()
            guard model.deploymentMode == mode else { return }
            await loadMeta(force: true)
        }
    }

    func applyServerAndLoadMeta() {
        metaGeneration += 1
        let raw = model.serverURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return }
        let normalized = AppSession.normalize(raw)
        guard let host = URL(string: normalized)?.host, !host.isEmpty else {
            model.isLoadingMeta = false
            model.errorText = model.locale == .enUS ? "Enter a remote server URL first" : "请先填写完整的服务器地址"
            return
        }

        // Remote form but user pasted localhost → flip to local smoothly.
        if model.deploymentMode == .remote, AppSession.isLocalServerURL(raw) {
            model.serverURL = AppSession.localDefaultURL
            Task { await switchDeploymentMode(.local) }
            return
        }

        model.serverURL = raw
        session.serverURL = raw
        if model.deploymentMode == .remote {
            session.lastRemoteServerURL = raw
        }
        withAnimation(.easeInOut(duration: 0.2)) {
            model.errorText = nil
            model.infoText = nil
        }
        Task { await loadMeta(force: true) }
    }

    // MARK: - Login / Register

    @MainActor
    private func changeTenancy(reset: Bool) async {
        guard model.hasCurrentConfiguration, !model.changingTenancy, !model.isSubmitting,
              !model.loginBlocked, model.tenancyGateEnabled, !model.allowRegister,
              reset == model.tenancyVerified, let target = model.metaLoadedURL else { return }
        let name = model.tenancyName.trimmingCharacters(in: .whitespacesAndNewlines)
        if !reset && (name.isEmpty || name.count > 32) {
            model.errorText = model.locale == .enUS ? "Enter a cloud account name of 1–32 characters." : "请输入 1–32 个字符的云账户名称。"
            return
        }
        let generation = metaGeneration
        model.errorText = nil
        model.infoText = nil
        model.changingTenancy = true
        do {
            if reset {
                try await APIClient.shared.resetLoginTenancy(baseURL: target)
            } else {
                try await APIClient.shared.verifyLoginTenancy(baseURL: target, name: name)
            }
            guard generation == metaGeneration, AppSession.normalize(model.serverURL) == target else { return }
            if reset {
                model.password = ""
                model.verificationCode = ""
                model.mfaCode = ""
                model.tenancyName = model.verifiedTenancyName
                model.tenancyVerified = false
            }
            model.changingTenancy = false
            await loadMeta(force: true)
        } catch {
            guard generation == metaGeneration, AppSession.normalize(model.serverURL) == target else { return }
            model.changingTenancy = false
            await loadMeta(force: true)
            if model.metaLoadedURL == target { model.errorText = error.localizedDescription }
        }
    }

    @MainActor
    private func submitSecurityQuestion() async {
        guard model.hasCurrentConfiguration, !model.verifyingSecurityQuestion, !model.isSubmitting,
              !model.loginBlocked, model.securityQuestionRequired, let target = model.metaLoadedURL else { return }
        let answer = model.securityQuestionAnswer.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !answer.isEmpty else {
            model.errorText = model.locale == .enUS ? "Please enter the answer to the security question." : "请输入自定义安全问题答案。"
            return
        }
        let generation = metaGeneration
        model.errorText = nil
        model.infoText = nil
        model.verifyingSecurityQuestion = true
        do {
            try await APIClient.shared.verifyLoginSecurityQuestion(baseURL: target, answer: answer)
            guard generation == metaGeneration, AppSession.normalize(model.serverURL) == target else { return }
            model.securityQuestionAnswer = ""
            model.securityQuestionRequired = false
            model.securityQuestion = ""
            model.securityQuestionRemainingAttempts = 0
            model.verifyingSecurityQuestion = false
            await loadMeta(force: true)
            if model.metaLoadedURL == target {
                model.infoText = model.locale == .enUS
                    ? "Security question verified. Lockout cleared."
                    : "安全问题验证通过，已解除锁定，请继续登录。"
            }
        } catch {
            guard generation == metaGeneration, AppSession.normalize(model.serverURL) == target else { return }
            model.securityQuestionAnswer = ""
            model.verifyingSecurityQuestion = false
            await loadMeta(force: true)
            if model.metaLoadedURL == target { model.errorText = error.localizedDescription }
        }
    }

    private func doLogin() async {
        let activated = await MainActor.run { model.modeActivated }
        if !activated {
            await MainActor.run {
                model.errorText = model.locale == .enUS
                    ? "Choose deployment mode first"
                    : "请先点选部署方式"
            }
            return
        }
        let remote = await MainActor.run { model.deploymentMode == .remote }
        if !remote && !backend.isReadyForLogin {
            await MainActor.run {
                model.errorText = model.locale == .enUS
                    ? "Backend is not ready yet"
                    : "后端尚未就绪，请稍候再试"
            }
            return
        }
        if remote {
            let host = await MainActor.run { URL(string: model.serverURL)?.host ?? "" }
            if host.isEmpty {
                await MainActor.run {
                    model.errorText = model.locale == .enUS
                        ? "Enter a remote server URL first"
                        : "请先填写远程服务器地址"
                }
                return
            }
        }

        let valid = await MainActor.run { model.canAttemptLogin(backendReady: true) && model.validateLoginFields() }
        if !valid {
            return
        }

        await MainActor.run {
            model.errorText = nil
            model.infoText = nil
            model.isSubmitting = true
            model.cryHero = false
            session.serverURL = model.serverURL
        }

        let user = await MainActor.run {
            model.username.trimmingCharacters(in: CharacterSet.whitespacesAndNewlines)
        }
        let pass = await MainActor.run { model.password }
        let remember = await MainActor.run { model.rememberMe }
        let vCode: String? = await MainActor.run {
            if model.showMessageCode && !model.verificationCode.isEmpty {
                return model.verificationCode
            }
            return nil
        }
        let mCode: String? = await MainActor.run {
            if model.showMfaCode && !model.mfaCode.isEmpty {
                return model.mfaCode
            }
            return nil
        }

        let target = await MainActor.run { session.serverURL }
        do {
            try await session.login(
                username: user,
                password: pass,
                verificationCode: vCode,
                mfaCode: mCode,
                rememberMe: remember
            )
            await MainActor.run { model.isSubmitting = false }
        } catch {
            if await MainActor.run(body: { model.metaLoadedURL == target }) {
                await loadMeta(force: true)
            }
            await MainActor.run {
                model.errorText = error.localizedDescription
                model.isSubmitting = false
                model.cryHero = true
            }
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            await MainActor.run { model.cryHero = false }
        }
    }

    private func doRegister() async {
        let valid = await MainActor.run { model.canAttemptRegister(backendReady: true) && model.validateRegisterFields() }
        if !valid { return }

        await MainActor.run {
            model.errorText = nil
            model.isSubmitting = true
            session.serverURL = model.serverURL
        }
        let pass = await MainActor.run { model.password }
        let confirm = await MainActor.run { model.confirmPassword }
        guard pass == confirm else {
            await MainActor.run {
                model.errorText = model.locale == .enUS
                    ? "Passwords do not match"
                    : "两次输入的密码不一致"
                model.shakeConfirm += 1
                model.shakePassword += 1
                model.isSubmitting = false
            }
            return
        }
        do {
            try await session.registerFirstUser(
                username: model.username.trimmingCharacters(in: .whitespacesAndNewlines),
                password: pass
            )
            await MainActor.run { model.isSubmitting = false }
        } catch {
            await MainActor.run {
                model.errorText = error.localizedDescription
                model.isSubmitting = false
            }
        }
    }

    private func doSendCode() async {
        guard await MainActor.run(body: { model.canAttemptLogin(backendReady: true) && model.showMessageCode
            && !model.isSendingCode && model.codeCountdown == 0 }) else { return }
        let user = await MainActor.run {
            model.username.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard !user.isEmpty else {
            await MainActor.run {
                model.shakeUsername += 1
                model.errorText = model.locale == .enUS ? "Enter username first" : "请先输入用户名"
            }
            return
        }
        await MainActor.run {
            model.isSendingCode = true
            model.errorText = nil
            model.infoText = nil
            session.serverURL = model.serverURL
        }
        do {
            try await session.sendLoginCode(username: user)
            await MainActor.run {
                model.isSendingCode = false
                model.infoText = model.locale == .enUS ? "Code sent" : "验证码已发送"
                model.codeCountdown = 60
            }
            countdownTask?.cancel()
            countdownTask = Task {
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    let next = await MainActor.run { () -> Int in
                        model.codeCountdown = max(0, model.codeCountdown - 1)
                        return model.codeCountdown
                    }
                    if next == 0 { break }
                }
            }
        } catch {
            await MainActor.run {
                model.isSendingCode = false
                model.errorText = error.localizedDescription
            }
        }
    }

    private func doOAuth(_ provider: String) async {
        guard await MainActor.run(body: { model.canAttemptLogin(backendReady: true)
            && ((provider == "google" && model.googleEnabled) || (provider == "github" && model.githubEnabled)) }) else { return }
        await MainActor.run {
            model.errorText = nil
            session.serverURL = model.serverURL
        }
        do {
            let url = try await APIClient.shared.oauthLoginURL(baseURL: session.serverURL, provider: provider, rememberMe: model.rememberMe)
            await MainActor.run {
                NSWorkspace.shared.open(url)
                model.infoText = model.locale == .enUS
                    ? "Opened \(provider) in browser — finish login there"
                    : "已在浏览器打开 \(provider) 登录，请在浏览器中继续使用控制台"
            }
        } catch {
            await MainActor.run {
                model.errorText = error.localizedDescription
            }
        }
    }

    /*
    // MARK: - Forgot password (disabled with the server endpoints)

    private func doResetSendCode() async {
        let user = await MainActor.run {
            model.resetUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard !user.isEmpty else {
            await MainActor.run {
                model.resetMessage = model.locale == .enUS ? "Enter username" : "请输入用户名"
                model.resetMessageIsError = true
            }
            return
        }
        await MainActor.run {
            model.resetSendingCode = true
            model.resetMessage = nil
            session.serverURL = model.serverURL
        }
        do {
            try await APIClient.shared.sendResetCode(baseURL: session.serverURL, username: user)
            await MainActor.run {
                model.resetSendingCode = false
                model.resetMessage = model.locale == .enUS
                    ? "Code sent to your device"
                    : "验证码已发送到您的设备"
                model.resetMessageIsError = false
                model.resetCodeCountdown = 60
            }
            resetCountdownTask?.cancel()
            resetCountdownTask = Task {
                while !Task.isCancelled {
                    try? await Task.sleep(nanoseconds: 1_000_000_000)
                    let next = await MainActor.run { () -> Int in
                        model.resetCodeCountdown = max(0, model.resetCodeCountdown - 1)
                        return model.resetCodeCountdown
                    }
                    if next == 0 { break }
                }
            }
        } catch {
            await MainActor.run {
                model.resetSendingCode = false
                model.resetMessage = error.localizedDescription
                model.resetMessageIsError = true
            }
        }
    }

    private func doResetNext() async {
        let step = await MainActor.run { model.resetStep }
        if step == 1 {
            await verifyResetIdentity()
        } else if step == 2 {
            await executePasswordReset()
        }
    }

    private func verifyResetIdentity() async {
        let user = await MainActor.run {
            model.resetUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let code = await MainActor.run {
            model.resetCode.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        guard !user.isEmpty else {
            await MainActor.run {
                model.resetMessage = "请输入用户名"
                model.resetMessageIsError = true
            }
            return
        }
        guard !code.isEmpty else {
            await MainActor.run {
                model.resetMessage = "请输入验证码"
                model.resetMessageIsError = true
            }
            return
        }
        await MainActor.run {
            model.resetBusy = true
            model.resetMessage = nil
            session.serverURL = model.serverURL
        }
        do {
            let token = try await APIClient.shared.verifyResetCode(
                baseURL: session.serverURL,
                username: user,
                verificationCode: code
            )
            await MainActor.run {
                model.resetToken = token
                model.resetStep = 2
                model.resetBusy = false
                model.resetMessage = "身份验证成功"
                model.resetMessageIsError = false
            }
        } catch {
            await MainActor.run {
                model.resetBusy = false
                model.resetMessage = error.localizedDescription
                model.resetMessageIsError = true
            }
        }
    }

    private func executePasswordReset() async {
        let user = await MainActor.run {
            model.resetUsername.trimmingCharacters(in: .whitespacesAndNewlines)
        }
        let token = await MainActor.run { model.resetToken }
        guard let token = token, !token.isEmpty else {
            await MainActor.run {
                model.resetMessage = "验证已失效，请重新开始"
                model.resetMessageIsError = true
                model.resetStep = 1
            }
            return
        }
        await MainActor.run {
            model.resetBusy = true
            model.resetMessage = nil
        }
        do {
            let msg = try await APIClient.shared.resetPassword(
                baseURL: session.serverURL,
                username: user,
                resetToken: token
            )
            await MainActor.run {
                model.resetStep = 3
                model.resetBusy = false
                model.resetToken = nil
                model.resetSuccessDetail = msg
                model.resetMessage = nil
                model.username = user
            }
        } catch {
            await MainActor.run {
                model.resetBusy = false
                model.resetMessage = error.localizedDescription
                model.resetMessageIsError = true
            }
        }
    }
    */
}
