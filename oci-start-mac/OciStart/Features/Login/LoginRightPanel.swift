import SwiftUI
import AppKit

/// Compact native form using the Vue login spacing and controls.
struct LoginRightPanel: View {
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject var model: LoginFormModel
    var dark: Bool
    @ObservedObject var backend: BackendController
    var onLogin: () -> Void
    var onRegister: () -> Void
    var onSendCode: () -> Void
    var onOAuth: (String) -> Void
    var onTenancy: (Bool) -> Void = { _ in }
    var onVerifySecurityQuestion: () -> Void = {}
    var onServerCommit: () -> Void = {}
    var onDeploymentMode: (DeploymentMode) -> Void = { _ in }
    // 忘记密码已随服务端停用，保留旧入口代码供后续参考。
    // var onForgotPassword: () -> Void = {}
    var onLocale: (AppLocale) -> Void = { _ in }

    private var formReady: Bool {
        guard model.hasCurrentConfiguration, !model.loginBlocked, !model.changingTenancy, !model.verifyingSecurityQuestion else { return false }
        if model.isRemoteServer { return true }
        return backend.isReadyForLogin
    }

    /// Only after user picks「本机使用」and backend is still coming up.
    private var showBootLoading: Bool {
        guard model.isLocalActivated else { return false }
        switch backend.state {
        case .idle, .starting: return true
        default: return false
        }
    }

    private var localBootFailed: String? {
        guard model.isLocalActivated else { return nil }
        if case .failed(let m) = backend.state { return m }
        return nil
    }

    var body: some View {
        Group {
            if model.needsTenancy {
                tenancyLayout
            } else {
                VStack(spacing: 0) {
                    topChipBar
                        .padding(.horizontal, 28)
                        .frame(height: 64)
                        .background(LoginPalette.card(dark))
                    Rectangle().fill(LoginPalette.divider(dark)).frame(height: 1)
                    GeometryReader { geo in
                        ScrollView(.vertical) {
                            VStack(spacing: 0) {
                                stripe(first: 0.64, second: 0.24)
                                formContent.padding(32)
                            }
                            .frame(maxWidth: 448)
                            .background(LoginPalette.card(dark))
                            .clipShape(RoundedRectangle(cornerRadius: 6))
                            .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(LoginPalette.divider(dark)))
                            .shadow(color: .black.opacity(dark ? 0.24 : 0.07), radius: 13, y: 7)
                            .padding(.horizontal, 20)
                            .padding(.vertical, 32)
                            .frame(maxWidth: .infinity, minHeight: geo.size.height)
                        }
                    }
                    HStack(spacing: 8) {
                        Link("doubleDimple / oci-start", destination: URL(string: "https://github.com/doubleDimple/oci-start")!)
                        Text("·")
                        Text(model.locale == .enUS ? "Project started: 2025-10-01" : "项目始于：2025-10-01")
                    }.font(.system(size: 12)).foregroundColor(LoginPalette.muted(dark)).padding(.bottom, 16)
                }
            }
        }
        .foregroundColor(LoginPalette.text(dark))
        .background(GeometryReader { size in
            ZStack {
                LoginPalette.bg(dark)
                RadialGradient(gradient: Gradient(colors: [Color(hex: dark ? "221f1c" : "e9e6e1").opacity(0.75), .clear]),
                               center: UnitPoint(x: 0.14, y: 0.12), startRadius: 0, endRadius: size.size.width * 0.5)
                RadialGradient(gradient: Gradient(colors: [LoginPalette.primary(dark).opacity(0.07), .clear]),
                               center: UnitPoint(x: 0.86, y: 0.88), startRadius: 0, endRadius: size.size.width * 0.48)
            }
        })
        .animation(.easeInOut(duration: 0.2), value: showBootLoading)
        .animation(.easeInOut(duration: 0.2), value: localBootFailed != nil)
    }

    private func stripe(first: CGFloat, second: CGFloat) -> some View {
        GeometryReader { bounds in
            HStack(spacing: 0) {
                LoginPalette.solid(dark).frame(width: bounds.size.width * first)
                LoginPalette.primary(dark).frame(width: bounds.size.width * second)
                LoginPalette.accent(dark)
            }
        }
        .frame(height: 3)
        .accessibilityHidden(true)
    }

    private var tenancyLayout: some View {
        GeometryReader { geo in
            ScrollView(.vertical) {
                VStack(spacing: 0) {
                    stripe(first: 0.48, second: 0.30)
                    if geo.size.width > 980 {
                        HStack(spacing: 0) {
                            tenancyPane.frame(width: geo.size.width * 0.46)
                            Rectangle().fill(LoginPalette.divider(dark)).frame(width: 1)
                            TenancyShowcase(english: model.locale == .enUS, dark: dark, compact: false)
                        }
                        .frame(minHeight: max(0, geo.size.height - 3))
                    } else {
                        tenancyPane
                        Divider()
                        TenancyShowcase(english: model.locale == .enUS, dark: dark, compact: true)
                    }
                }
                .background(LoginPalette.card(dark))
            }
        }
    }

    private var tenancyPane: some View {
        VStack(alignment: .leading, spacing: 22) {
            topChipBar
            Spacer(minLength: 5)
            formContent.frame(maxWidth: 396)
                .frame(maxWidth: .infinity)
            Spacer(minLength: 5)
            Text("© 2025–2026 doubleDimple · oci-start")
                .font(.system(size: 12)).foregroundColor(LoginPalette.muted(dark))
        }
        .padding(26)
    }

    private var formContent: some View {
        VStack(alignment: .leading, spacing: 0) {
            brand.padding(.bottom, 22)
            deploymentModeSwitcher.padding(.bottom, 22)
            if !model.modeActivated && !model.hasPersistedChoice {
                pickModeHint
            }
            if showBootLoading {
                bootLoadingView
            } else if let message = localBootFailed {
                bootFailedView(message)
            } else if model.modeActivated {
                if model.allowRegister {
                    tabs.padding(.bottom, 22)
                }
                if model.isRemoteServer {
                    serverRow.padding(.bottom, 14)
                }
                statusStrip.padding(.bottom, 14)
                ZStack {
                    Group {
                        if model.loginBlocked || model.metaError != nil {
                            VStack(alignment: .leading, spacing: 12) {
                                if model.loginBlocked {
                                    Label(model.loginBlockedMessage ?? (model.locale == .enUS ? "Sign-in is currently blocked." : "暂时无法登录。"),
                                          systemImage: "lock.fill")
                                } else if !model.isRemoteServer, let error = model.metaError {
                                    Text(error)
                                }
                                Button(model.locale == .enUS ? "Refresh login status" : "刷新登录状态", action: onServerCommit)
                            }
                        } else if model.securityQuestionRequired {
                            securityQuestionFields
                        } else if model.needsTenancy {
                            tenancyFields
                        } else if model.tab == .login {
                            VStack(alignment: .leading, spacing: 14) {
                                if model.tenancyGateEnabled && model.tenancyVerified && !model.allowRegister {
                                    HStack {
                                        Label(model.verifiedTenancyName, systemImage: "building.2")
                                        Spacer()
                                        Button(model.locale == .enUS ? "Switch" : "更换租户") { onTenancy(true) }
                                            .disabled(model.changingTenancy || model.isSubmitting)
                                    }
                                    .font(.system(size: 13))
                                    .padding(10).background(LoginPalette.tabActiveBg(dark)).cornerRadius(4)
                                }
                                if model.turnstileEnabled && model.hasCurrentConfiguration,
                                   let url = URL(string: AppSession.normalize(model.serverURL) + "/login"),
                                   ["http", "https"].contains(url.scheme?.lowercased() ?? "") {
                                    VStack(alignment: .leading, spacing: 12) {
                                        Text(model.locale == .enUS ? "This server requires browser verification to sign in." : "此服务器已启用人机验证，请在浏览器中登录。")
                                            .font(.callout).foregroundColor(LoginPalette.muted(dark))
                                        Link(model.locale == .enUS ? "Open sign-in page" : "打开登录页", destination: url)
                                    }
                                } else {
                                    loginFields
                                }
                            }
                        } else { registerFields }
                    }
                    .opacity(model.isLoadingMeta ? 0.45 : 1)
                    .allowsHitTesting(!model.isLoadingMeta)
                    if model.isLoadingMeta {
                        ProgressView().progressViewStyle(CircularProgressViewStyle())
                    }
                }
                if let error = model.errorText {
                    Text(error)
                        .font(.system(size: 13))
                        .foregroundColor(Color(hex: dark ? "ff7a7a" : "c94a4a"))
                        .padding(.top, 12)
                        .fixedSize(horizontal: false, vertical: true)
                }
                if let info = model.infoText {
                    Text(info)
                        .font(.system(size: 13))
                        .foregroundColor(LoginPalette.muted(dark))
                        .padding(.top, 8)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
        }
    }

    private var bootLoadingView: some View {
        VStack(spacing: 14) {
            ProgressView().progressViewStyle(CircularProgressViewStyle())
            Text(model.locale == .enUS ? "Starting local service…" : "正在启动本机服务…")
                .font(.system(size: 14))
            Text(model.locale == .enUS
                 ? "You can also connect to a remote server."
                 : "也可切换到远程部署，连接已有服务。")
                .font(.system(size: 13))
                .foregroundColor(LoginPalette.muted(dark))
                .multilineTextAlignment(.center)
        }
        .foregroundColor(LoginPalette.text(dark))
        .frame(maxWidth: .infinity)
        .padding(.vertical, 36)
    }

    private func bootFailedView(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(model.locale == .enUS ? "Service failed to start" : "服务启动失败",
                  systemImage: "exclamationmark.circle")
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(Color(hex: dark ? "ff7a7a" : "c94a4a"))
            Text(message)
                .font(.system(size: 13))
                .foregroundColor(LoginPalette.muted(dark))
                .fixedSize(horizontal: false, vertical: true)
            LoginPillButton(title: model.locale == .enUS ? "Try again" : "重新启动", dark: dark) {
                Task { await backend.start() }
            }
        }
        .padding(.vertical, 20)
    }

    private var pickModeHint: some View {
        HStack(spacing: 8) {
            Image(systemName: "hand.tap")
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(LoginPalette.primary(dark))
            Text(model.locale == .enUS
                 ? "First launch: choose Local or Remote. Your choice will be remembered."
                 : "首次使用请选择「本机使用」或「已远程部署」，之后会自动记住")
                .font(.system(size: 12, weight: .medium))
                .foregroundColor(LoginPalette.muted(dark))
                .fixedSize(horizontal: false, vertical: true)
            Spacer(minLength: 0)
        }
        .padding(.vertical, 4)
    }

    // MARK: - Top: locale

    private var topChipBar: some View {
        HStack(spacing: 8) {
            ConsoleBrandMark(ink: LoginPalette.onSolid(dark), tile: LoginPalette.solid(dark),
                             accent: LoginPalette.accent(dark))
            Text(session.siteName.isEmpty ? "OCI-START" : session.siteName)
                .font(.system(size: 15, weight: .bold))
            Text("/").foregroundColor(LoginPalette.line(dark))
            Text(model.locale == .enUS ? "Cloud Console" : "云控制台")
                .font(.system(size: 13)).foregroundColor(LoginPalette.muted(dark))
            Spacer(minLength: 8)
            HStack(spacing: 0) {
                langItem(.zhCN, "中文")
                langItem(.enUS, "EN")
            }
            .background(LoginPalette.bg(dark)).cornerRadius(4)
            .overlay(RoundedRectangle(cornerRadius: 4).stroke(LoginPalette.divider(dark)))
            Button(action: { appearance.mode = dark ? .light : .dark }) {
                Image(systemName: dark ? "sun.max" : "moon")
                    .font(.system(size: 14))
                    .foregroundColor(LoginPalette.muted(dark))
                    .frame(width: 30, height: 30)
                    .contentShape(Rectangle())
            }
            .buttonStyle(PlainButtonStyle())
            .help(model.locale == .enUS
                  ? (dark ? "Switch to light appearance" : "Switch to dark appearance")
                  : (dark ? "切换浅色外观" : "切换深色外观"))
            .accessibilityLabel(model.locale == .enUS ? "Toggle appearance" : "切换外观")
            .padding(.leading, 6)
        }
    }

    /// 本机使用 / 已远程部署 — first install must tap; later launches restore last choice.
    private var deploymentModeSwitcher: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                Text(model.locale == .enUS ? "Deployment" : "部署方式")
                    .font(.system(size: 13, weight: .medium))
                    .foregroundColor(LoginPalette.text(dark))
                if !model.modeActivated && !model.hasPersistedChoice {
                    Text(model.locale == .enUS ? "required" : "首次必选")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundColor(LoginPalette.primary(dark))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 3)
                        .background(LoginPalette.tabActiveBg(dark))
                        .cornerRadius(8)
                }
                Spacer(minLength: 0)
            }

            HStack(spacing: 4) {
                modeSegment(
                    .local,
                    title: model.locale == .enUS ? "Local" : "本机使用",
                    subtitle: model.locale == .enUS ? "Start backend here" : "启动本地后端"
                )
                modeSegment(
                    .remote,
                    title: model.locale == .enUS ? "Remote" : "已远程部署",
                    subtitle: model.locale == .enUS ? "No local Java" : "不启动本地服务"
                )
            }
        }
    }

    private func modeSegment(_ mode: DeploymentMode, title: String, subtitle: String) -> some View {
        let selected = model.modeActivated && model.deploymentMode == mode
        return Button(action: {
            if model.modeActivated, model.deploymentMode == mode { return }
            onDeploymentMode(mode)
        }) {
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 6) {
                    Image(systemName: mode == .local ? "laptopcomputer" : "cloud")
                        .font(.system(size: 11, weight: .semibold))
                    Text(title)
                        .font(.system(size: 13, weight: .medium))
                }
                .foregroundColor(selected ? LoginPalette.tabActiveText(dark) : LoginPalette.text(dark))
                Text(subtitle)
                    .font(.system(size: 12))
                    .foregroundColor(selected ? LoginPalette.tabActiveText(dark).opacity(0.85) : LoginPalette.muted(dark))
                    .lineLimit(1)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 12)
            .padding(.vertical, 10)
            .background(
                RoundedRectangle(cornerRadius: 4)
                    .fill(selected ? LoginPalette.tabActiveBg(dark) : LoginPalette.chipBg(dark))
            )
            .overlay(
                RoundedRectangle(cornerRadius: 4)
                    .stroke(
                        selected
                            ? LoginPalette.primary(dark).opacity(dark ? 0.45 : 0.2)
                            : LoginPalette.line(dark).opacity(0.6),
                        lineWidth: selected ? 1.5 : 1
                    )
            )
        }
        .buttonStyle(PlainButtonStyle())
        .disabled(model.isSubmitting || model.isLoadingMeta || model.changingTenancy)
    }

    private func langItem(_ loc: AppLocale, _ title: String) -> some View {
        let active = model.locale == loc
        return Button(action: {
            model.locale = loc
            onLocale(loc)
        }) {
            Text(title)
                .font(.system(size: 13, weight: active ? .medium : .regular))
                .foregroundColor(active ? LoginPalette.text(dark) : LoginPalette.muted(dark))
                .padding(.horizontal, 9).frame(height: 26)
                .background(active ? LoginPalette.card(dark) : Color.clear).cornerRadius(3)
        }
        .buttonStyle(PlainButtonStyle())
    }

    private var brand: some View {
        VStack(alignment: .leading, spacing: 7) {
            Text(model.locale == .enUS ? "CLOUD INFRASTRUCTURE CONSOLE" : "云基础设施控制台")
                .font(.system(size: 11, weight: .semibold))
                .tracking(0.4)
                .foregroundColor(LoginPalette.muted(dark))
                .padding(.bottom, 5)
            if model.tenancyGateEnabled && !model.allowRegister {
                Text(model.needsTenancy
                     ? (model.locale == .enUS ? "Step 1 of 2 · Tenancy Verification" : "步骤 1 / 2 · 租户校验")
                     : (model.locale == .enUS ? "Step 2 of 2 · Identity Sign In" : "步骤 2 / 2 · 身份认证"))
                    .font(.system(size: 11, weight: .medium)).foregroundColor(LoginPalette.primary(dark))
            }
            Text(model.needsTenancy
                 ? (model.locale == .enUS ? "Cloud Account Sign In" : "云账户登录")
                 : model.tab == .register
                 ? (model.locale == .enUS ? "Create account" : "创建账号")
                 : (model.locale == .enUS ? "Console Sign In" : "控制台登录"))
                .font(.system(size: 24, weight: .semibold))
                .foregroundColor(LoginPalette.text(dark))
            Text(model.needsTenancy
                 ? (model.locale == .enUS ? "Enter your Cloud Account (Tenancy) Name to continue" : "请输入您的云账户（租户）名称以继续访问控制台")
                 : model.tab == .register
                 ? (model.locale == .enUS ? "Create the first administrator account." : "创建首个管理员账号。")
                 : (model.locale == .enUS ? "Sign in with your administrator credentials" : "使用您的管理员凭据登录云控制台"))
                .font(.system(size: 14))
                .foregroundColor(LoginPalette.muted(dark))
        }
    }

    private var tabs: some View {
        HStack(spacing: 4) {
            tabBtn(model.locale == .enUS ? "Login" : "登录", selected: model.tab == .login) {
                withAnimation(.easeInOut(duration: 0.18)) {
                    model.tab = .login
                    model.errorText = nil
                }
            }
            tabBtn(model.locale == .enUS ? "Register" : "注册", selected: model.tab == .register) {
                withAnimation(.easeInOut(duration: 0.18)) {
                    model.tab = .register
                    model.errorText = nil
                }
            }
            Spacer()
        }
    }

    private func tabBtn(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 13, weight: selected ? .medium : .regular))
                .foregroundColor(selected ? LoginPalette.tabActiveText(dark) : LoginPalette.text(dark))
                .padding(.horizontal, 16)
                .padding(.vertical, 8)
                .background(selected ? LoginPalette.tabActiveBg(dark) : Color.clear)
                .cornerRadius(8)
        }
        .buttonStyle(PlainButtonStyle())
    }

    /// Remote server URL + Connect — only visible in remote deployment mode.
    private var serverRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(model.locale == .enUS ? "Server URL" : "服务器地址")
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(LoginPalette.text(dark))
            HStack(alignment: .center, spacing: 8) {
                LoginField(
                    title: "",
                    placeholder: "https://your-host:port",
                    text: $model.serverURL,
                    secure: false,
                    dark: dark,
                    enabled: !model.isLoadingMeta && !model.changingTenancy && !model.isSubmitting,
                    onCommit: onServerCommit
                )
                LoginFieldActionButton(
                    title: model.isLoadingMeta
                        ? (model.locale == .enUS ? "…" : "连接中")
                        : (model.locale == .enUS ? "Connect" : "连接"),
                    loading: model.isLoadingMeta,
                    enabled: !model.changingTenancy && !model.isSubmitting && !model.serverURL.trimmingCharacters(in: .whitespaces).isEmpty
                        && !model.serverURL.trimmingCharacters(in: .whitespaces).hasSuffix("://"),
                    dark: dark,
                    minWidth: 70,
                    action: onServerCommit
                )
            }
        }
        .padding(.bottom, 6)
    }

    // MARK: - Compact status (no heavy cards that jump)

    @ViewBuilder
    private var statusStrip: some View {
        if model.modeActivated {
            if model.isRemoteServer {
                if let err = model.metaError, !model.isLoadingMeta {
                    compactStatus(
                        icon: "wifi.exclamationmark",
                        color: Color(hex: "ef4444"),
                        text: model.locale == .enUS ? "Remote unreachable" : "远程服务器不可用",
                        detail: err
                    )
                } else if model.metaLoadedURL != nil, !model.isLoadingMeta {
                    compactStatus(
                        icon: "checkmark.circle.fill",
                        color: Color(hex: "22c55e"),
                        text: model.locale == .enUS ? "Remote ready" : "远程服务器已就绪"
                    )
                } else if !model.isLoadingMeta {
                    compactStatus(
                        icon: "link",
                        color: LoginPalette.muted(dark),
                        text: model.locale == .enUS
                            ? "Enter URL and tap Connect — no local backend"
                            : "填写地址后点「连接」— 不会启动本地后端"
                    )
                }
            } else if model.metaLoadedURL != nil, !model.isLoadingMeta {
                compactStatus(
                    icon: "checkmark.circle.fill",
                    color: Color(hex: "22c55e"),
                    text: model.locale == .enUS ? "Local backend ready" : "本机服务已就绪，请登录"
                )
            }
        }
    }

    private func compactStatus(icon: String, color: Color, text: String, detail: String? = nil) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Image(systemName: icon)
                    .font(.system(size: 12, weight: .semibold))
                    .foregroundColor(color)
                Text(text)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(LoginPalette.muted(dark))
                Spacer(minLength: 0)
            }
            if let detail = detail, !detail.isEmpty {
                Text(detail)
                    .font(.system(size: 12))
                    .foregroundColor(Color(hex: "ef4444").opacity(0.85))
                    .fixedSize(horizontal: false, vertical: true)
                    .padding(.leading, 20)
            }
        }
        .padding(.vertical, 2)
        .transition(.opacity)
    }

    // MARK: - Login / Register

    private var securityQuestionFields: some View {
        VStack(alignment: .leading, spacing: 14) {
            VStack(alignment: .leading, spacing: 6) {
                Label(
                    model.locale == .enUS ? "Security Question Verification" : "自定义安全问题验证",
                    systemImage: "shield.lefthalf.filled"
                )
                .font(.system(size: 13, weight: .semibold))
                .foregroundColor(LoginPalette.primary(dark))
                Text(model.securityQuestion)
                    .font(.system(size: 14, weight: .medium))
                    .foregroundColor(LoginPalette.text(dark))
                    .fixedSize(horizontal: false, vertical: true)
                if model.securityQuestionRemainingAttempts > 0 {
                    Text(model.locale == .enUS
                         ? "Remaining attempts: \(model.securityQuestionRemainingAttempts)"
                         : "剩余验证次数：\(model.securityQuestionRemainingAttempts)")
                        .font(.system(size: 12))
                        .foregroundColor(LoginPalette.muted(dark))
                }
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(LoginPalette.tabActiveBg(dark))
            .cornerRadius(6)

            LoginField(
                title: model.locale == .enUS ? "Your Answer" : "请输入答案",
                placeholder: model.locale == .enUS ? "Enter security answer" : "请输入预设的安全问题答案（支持中文）",
                text: $model.securityQuestionAnswer,
                secure: false,
                dark: dark,
                enabled: formReady,
                onCommit: onVerifySecurityQuestion
            )
            LoginPillButton(
                title: model.verifyingSecurityQuestion
                    ? (model.locale == .enUS ? "Verifying…" : "正在校验…")
                    : (model.locale == .enUS ? "Verify & Unlock" : "验证并解锁"),
                loading: model.verifyingSecurityQuestion,
                enabled: formReady,
                dark: dark,
                action: onVerifySecurityQuestion
            )
        }
    }

    private var tenancyFields: some View {
        VStack(alignment: .leading, spacing: 17) {
            LoginField(title: model.locale == .enUS ? "Cloud Account Name" : "云账户名称",
                       placeholder: model.locale == .enUS ? "e.g. my-cloud-prod" : "例如：my-cloud-prod",
                       text: $model.tenancyName, dark: dark, enabled: formReady, onCommit: { onTenancy(false) })
            LoginPillButton(title: model.changingTenancy
                            ? (model.locale == .enUS ? "Verifying…" : "正在校验…")
                            : (model.locale == .enUS ? "Next" : "下一步"),
                            loading: model.changingTenancy, enabled: formReady, dark: dark) { onTenancy(false) }
        }
    }

    private var loginFields: some View {
        VStack(alignment: .leading, spacing: 17) {
            LoginField(
                title: model.locale == .enUS ? "Username" : "用户名",
                placeholder: model.locale == .enUS ? "Enter username" : "请输入用户名",
                text: $model.username,
                dark: dark,
                enabled: formReady && !model.isLoadingMeta,
                onCommit: onLogin,
                shakeToken: model.shakeUsername
            )
            LoginField(
                title: model.locale == .enUS ? "Password" : "密码",
                placeholder: model.locale == .enUS ? "Enter password" : "请输入密码",
                text: $model.password,
                secure: true,
                dark: dark,
                enabled: formReady && !model.isLoadingMeta,
                onCommit: onLogin,
                shakeToken: model.shakePassword,
                isFocusedOut: $model.passwordFocused
            )

            if model.showVerifyChoice {
                verifyChoice
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
            if model.showMessageCode {
                messageCodeRow
                    .transition(.opacity.combined(with: .move(edge: .top)))
            }
            if model.showMfaCode {
                LoginField(
                    title: model.locale == .enUS ? "MFA code" : "MFA 验证码",
                    placeholder: model.locale == .enUS ? "6-digit code" : "6 位动态码",
                    text: $model.mfaCode,
                    dark: dark,
                    enabled: formReady && !model.isLoadingMeta,
                    onCommit: onLogin,
                    shakeToken: model.shakeMfa
                )
                .transition(.opacity.combined(with: .move(edge: .top)))
            }

            metaRow
                .padding(.top, 2)
                .padding(.bottom, 6)

            LoginPillButton(
                title: loginButtonTitle,
                loading: model.isSubmitting,
                enabled: model.canAttemptLogin(backendReady: formReady),
                dark: dark,
                action: onLogin
            )

            if model.githubEnabled || model.googleEnabled {
                oauthRow
                    .padding(.top, 14)
                    .transition(.opacity)
            }
        }
        .animation(.easeInOut(duration: 0.22), value: model.showMessageCode)
        .animation(.easeInOut(duration: 0.22), value: model.showMfaCode)
        .animation(.easeInOut(duration: 0.22), value: model.showVerifyChoice)
        .animation(.easeInOut(duration: 0.22), value: model.githubEnabled || model.googleEnabled)
    }

    private var loginButtonTitle: String {
        if model.isSubmitting {
            return model.locale == .enUS ? "Signing in…" : "登录中…"
        }
        return model.locale == .enUS ? "Sign in" : "登录"
    }

    private var registerFields: some View {
        VStack(alignment: .leading, spacing: 17) {
            LoginField(
                title: model.locale == .enUS ? "Username" : "用户名",
                placeholder: model.locale == .enUS ? "Enter username" : "请输入用户名",
                text: $model.username,
                dark: dark,
                enabled: formReady && !model.isLoadingMeta,
                shakeToken: model.shakeUsername
            )
            LoginField(
                title: model.locale == .enUS ? "Password" : "密码",
                placeholder: model.locale == .enUS ? "Enter password" : "请输入密码",
                text: $model.password,
                secure: true,
                dark: dark,
                enabled: formReady && !model.isLoadingMeta,
                shakeToken: model.shakePassword,
                isFocusedOut: $model.passwordFocused
            )
            LoginField(
                title: model.locale == .enUS ? "Confirm password" : "确认密码",
                placeholder: model.locale == .enUS ? "Repeat password" : "再次输入密码",
                text: $model.confirmPassword,
                secure: true,
                dark: dark,
                enabled: formReady && !model.isLoadingMeta,
                onCommit: onRegister,
                shakeToken: model.shakeConfirm,
                isFocusedOut: $model.passwordFocused
            )
            LoginPillButton(
                title: model.isSubmitting
                    ? (model.locale == .enUS ? "Registering…" : "注册中…")
                    : (model.locale == .enUS ? "Register" : "注册"),
                loading: model.isSubmitting,
                enabled: model.canAttemptRegister(backendReady: formReady),
                dark: dark,
                action: onRegister
            )
            .padding(.top, 8)
        }
    }

    private var verifyChoice: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(model.locale == .enUS ? "Verification" : "验证方式")
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(LoginPalette.text(dark))
            HStack(spacing: 8) {
                tabBtn(model.locale == .enUS ? "Message code" : "消息验证码",
                       selected: model.verifyMethod == .message) {
                    model.verifyMethod = .message
                    model.mfaCode = ""
                }
                tabBtn("MFA", selected: model.verifyMethod == .mfa) {
                    model.verifyMethod = .mfa
                    model.verificationCode = ""
                }
                Spacer()
            }
        }
    }

    private var messageCodeRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(model.locale == .enUS ? "Verification code" : "验证码")
                .font(.system(size: 13, weight: .medium))
                .foregroundColor(LoginPalette.text(dark))
            HStack(alignment: .center, spacing: 8) {
                LoginField(
                    title: "",
                    placeholder: model.locale == .enUS ? "Code" : "消息验证码",
                    text: $model.verificationCode,
                    dark: dark,
                    enabled: formReady && !model.isLoadingMeta,
                    onCommit: onLogin,
                    shakeToken: model.shakeVerify
                )
                LoginFieldActionButton(
                    title: model.codeCountdown > 0
                        ? "\(model.codeCountdown)s"
                        : (model.isSendingCode
                           ? (model.locale == .enUS ? "Sending" : "发送中")
                           : (model.locale == .enUS ? "Send code" : "发送验证码")),
                    loading: model.isSendingCode,
                    enabled: formReady
                        && !model.isLoadingMeta
                        && model.codeCountdown == 0
                        && !model.username.trimmingCharacters(in: .whitespaces).isEmpty,
                    dark: dark,
                    minWidth: 100,
                    action: onSendCode
                )
            }
        }
        .padding(.bottom, 6)
    }

    private var metaRow: some View {
        HStack {
            Button(action: { model.rememberMe.toggle() }) {
                HStack(spacing: 8) {
                    Image(systemName: model.rememberMe ? "checkmark.square.fill" : "square")
                        .font(.system(size: 15))
                        .foregroundColor(model.rememberMe ? LoginPalette.primary(dark) : LoginPalette.muted(dark))
                    Text(model.locale == .enUS ? "Remember me" : "记住我")
                        .font(.system(size: 13, weight: .regular))
                        .foregroundColor(LoginPalette.text(dark))
                }
            }
            .buttonStyle(PlainButtonStyle())
            .help(model.locale == .enUS
                ? "Reopen an active session on this server. Restarting the bundled server ends its sessions."
                : "下次打开时恢复此服务器上仍有效的登录。内置服务重启后需要重新登录。")
            Spacer()
            /*
            Button(action: onForgotPassword) {
                Text(model.locale == .enUS ? "Forgot password?" : "忘记密码？")
                    .font(.system(size: 14))
                    .foregroundColor(LoginPalette.muted(dark))
            }
            .buttonStyle(PlainButtonStyle())
            */
        }
    }

    private var oauthRow: some View {
        HStack(spacing: 16) {
            if model.githubEnabled {
                LoginPillButton(title: "GitHub", dark: dark, secondary: true) {
                    onOAuth("github")
                }
            }
            if model.googleEnabled {
                LoginPillButton(title: "Google", dark: dark, secondary: true) {
                    onOAuth("google")
                }
            }
        }
    }
}

private struct TenancyShowcase: View {
    let english: Bool
    let dark: Bool
    let compact: Bool

    private var cards: [(icon: String, title: String, detail: String)] {
        if english {
            return [
                ("globe", "Multi-Account & Regions", "Switch between a single account and fleet views across subscribed regions."),
                ("server.rack", "Compute & Cloud Services", "Manage instances, provisioning, object storage, email and AI models."),
                ("chart.bar", "Billing & Credits Analytics", "Review spend, payment methods, invoices and promotional credits."),
                ("shield", "Hardened Access Security", "Protect your deployment with tenancy verification, RSA encryption and MFA.")
            ]
        }
        return [
            ("globe", "多账号与跨区域协同", "在单账号与多账号舰队视图间切换，查看各订阅区域。"),
            ("server.rack", "全栈算力与云服务", "管理实例、抢机任务、对象存储、邮箱与 AI 模型。"),
            ("chart.bar", "账务发票与赠金可视化", "查看费用明细、付款方式、账务发票与赠金余额。"),
            ("shield", "企业级安全加固", "通过租户校验、RSA 加密和 MFA 保护您的部署。")
        ]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 18) {
            HStack(spacing: 8) {
                Circle().fill(LoginPalette.accent(dark)).frame(width: 7, height: 7)
                Text(english ? "Open Source · Self-Hosted Console" : "开源自托管 · 多云运维工作台")
                    .font(.system(size: 12, weight: .semibold))
            }
            .padding(.horizontal, 12).padding(.vertical, 6)
            .background(Capsule().fill(LoginPalette.card(dark)))
            Text(english ? "One unified console for multi-tenancy cloud infrastructure" : "一套控制台，掌控多租户云端基础设施")
                .font(.system(size: compact ? 25 : 30, weight: .bold)).fixedSize(horizontal: false, vertical: true)
            Text(english
                 ? "An open-source cloud control plane combining multi-account compute operations, automated provisioning, storage, billing analytics, and hardened security."
                 : "面向个人与团队打造的开源云管平台，将多账号实例运维、自动化抢机、对象存储、账务发票与安全治理融为一体。")
                .font(.system(size: 14)).foregroundColor(LoginPalette.muted(dark))
                .fixedSize(horizontal: false, vertical: true)
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 12, alignment: .top),
                                     count: compact ? 1 : 2), alignment: .leading, spacing: 12) {
                ForEach(cards, id: \.title) { card in
                    HStack(alignment: .top, spacing: 10) {
                        Image(systemName: card.icon).foregroundColor(LoginPalette.primary(dark))
                            .frame(width: 30, height: 30)
                            .background(LoginPalette.tabActiveBg(dark)).cornerRadius(4)
                        VStack(alignment: .leading, spacing: 5) {
                            Text(card.title).font(.system(size: 13, weight: .semibold))
                            Text(card.detail).font(.system(size: 12)).foregroundColor(LoginPalette.muted(dark))
                        }
                        .fixedSize(horizontal: false, vertical: true)
                        Spacer(minLength: 0)
                    }
                    .padding(13).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                    .background(LoginPalette.card(dark)).cornerRadius(6)
                    .overlay(RoundedRectangle(cornerRadius: 6).strokeBorder(LoginPalette.divider(dark)))
                }
            }
            HStack(spacing: 10) {
                Link(english ? "Explore on GitHub" : "访问 GitHub 仓库", destination: URL(string: "https://github.com/doubleDimple/oci-start")!)
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .foregroundColor(LoginPalette.onSolid(dark)).background(LoginPalette.solid(dark)).cornerRadius(4)
                Link(english ? "Read Documentation ↗" : "查看部署文档 ↗", destination: URL(string: "https://github.com/doubleDimple/oci-start#readme")!)
                    .padding(.horizontal, 12).padding(.vertical, 8)
                    .foregroundColor(LoginPalette.text(dark)).overlay(RoundedRectangle(cornerRadius: 4).strokeBorder(LoginPalette.divider(dark)))
            }
            .font(.system(size: 13, weight: .medium))
            Text("doubleDimple / oci-start").font(.system(size: 12)).foregroundColor(LoginPalette.muted(dark))
        }
        .frame(maxWidth: 560)
        .padding(compact ? 26 : 40)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(LinearGradient(gradient: Gradient(colors: [
            Color(hex: dark ? "2b2520" : "f8f6f2"), Color(hex: dark ? "282725" : "f1ede6"), Color(hex: dark ? "202d31" : "eaf1f4")
        ]), startPoint: .topLeading, endPoint: .bottomTrailing))
    }
}
