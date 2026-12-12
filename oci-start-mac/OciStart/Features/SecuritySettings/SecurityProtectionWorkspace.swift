import SwiftUI
import AppKit

@MainActor
final class SecurityChecklistModel: ObservableObject {
    @Published private(set) var states: [SecurityProtectionStep: Bool] = [:]
    @Published private(set) var checking = false
    private var generation = 0

    func stop() { generation += 1; checking = false; states = [:] }

    func refresh(_ session: AppSession, completion: @escaping (Bool) -> Void = { _ in }) {
        let base = session.serverURL, username = session.username
        generation += 1
        let token = generation
        checking = true
        states = [.account: SecurityProtectionStep.accountConfigured(username)]
        let service = ProtectionService(baseURL: base)
        Task { @MainActor in
            async let gate: Bool? = try? await service.loginGateConfigured()
            async let vault: Bool? = try? await service.vaultStatus(detailed: false).enabled
            async let allowlist: Bool? = try? await service.effectiveAllowlist()
            let result = await (gate, vault, allowlist)
            guard token == generation, session.serverURL == base, session.username == username else { return }
            states[.tenancy] = result.0
            states[.vault] = result.1
            states[.ipWhitelist] = result.2
            checking = false
            completion(result.0 != nil || result.1 != nil || result.2 != nil)
        }
    }
    func checkAfterLogin(_ session: AppSession, navigation: NavigationState) {
        guard session.isLoggedIn, !session.username.isEmpty else { return }
        refresh(session) { available in
            guard available, session.isLoggedIn, navigation.selected == .dashboard,
                  !UserDefaults.standard.bool(forKey: "oci_security_onboarding_muted_v1"),
                  self.states.values.contains(false) else { return }
            navigation.securityOnboardingVisible = true
        }
    }
}

struct SecurityChecklistView: View {
    @ObservedObject var model: SecurityChecklistModel
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    @AppStorage("oci_security_onboarding_muted_v1") private var muted = false
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            HStack {
                Image(systemName: "checkmark.shield").font(.title2).foregroundColor(AppTheme.brand(dark))
                Text(language.text("安全加固向导", "Security hardening guide")).font(.title2).fontWeight(.semibold)
                Spacer()
                Button(action: { navigation.securityOnboardingVisible = false }) { Image(systemName: "xmark") }
                    .keyboardShortcut(.cancelAction).accessibilityLabel(language.text("关闭", "Close"))
            }
            let completed = model.states.values.filter { $0 }.count
            Text(language.text("已完成 \(completed) / 4 项加固措施", "\(completed) of 4 protections configured"))
            ProgressView(value: Double(completed), total: 4).accentColor(AppTheme.brand(dark))
            ForEach(SecurityProtectionStep.allCases) { step in
                HStack(spacing: 12) {
                    Image(systemName: step.symbol).frame(width: 24)
                    Text(step.title).fontWeight(.medium)
                    Spacer()
                    Text(stateLabel(step)).font(.caption)
                        .foregroundColor(model.states[step] == true ? Color.green : AppTheme.textSecondary(dark))
                    Button(language.text("配置", "Configure")) { navigation.openSecurityStep(step) }
                }
                Divider()
            }
            HStack {
                Toggle(language.text("登录后不再自动弹出", "Hide on sign-in"), isOn: $muted)
                    .toggleStyle(CheckboxToggleStyle())
                Spacer()
                Button(language.text("刷新", "Refresh")) { model.refresh(session) }.disabled(model.checking)
            }
        }.padding(24).frame(width: 540)
        .foregroundColor(AppTheme.textPrimary(dark)).background(AppTheme.cardBg(dark))
        .onAppear { model.refresh(session) }
    }
    private func stateLabel(_ step: SecurityProtectionStep) -> String {
        if let done = model.states[step] { return done ? language.text("已完成", "Configured") : language.text("待配置", "Pending") }
        return model.checking ? language.text("检查中…", "Checking…") : language.text("状态未知", "Unavailable")
    }
}

@MainActor
final class SecurityProtectionModel: ObservableObject {
    @Published private(set) var vault: VaultStatus?
    @Published private(set) var whitelist: AllowlistStatus?
    @Published var enabled = false
    @Published var loopback = false
    @Published var rules: [AllowlistRule] = []
    @Published var cidr = ""
    @Published var remark = ""
    @Published var testIP = ""
    @Published var action: VaultAction = .enable
    @Published var current = ""
    @Published var new = ""
    @Published var confirm = ""
    @Published var generatedKey = ""
    @Published var recovery = ""
    @Published var busy = false
    @Published var message = ""
    private var generation = 0
    private var section = ""
    private var base = ""
    private let language = LanguageManager.shared
    private var service: ProtectionService { ProtectionService(baseURL: base) }

    var dirty: Bool {
        if !current.isEmpty || !new.isEmpty || !confirm.isEmpty || !cidr.isEmpty || !remark.isEmpty { return true }
        guard section == "ipWhitelist", let original = whitelist else { return false }
        return enabled != original.enabled || loopback != original.allowLoopback || rules != original.entries
    }
    func canLeave() -> Bool {
        if !recovery.isEmpty || busy {
            AppAlert.info(title: language.text("请稍候", "Before leaving"),
                          message: recovery.isEmpty ? language.text("请等待当前请求完成。", "Wait for the current request to finish.")
                          : language.text("请先保存并确认恢复密钥。", "Save and acknowledge the recovery key first."))
            return false
        }
        return !dirty || AppAlert.confirm(title: language.text("放弃修改？", "Discard edits?"),
                                          message: language.text("离开将丢弃当前未保存的修改。", "Leaving will discard the current unsaved changes."),
                                          confirmTitle: language.text("放弃", "Discard"), cancelTitle: language.text("继续编辑", "Keep editing"))
    }
    func stop() {
        generation += 1; busy = false; vault = nil; whitelist = nil; rules = []; message = ""
        clearSecrets(); recovery = ""; cidr = ""; remark = ""; testIP = ""
    }
    func open(section: String, baseURL: String) {
        stop()
        self.section = section; base = baseURL
        guard section == "vault" || section == "ipWhitelist" else { return }
        let token = generation, endpoint = service
        busy = true
        Task { @MainActor in
            do {
                if section == "vault" {
                    let value = try await endpoint.vaultStatus(detailed: true)
                    guard generation == token else { return }
                    vault = value; action = value.enabled ? .rotate : .enable
                } else {
                    let value = try await endpoint.allowlist()
                    guard generation == token else { return }
                    apply(value)
                }
            } catch { if token == generation { message = error.localizedDescription } }
            if token == generation { busy = false }
        }
    }
    private func apply(_ settings: AllowlistStatus) {
        whitelist = settings; enabled = settings.enabled; loopback = settings.allowLoopback
        rules = settings.entries; cidr = ""; remark = ""; testIP = settings.currentClientIp
    }
    private func clearSecrets() { current = ""; new = ""; confirm = ""; generatedKey = "" }
    func choose(_ next: VaultAction) {
        guard next != action else { return }
        clearSecrets(); message = ""; action = next
    }
    func generate() {
        let groups = [Array("ABCDEFGHJKLMNPQRSTUVWXYZ"), Array("abcdefghijkmnopqrstuvwxyz"), Array("23456789"), Array("!@#$%^&*()-_=+[]{}~")]
        var generator = SystemRandomNumberGenerator()
        var result = groups.compactMap { $0.randomElement(using: &generator) }
        let alphabet = groups.flatMap { $0 }
        while result.count < 48 { if let next = alphabet.randomElement(using: &generator) { result.append(next) } }
        result.shuffle(using: &generator)
        generatedKey = String(result); new = generatedKey; confirm = generatedKey
    }
    var validNewKey: Bool {
        new == confirm && (8...128).contains(new.utf16.count) && new.trimmingCharacters(in: .whitespacesAndNewlines) == new &&
            new.range(of: "[A-Za-z]", options: .regularExpression) != nil && new.range(of: "[0-9]", options: .regularExpression) != nil
    }
    func commitVault() {
        guard !busy, recovery.isEmpty, let state = vault else { return }
        let operation = action
        guard !operation.needsCurrent || !current.isEmpty, !operation.needsNew || validNewKey else {
            message = language.text("请输入有效的当前密钥，新密钥要求 8–128 个字符，包含字母和数字且两次输入相同。", "Enter the current key when required. New keys must match and include letters and digits in 8–128 characters."); return
        }
        let prompt: String
        switch operation {
        case .enable: prompt = language.text("将加密服务器的数据并重启服务。请妥善保管主密钥和接下来生成的恢复密钥。", "The server will encrypt its data and restart. Store the master key and the recovery key that follows.")
        case .rotate: prompt = language.text("将更换主密钥并生成新的恢复密钥。", "This replaces the master key and generates a new recovery key.")
        case .disable: prompt = language.text("服务器将解密保险库并重启。", "The server will decrypt the vault and restart.")
        case .seal: prompt = language.text("服务器将锁定并停止提供业务服务，需要使用主密钥或恢复密钥解锁。", "This seals the server and suspends its services until you unlock it with the master or recovery key.")
        case .pending: prompt = language.text("将加密当前仍为明文的受管文件。", "Encrypt managed files that are still in plaintext.")
        }
        guard AppAlert.confirm(title: operation.title, message: prompt, confirmTitle: operation.title, cancelTitle: language.text("取消", "Cancel")) else { return }
        let token = generation, endpoint = service, existing = current, replacement = new
        busy = true; message = ""
        Task { @MainActor in
            do {
                let key = try await endpoint.changeVault(operation, publicKey: state.publicKey, current: existing, new: replacement)
                guard generation == token else { return }
                clearSecrets(); recovery = key ?? ""
                if operation == .enable || operation == .disable || operation == .seal {
                    message = language.text("正在等待服务器重启…", "Waiting for the server to restart…")
                    var ready = false
                    for _ in 0..<80 {
                        try await Task.sleep(nanoseconds: 900_000_000)
                        guard generation == token else { return }
                        if let status = try? await endpoint.vaultStatus(detailed: false),
                           (operation == .seal ? status.sealed : (!status.transitioning && !status.sealed && status.enabled == (operation == .enable))) {
                            ready = true
                            if status.sealed { vault = status }
                            break
                        }
                    }
                    guard ready else { throw APIError.invalidResponse }
                }
                guard generation == token else { return }
                if operation == .seal {
                    message = language.text("保险库已上锁。请打开服务器解锁页。", "Vault sealed. Open the server unlock page to resume.")
                } else {
                    let updated = try await endpoint.vaultStatus(detailed: true)
                    guard token == generation else { return }
                    vault = updated; action = updated.enabled ? .rotate : .enable
                    message = language.text("保险库已更新。", "Vault updated.")
                }
            } catch {
                guard generation == token else { return }
                clearSecrets(); vault = nil
                message = language.text("未能确认保险库当前状态，请刷新后核对。", "Vault status could not be confirmed. Refresh to review it.")
            }
            if token == generation { busy = false }
        }
    }
    func addRule(_ source: String? = nil) {
        guard let settings = whitelist else { return }
        let value = (source ?? cidr).trimmingCharacters(in: .whitespacesAndNewlines)
        guard AllowlistRule.valid(value), rules.count < settings.maxEntries,
              !rules.contains(where: { $0.cidr.caseInsensitiveCompare(value) == .orderedSame }) else {
            message = language.text("请输入有效、未重复的 IP 或 CIDR，并检查规则数量。", "Enter a valid, unique IP or CIDR within the rule limit."); return
        }
        rules.append(AllowlistRule(cidr: value, remark: source == nil ? remark.trimmingCharacters(in: .whitespacesAndNewlines) : ""))
        cidr = ""; remark = ""; message = ""
    }
    func updateRules(test: Bool) {
        guard !busy, whitelist != nil else { return }
        let ip = testIP.trimmingCharacters(in: .whitespacesAndNewlines)
        if test {
            guard AllowlistRule.valid(ip, prefixes: false) else { message = language.text("请输入有效的 IP 地址。", "Enter a valid IP address."); return }
        } else {
            guard !enabled || !rules.isEmpty else { message = language.text("启用前请至少添加一条规则。", "Add at least one rule before enabling."); return }
            guard cidr.isEmpty, remark.isEmpty else { message = language.text("请先添加或清空待编辑的规则。", "Add or clear the pending rule first."); return }
            guard AppAlert.confirm(title: language.text("保存访问白名单", "Save IP allowlist"),
                message: language.text("规则保存后立即生效。服务端会检查当前连接仍可访问。", "Rules take effect immediately. The server verifies continued access for your current connection."),
                confirmTitle: language.text("保存", "Save"), cancelTitle: language.text("取消", "Cancel")) else { return }
        }
        busy = true; message = ""
        let token = generation, endpoint = service, draft = rules, loop = loopback, isEnabled = enabled
        Task { @MainActor in
            do {
                if test {
                    let allowed = try await endpoint.matches(ip: ip, loopback: loop, rules: draft)
                    guard generation == token else { return }
                    message = allowed ? language.text("此 IP 匹配白名单。", "This IP matches the draft rules.") : language.text("此 IP 未匹配白名单。", "This IP does not match the draft rules.")
                } else {
                    let saved = try await endpoint.saveAllowlist(enabled: isEnabled, loopback: loop, rules: draft)
                    guard generation == token else { return }
                    apply(saved); message = language.text("访问规则已保存。", "Access rules saved.")
                }
            } catch { if generation == token { message = error.localizedDescription } }
            if token == generation { busy = false }
        }
    }
}

struct SecurityProtectionPanel: View {
    let vaultPanel: Bool
    @ObservedObject var model: SecurityProtectionModel
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var session: AppSession

    var body: some View {
        let step: SecurityProtectionStep = vaultPanel ? .vault : .ipWhitelist
        return NativeSettingsPanel(title: step.title,
            subtitle: vaultPanel ? language.text("管理静态数据加密及恢复密钥。", "Manage encryption at rest and recovery keys.")
                : language.text("管理允许访问控制台的 IP 地址与网段。", "Manage the IP addresses and networks allowed to access the console."),
            systemImage: step.symbol, accent: AppTheme.brand(appearance.isDarkEffective), enabled: nil, minHeight: 0) {
            if model.busy { ProgressView().progressViewStyle(LinearProgressViewStyle()) }
            if !model.message.isEmpty { Text(model.message).font(.callout).fixedSize(horizontal: false, vertical: true) }
            if vaultPanel {
                if !model.recovery.isEmpty {
                    FormFieldRow(label: language.text("恢复密钥（仅显示一次）", "Recovery key (shown once)")) {
                        Text(language.text("请将此密钥保存到安全位置，再确认完成。", "Store this recovery key securely before acknowledging it."))
                        keyRow(model.recovery)
                        Button(language.text("我已保存恢复密钥", "I have saved the recovery key")) { model.recovery = "" }
                    }
                }
                if let vault = model.vault { vaultFields(vault) }
            } else if let whitelist = model.whitelist { whitelistFields(whitelist).disabled(model.busy) }
        } footer: {
            if vaultPanel {
                if let status = model.vault, !status.sealed {
                    AppButton(title: model.action.title, enabled: !model.busy && model.recovery.isEmpty && !status.transitioning) { model.commitVault() }
                }
            } else {
                AppButton(title: language.text("保存规则", "Save rules"), enabled: !model.busy && model.whitelist != nil && model.dirty) { model.updateRules(test: false) }
            }
        }
    }
    private func keyRow(_ key: String) -> some View {
        HStack {
            Text(key).font(.system(size: 12, design: .monospaced)).fixedSize(horizontal: false, vertical: true)
            Spacer()
            Button(language.text("复制", "Copy")) {
                NSPasteboard.general.clearContents()
                NSPasteboard.general.setString(key, forType: .string)
            }
        }.padding(8).background(AppTheme.inputBg(appearance.isDarkEffective)).cornerRadius(4)
    }
    private func vaultFields(_ vault: VaultStatus) -> some View {
        VStack(alignment: .leading, spacing: 14) {
            Text(vault.sealed ? language.text("保险库已锁定", "Vault sealed") : vault.enabled ? language.text("加密已启用", "Encryption enabled") : language.text("加密尚未启用", "Encryption off")).fontWeight(.semibold)
            if let encrypted = vault.encryptedFiles, let plain = vault.plaintextFiles {
                Text(language.text("已加密 \(encrypted) 个文件 · 明文 \(plain) 个文件", "\(encrypted) encrypted files · \(plain) plaintext files"))
            }
            if vault.sealed {
                Button(language.text("打开服务器解锁页", "Open server unlock page")) {
                    if let url = try? APIClient.shared.makeURL(session.serverURL, path: "/vault-unlock") { NSWorkspace.shared.open(url) }
                }
            } else {
                if vault.enabled {
                    Picker(language.text("操作", "Action"), selection: Binding(get: { model.action }, set: { model.choose($0) })) {
                        ForEach(VaultAction.allCases.filter { $0 != .enable }) { item in Text(item.title).tag(item) }
                    }
                }
                if model.action.needsCurrent {
                    FormFieldRow(label: language.text("当前主密钥或恢复密钥", "Current master or recovery key"), required: true) {
                        AppTextField(text: $model.current, placeholder: "", secure: true)
                    }
                }
                if model.action.needsNew {
                    FormFieldRow(label: language.text("新主密钥", "New master key"), required: true) {
                        AppTextField(text: $model.new, placeholder: language.text("8–128 个字符，包含字母和数字", "8–128 characters, including letters and digits"), secure: true)
                        Button(language.text("生成随机主密钥", "Generate random master key")) { model.generate() }
                        if !model.generatedKey.isEmpty && model.generatedKey == model.new && model.generatedKey == model.confirm { keyRow(model.generatedKey) }
                    }
                    FormFieldRow(label: language.text("确认主密钥", "Confirm master key"), required: true) {
                        AppTextField(text: $model.confirm, placeholder: "", secure: true)
                    }
                }
            }
        }.disabled(model.busy || !model.recovery.isEmpty)
    }
    private func whitelistFields(_ status: AllowlistStatus) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Toggle(language.text("启用 IP 白名单", "Enable IP allowlist"), isOn: $model.enabled).toggleStyle(SwitchToggleStyle())
            Toggle(language.text("允许本机回环地址", "Allow loopback addresses"), isOn: $model.loopback).toggleStyle(CheckboxToggleStyle())
            if status.emergencyBypass { Text(language.text("服务端紧急旁路正在生效。", "The server's emergency bypass is active.")).foregroundColor(.orange) }
            HStack {
                Text(language.text("当前连接", "Current connection") + " · " + status.currentClientIp)
                Spacer()
                Button(language.text("添加当前 IP", "Add current IP")) { model.addRule(status.currentClientIp) }
                    .disabled(!AllowlistRule.valid(status.currentClientIp, prefixes: false))
            }
            Divider()
            FormFieldRow(label: language.text("白名单规则", "Allowlist rules")) {
                ForEach(model.rules, id: \.cidr) { rule in
                    HStack {
                        Text(rule.cidr).font(.system(size: 12, design: .monospaced))
                        Text(rule.remark).font(.caption).foregroundColor(.secondary)
                        Spacer()
                        Button(language.text("移除", "Remove")) { model.rules.removeAll { $0.cidr == rule.cidr } }
                    }.padding(.vertical, 3)
                }
                HStack {
                    AppTextField(text: $model.cidr, placeholder: "IP / CIDR")
                    AppTextField(text: $model.remark, placeholder: language.text("备注", "Remark"))
                    Button(language.text("添加规则", "Add rule")) { model.addRule() }
                }
            }
            FormFieldRow(label: language.text("测试当前草稿", "Test draft rules")) {
                HStack {
                    AppTextField(text: $model.testIP, placeholder: "IP")
                    Button(language.text("测试 IP", "Test IP")) { model.updateRules(test: true) }
                }
            }
        }
    }
}
