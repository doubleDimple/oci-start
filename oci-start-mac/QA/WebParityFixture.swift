import AppKit
import SwiftUI
import Foundation
import ObjectiveC
@testable import OciStart

setbuf(stdout, nil)

// Separate executable/preferences, with every URLSession request intercepted.
// Unknown URLs fail locally. This fixture never connects to a real backend.
let revision = String(repeating: "a", count: 64)
let tokenMetadata: [String: Any] = [
    "revision": revision, "tokenName": "开发工具", "description": "供本地自动化使用的访问令牌",
    "enabled": true, "hasToken": true, "isExpired": false, "expirationDays": 30,
    "createdAt": "2026-09-19T09:30:00", "expiresAt": "2026-10-19T09:30:00",
    "daysUntilExpiration": 30, "allowSwaggerAccess": true,
    "serverTime": 1789781400000 as Int64, "expiresAtEpochMs": 1792373400000 as Int64,
    "serverTimeZone": "Asia/Shanghai"
]
func json(_ object: Any) -> String { String(data: try! JSONSerialization.data(withJSONObject: object), encoding: .utf8)! }
func success(_ payload: Any) -> String { json(["success": true, "code": 200, "data": payload]) }
let memoRows: [[String: Any]] = [
    ["id": 1, "title": "环境部署说明", "summary": "连接方式与服务维护", "content": "保留本地与远程登录。\n定期备份配置。", "htmlContent": "<h2>连接方式</h2><p>保留<strong>本地</strong>与<em>远程</em>登录。</p><ul><li>定期备份配置。</li><li>检查服务状态。</li></ul>", "createTime": "2026-09-18T09:30:00", "updateTime": "2026-09-19T10:00:00"],
    ["id": 2, "title": "区域资源记录", "summary": "东京与新加坡", "content": "当前区域资源情况。", "htmlContent": "<p>当前区域资源情况。</p>", "createTime": "2026-09-18T09:30:00", "updateTime": "2026-09-19T09:00:00"]
]
final class PreviewProtocol: URLProtocol {
    private static var fixtureTenantVerified = false
    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let path = request.url?.path ?? ""
        let body: String
        var status = 200
        fputs("Fixture request: \(path)\n", stderr)
        switch path {
        case "/api/auth/bootstrap":
            body = json(["allowRegister": false, "publicKey": "fixture-key", "githubEnabled": false,
                         "googleEnabled": false, "turnstileEnabled": false, "tenancyGateEnabled": true,
                         "tenancyVerified": Self.fixtureTenantVerified, "mfaEnabled": Self.fixtureTenantVerified,
                         "verifiedTenancyName": Self.fixtureTenantVerified ? "fixture-account" : ""])
        case "/api/auth/verify-tenancy":
            precondition(request.httpMethod == "POST")
            Self.fixtureTenantVerified = true
            body = json(["verified": true, "success": true, "tenancyName": "fixture-account"])
        case "/api/auth/reset-tenancy":
            precondition(request.httpMethod == "POST")
            Self.fixtureTenantVerified = false
            body = json(["success": true])
        case "/perform_login": status = 401; body = json(["success": false, "message": "fixture password rejected"])
        case "/oci/list/json":
            let rows: [[String: Any]] = [
                ["id": "501", "tenantId": "1", "tenantIdStr": "1", "displayName": "demo-api-01", "remark": "API fixture",
                 "architecture": "ARM", "shape": "VM.Standard.A1.Flex", "state": "RUNNING", "regionName": "Tokyo",
                 "regionCode": "NRT", "publicIps": "192.0.2.10", "tenancyName": "Preview Tokyo", "ocpus": 2, "memoryInGBs": 12],
                ["id": "502", "tenantId": "1", "tenantIdStr": "1", "displayName": "demo-batch-02",
                 "architecture": "AMD", "shape": "VM.Standard.E4.Flex", "state": "STOPPED", "regionName": "Tokyo",
                 "regionCode": "NRT", "publicIps": "192.0.2.20", "tenancyName": "Preview Tokyo", "ocpus": 1, "memoryInGBs": 8]]
            body = json(["content": rows, "currentPage": 0, "totalPages": 1, "totalElements": 2, "size": 10])
        case "/boot/fullBootList/json":
            let rows: [[String: Any]] = [
                ["id": 31, "tenantId": "1", "tenancyName": "Preview Tokyo", "taskType": "CREATE", "architecture": "ARM",
                 "regionName": "Tokyo", "openBootFlag": true, "recordCount": 2, "executingCount": 1, "totalCount": 12,
                 "createAtStr": "2026-09-19 09:30", "successCount": 2, "failCount": 0],
                ["id": 32, "tenantId": "1", "tenancyName": "Preview Tokyo", "taskType": "RESIZE", "architecture": "AMD",
                 "regionName": "Tokyo", "targetInstanceDetailId": "502", "targetInstanceName": "demo-batch-02",
                 "targetInstanceId": "fixture-instance-502", "openBootFlag": false, "recordCount": 1, "totalCount": 3]]
            body = json(["content": rows, "currentPage": 0, "totalPages": 1, "totalElements": 2, "size": 10])
        case "/tenants/list/json": body = #"{"content":[{"id":1,"tenancyName":"Preview Tokyo","defName":"界面验收数据","region":"ap-tokyo-1","accountTypeName":"免费账户","activeDays":"128","createdAtStr":"2026-09-17","apiSynced":true},{"id":2,"tenancyName":"Preview Singapore","defName":"长名称在表格中保持对齐","region":"ap-singapore-1","accountTypeName":"付费账户","activeDays":"256","createdAtStr":"2026-09-17","apiSynced":true}],"currentPage":0,"totalPages":7,"totalElements":70,"size":10}"#
        case "/vpnProxy/pageList":
            // List rendering only: no connection test, save, delete or binding
            // endpoint is mocked, and all unknown requests fail locally.
            precondition(request.httpMethod == "POST")
            body = success(["content": [
                ["id": 1, "customName": "Tokyo production egress proxy with a long name", "proxyType": "HTTP", "proxyHost": "tokyo-proxy.fixture.invalid", "proxyPort": 8080, "proxyUsername": "preview-long-account-name", "proxyPassword": "", "tenantId": 1, "tenantName": "Preview Tokyo tenancy", "forceProxy": 0, "availableStatus": 1],
                ["id": 2, "customName": "Singapore global egress", "proxyType": "HTTPS", "proxyHost": "singapore-proxy.fixture.invalid", "proxyPort": 8443, "proxyUsername": "fixture", "proxyPassword": "", "tenantName": "", "forceProxy": 1, "availableStatus": 0]],
                "number": 0, "size": 10, "totalElements": 2, "totalPages": 1])
        case "/tenants/listParentTenants":
            body = json([["id": 1, "tenancyName": "Preview Tokyo", "region": "ap-tokyo-1"]])
        case "/tenants/listRegions":
            body = json([["id": 1, "tenancyName": "Preview Tokyo", "region": "ap-tokyo-1"],
                         ["id": 2, "tenancyName": "Preview Osaka", "region": "ap-osaka-1"]])
        case "/tenants/regionList/json":
            body = json([["id": 1, "idStr": "1", "tenancyName": "Preview Tokyo", "region": "ap-tokyo-1",
                          "permissionMode": "managed-v1", "permissionsJson": "[\"BASIC_READ\",\"COST_READ\"]"]])
        case "/api/oci/budgets/overview":
            body = success(["summary": ["totalBudgetAmount": 120, "totalActualSpend": 24, "totalForecastedSpend": 36, "alertRuleCount": 1],
                            "budgets": [["id": "demo-budget", "displayName": "Sandbox · monthly", "amount": 120, "actualSpend": 24, "forecastedSpend": 36, "status": "ACTIVE"]]])
        case "/api/oci/network/overview":
            body = success(["summary": ["vcnCount": 1, "subnetCount": 2, "gatewayCount": 1, "publicIpCount": 0],
                            "vcns": [["id": "demo-network", "displayName": "Sandbox network", "cidrBlock": "192.0.2.0/24", "lifecycleState": "AVAILABLE"]],
                            "publicIps": [], "canManage": false])
        case "/cost/billing/invoices":
            body = success(["summary": ["totalInvoices": 1, "totalAmount": 24, "totalDue": 0, "paidCount": 1, "currencyCode": "USD"],
                            "invoices": [["internalInvoiceId": "demo-invoice", "invoiceNumber": "SAMPLE-001", "invoiceStatus": "PAID", "invoiceAmount": 24, "currencyCode": "USD"]]])
        case "/api/dashboard/business":
            let period = URLComponents(url: request.url!, resolvingAgainstBaseURL: false)?.queryItems?.first(where: { $0.name == "days" })?.value ?? "7"
            let count = period == "30" ? 30 : 7
            let date = DateFormatter()
            date.locale = Locale(identifier: "en_US_POSIX")
            date.timeZone = TimeZone(secondsFromGMT: 0)
            date.dateFormat = "yyyy-MM-dd"
            let end = date.date(from: "2026-12-07")!
            let start = end.addingTimeInterval(-86400 * Double(count - 1))
            func activity(_ offset: Int) -> [String: Any] {
                var success = 0, failed = 0
                let rows: [[String: Any]] = (0..<count).map { index in
                    let hits = (index + offset) % 4, failures = (index + offset) % 5 == 0 ? 1 : 0
                    success += hits; failed += failures
                    return ["date": date.string(from: start.addingTimeInterval(86400 * Double(index))),
                            "success": hits, "failed": failures, "unknown": 0]
                }
                return ["total": success + failed, "success": success, "failed": failed, "unknown": 0, "daily": rows]
            }
            func bucket(_ key: String, _ label: String, _ value: Int) -> [String: Any] {
                ["key": key, "label": label, "count": value]
            }
            body = success(["days": count, "startDate": date.string(from: start), "endDate": date.string(from: end),
                            "timeZone": "UTC", "generatedAt": Int64(end.timeIntervalSince1970 * 1000) + 86_399_000,
                            "accounts": 2, "instances": 4, "regions": 2, "ocpus": 8, "memoryGiB": 16, "bootVolumeGiB": 120,
                            "knownCpuInstances": 4, "knownMemoryInstances": 4, "knownVolumeInstances": 4,
                            "accountStates": [bucket("active", "Active", 2)],
                            "instanceStates": [bucket("running", "Running", 3), bucket("stopped", "Stopped", 1)],
                            "architectures": [bucket("arm", "Arm", 3), bucket("x86", "x86", 1)],
                            "monitoring": [bucket("online", "Online", 3), bucket("uninstalled", "Not installed", 1)],
                            "regionRanking": [bucket("ap-tokyo-1", "Tokyo", 2), bucket("ap-osaka-1", "Osaka", 2)],
                            "tenantRanking": [bucket("1", "Preview Tokyo", 2), bucket("2", "Preview Singapore", 2)],
                            "operations": activity(0), "email": activity(2),
                            "launch": ["totalApiCalls": 4, "totalBootInstances": 2, "totalAttempts": 4, "successfulAttempts": 2, "successRate": 50, "failCounts": 2]])
        case "/api/system/apiTokenConfigs": body = json(["success": true, "data": tokenMetadata])
        case "/api/system/apiTokenMaterial":
            precondition(request.url?.query == "revision=" + revision)
            body = json(["success": true, "data": ["metadata": tokenMetadata, "tokenValue": "fixture-token-value"]])
        case "/api/system/generateApiToken":
            precondition(request.value(forHTTPHeaderField: "If-Match") == revision)
            precondition(request.httpMethod == "POST")
            if request.url?.host == "rejected.invalid" {
                status = 409
                body = json(["success": false, "errorKey": "conflict", "writeAttempted": false])
            } else if request.url?.host == "unknown.invalid" {
                body = json(["success": true, "data": [:]])
            } else { body = json(["success": true, "data": ["metadata": tokenMetadata, "tokenValue": "fixture-token-value"]]) }
        case "/api/memos": body = json(memoRows)
        case "/api/memos/1": body = json(["memo": memoRows[0], "revision": revision])
        case "/api/mfa/entries":
            body = json(["success": true, "data": [
                ["id": "1", "keyName": "开发账号", "issuer": "GitHub", "createTime": "2026-09-18 09:30:00", "revision": revision],
                ["id": "2", "keyName": "云平台", "issuer": "Oracle", "createTime": "2026-09-19 09:30:00", "revision": revision]]])
        case "/api/mfa/codes":
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            body = json(["success": true, "serverTime": now, "expiresAt": now + 25000, "items": [
                ["id": "1", "code": "123456"], ["id": "2", "code": "654321"]]])
        case "/resource/my-regions":
            body = success(["hasRecords": [["region": "ap-tokyo-1"], ["region": "us-ashburn-1"]]])
        case "/api/audit-logs":
            body = json(["success": true, "code": 200, "data": ["content": [
                ["id": 1, "username": "Preview", "title": "查看区域", "method": "GET", "requestUri": "/resource/my-regions", "ip": "127.0.0.1", "location": "本地", "responseStatus": 200, "status": 1, "costTime": 35, "createTime": "2026-09-19T09:30:00"],
                ["id": 2, "username": "Preview", "title": "读取备份", "method": "GET", "requestUri": "/api/memos", "ip": "127.0.0.1", "location": "本地", "responseStatus": 500, "status": 0, "costTime": 18, "errorMsg": "模拟读取失败", "createTime": "2026-09-19T09:20:00"]],
                "totalElements": 2, "totalPages": 1]])
        case "/api/system/settings/login-tenancy-status":
            body = success(["configured": true])
        case "/api/vault/status", "/api/settings/vault/status":
            body = json(["enabled": false, "sealed": false, "transitioning": false, "encryptedFiles": 0, "plaintextFiles": 3, "h2Encrypted": false])
        case "/api/settings/ip-whitelist/summary":
            body = success(["enabled": true, "effectiveEnabled": false, "emergencyBypass": true, "ruleCount": 1])
        case "/api/settings/ip-whitelist/status":
            body = success(["enabled": true, "effectiveEnabled": false, "emergencyBypass": true, "allowLoopback": false,
                            "entries": [["id": "sample-rule", "cidr": "192.0.2.0/28", "remark": "Documentation network"]],
                            "maxEntries": 128, "currentClientIp": "192.0.2.7", "currentIpAllowed": true])
        case "/api/settings/ip-whitelist/test":
            precondition(request.httpMethod == "POST")
            body = success(["allowed": true])
        case "/api/system/securitySettingsConfigs":
            precondition(request.url?.query == "redacted=true")
            body = json(["success": true, "data": [
                "currentUsername": "Preview", "siteLogoName": "OCI-START", "loginTenancyName": "fixture-account",
                "github": ["enabled": false, "hasClientSecret": true],
                "google": ["enabled": false, "hasClientSecret": false],
                "mfa": ["enabled": true, "hasSecretKey": true, "issuer": "OCI-START"],
                "turnstile": ["enabled": false, "hasSecretKey": false]]])
        case "/api/system/notifyConfigs":
            precondition(request.url?.query == "redacted=true")
            body = json(["success": true, "data": [
                "serverTimeZone": "Asia/Shanghai",
                "task": ["enabled": true, "executeHour": 9, "enableAccountCheck": true, "enableBootLog": true, "enableCostCheck": false],
                "telegram": ["enabled": true, "hasBotToken": true, "chatId": "123456", "chatName": "运维通知"],
                "proxy": ["enabled": false, "type": "HTTP", "host": "127.0.0.1", "port": 7890, "hasPassword": false],
                "bark": ["enabled": false, "hasDeviceKey": false],
                "dingTalk": ["enabled": false, "hasWebhook": false, "hasSecret": false],
                "feishu": ["enabled": false, "hasWebhook": false, "hasSecret": false]]])
        case "/api/userInfo": body = #"{"success":true,"data":{"username":"Preview"}}"#
        case "/sysMessage/countUnread": body = #"{"success":true,"data":0}"#
        default:
            client?.urlProtocol(self, didFailWithError: NSError(domain: NSURLErrorDomain, code: NSURLErrorNotConnectedToInternet))
            return
        }
        let response = HTTPURLResponse(url: request.url!, statusCode: status, httpVersion: nil, headerFields: ["Content-Type":"application/json"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: Data(body.utf8))
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}


extension URLSessionConfiguration {
    @objc class func previewConfiguration() -> URLSessionConfiguration {
        let config = previewConfiguration()
        config.protocolClasses = [PreviewProtocol.self]
        config.urlCache = nil
        config.httpCookieStorage = nil
        return config
    }
}
let originalFactory = class_getClassMethod(URLSessionConfiguration.self, NSSelectorFromString("defaultSessionConfiguration"))!
let previewFactory = class_getClassMethod(URLSessionConfiguration.self, #selector(URLSessionConfiguration.previewConfiguration))!
method_exchangeImplementations(originalFactory, previewFactory)

UserDefaults.standard.setVolatileDomain([
    "appAppearance": "light", "deploymentMode": "remote", "deploymentModeChosen": false,
    "serverURL": "https://oci-mac-preview.invalid", "remoteServerURL": "https://oci-mac-preview.invalid",
    "lastUsername": "Preview", "cloudProvider": 1, "sidebarCollapsed": false,
    "appLocale": "zh_CN"
], forName: UserDefaults.argumentDomain)
URLProtocol.registerClass(PreviewProtocol.self)
Task { @MainActor in fputs("MainActor preview task reached\n", stderr) }
let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let appearance = AppearanceController.shared
let session = AppSession.shared
let navigation = NavigationState.shared
let offscreenQA = ProcessInfo.processInfo.environment["OCI_OFFSCREEN_QA"] == "1"
let window = NSWindow(contentRect: NSRect(x: 40, y: 40, width: 1280, height: 800), styleMask: [.titled, .resizable], backing: .buffered, defer: false)
if offscreenQA {
    window.alphaValue = 0
    window.ignoresMouseEvents = true
    window.animationBehavior = .none
}
window.isReleasedWhenClosed = false
window.isExcludedFromWindowsMenu = true
let fixtureOriginalWindowLevel = window.level
window.level = .normal
let shell = MainShellViewController(session: session, navigation: navigation, appearance: appearance)
let container = NSView(frame: NSRect(x: 0, y: 0, width: 1280, height: 800))
window.contentView = container
shell.view.frame = container.bounds
shell.view.autoresizingMask = [.width, .height]
container.addSubview(shell.view)
if !offscreenQA { window.orderFront(nil) }

let output = ProcessInfo.processInfo.environment["OCI_CAPTURE_DIR"] ?? "/private/tmp/oci-mac-web-qa/shots"
try FileManager.default.createDirectory(atPath: output, withIntermediateDirectories: true)
let allScenarios: [(String, NavID, Bool, Bool, CGFloat)] = [
    ("workspace-health", .healthGuard, false, false, 1280),
    ("workspace-network", .network, false, false, 1280),
    ("workspace-invoices", .invoices, false, false, 1280),
    ("api-docs-light", .apiDocs, false, false, 1280),
    ("tenants-light", .tenants, false, false, 1280),
    ("tenants-dark", .tenants, true, false, 1280),
    ("tenants-narrow", .tenants, false, false, 960),
    ("proxy-narrow", .proxyConfig, false, false, 960),
    ("settings-light", .settings, false, false, 1280),
    ("settings-tenancy", .settings, false, false, 1280),
    ("settings-vault", .settings, false, false, 1280),
    ("settings-ipWhitelist", .settings, false, false, 1280),
    ("dashboard-light", .dashboard, false, false, 1280),
    ("instances-compact", .instances, false, true, 960),
    ("workspace-boot", .boot, false, false, 1280),
    ("regions-light", .regions, false, false, 1280),
    ("regions-dark", .regions, true, false, 1280),
    ("regions-narrow", .regions, false, true, 960),
    ("regions-english-narrow", .regions, false, false, 960),
    ("memo-light", .memo, false, false, 1280),
    ("memo-dark", .memo, true, false, 1280),
    ("mfa-light", .mfa, false, false, 1280),
    ("mfa-narrow", .mfa, true, true, 960),
    ("audit-light", .auditLogs, false, false, 1280),
    ("notify-light", .notify, false, false, 1280),
    ("tokens-light", .apiTokens, false, false, 1280),
    ("tokens-dark", .apiTokens, true, false, 1280),
    ("migration-light", .migration, false, false, 1280),
    ("resources-unavailable", .vpsList, false, true, 960)
]
// Optional bounded rerun after a layout-only edit; all HTTP remains intercepted.
let layoutOnly = ProcessInfo.processInfo.environment["OCI_LAYOUT_QA_ONLY"] == "1"
let customScenarios = ProcessInfo.processInfo.environment["OCI_SCENARIOS"]?.components(separatedBy: ",").map { $0.trimmingCharacters(in: .whitespaces) }
let captureAllPages = offscreenQA && ProcessInfo.processInfo.environment["OCI_OFFSCREEN_ALL_PAGES"] == "1"
let additionalPages: [(String, NavID, Bool, Bool, CGFloat)] = captureAllPages ?
    NavID.allCases.filter { page in
        !allScenarios.contains { $0.1 == page } && page.rawValue != "securityOnboarding"
    }.map { ("page-" + $0.rawValue, $0, false, false, 1280) } : []
let scenarios = (allScenarios + additionalPages).filter { scenario in
    if captureAllPages { return true }
    if let requested = customScenarios { return requested.contains(scenario.0) }
    return !layoutOnly || ["tenants-narrow", "proxy-narrow", "regions-english-narrow"].contains(scenario.0)
}
var index = 0
var validationFailures: [String] = []
func snapshot(_ name: String) {
    container.layoutSubtreeIfNeeded()
    container.displayIfNeeded()
    guard let bitmap = container.bitmapImageRepForCachingDisplay(in: container.bounds) else { fatalError("No bitmap") }
    container.cacheDisplay(in: container.bounds, to: bitmap)
    guard let data = bitmap.representation(using: .png, properties: [:]) else { fatalError("No PNG") }
    try! data.write(to: URL(fileURLWithPath: output).appendingPathComponent("\(name).png"))
    print("Captured \(name) \(bitmap.pixelsWide)x\(bitmap.pixelsHigh)")
}
/// Inspect the exact PNG saved by snapshot. Display profiles on Big Sur shift RGB
/// components slightly, so check the three distinct hues and both band boundaries.
func hasCenteredLoginCard(_ name: String, width: CGFloat, dark: Bool) -> Bool {
    let url = URL(fileURLWithPath: output).appendingPathComponent(name + ".png")
    guard let data = try? Data(contentsOf: url), let bitmap = NSBitmapImageRep(data: data) else { return false }
    let scale = CGFloat(bitmap.pixelsWide) / width
    let cardWidth = min(448, width - 40), left = (width - cardWidth) / 2
    let offsets: [CGFloat] = [0.06, 0.62, 0.66, 0.86, 0.90, 0.96]
    let xs = offsets.map { Int((left + cardWidth * $0) * scale) }
    func tone(_ color: NSColor) -> Int {
        let r = color.redComponent, g = color.greenComponent, b = color.blueComponent
        if abs(r - b) < 0.10 && (dark ? min(r, g, b) > 0.76 : max(r, g, b) < 0.34) { return 1 }
        if b > r + 0.20 && g > r + 0.15 && b > g { return 2 }
        if r > g + 0.20 && r > b + 0.20 { return 3 }
        return 0
    }
    let expected = [1, 1, 2, 2, 3, 3]
    for y in 0..<bitmap.pixelsHigh {
        var matched = true
        for (x, target) in zip(xs, expected) {
            guard let color = bitmap.colorAt(x: x, y: y)?.usingColorSpace(.sRGB), tone(color) == target else {
                matched = false; break
            }
        }
        if matched { return true }
    }
    return false
}

@MainActor
func next() {
    guard index < scenarios.count else {
        tableFixtureTrace("all list scenarios complete; removing shell before login")
        shell.view.removeFromSuperview()
        tableFixtureTrace("shell removed; creating login hosting view")
        let login = NSHostingView(rootView: LoginView().environmentObject(session).environmentObject(BackendController.shared).environmentObject(appearance))
        tableFixtureTrace("login hosting view created; resizing window")
        window.setContentSize(NSSize(width: 1280, height: 800))
        login.frame = container.bounds
        login.autoresizingMask = [.width, .height]
        container.addSubview(login)
        tableFixtureTrace("login hosting view mounted")
        appearance.mode = .light
        tableFixtureTrace("login light appearance applied; scheduling verification after 2 seconds")
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) {
            snapshot("login-light")
            if !hasCenteredLoginCard("login-light", width: container.bounds.width, dark: false) {
                validationFailures.append("The light sign-in card is missing or off center.")
            }
            appearance.mode = .dark
            DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
                snapshot("login-dark")
                if !hasCenteredLoginCard("login-dark", width: container.bounds.width, dark: true) {
                    validationFailures.append("The dark sign-in card is missing or off center.")
                }
                login.removeFromSuperview()
                if layoutOnly { finishFixture() } else { captureForm(0) }
            }
        }
        return
    }
    let scenario = scenarios[index]
    var preferences = UserDefaults.standard.volatileDomain(forName: UserDefaults.argumentDomain)
    preferences["appLocale"] = scenario.0.contains("english") ? "en_US" : "zh_CN"
    UserDefaults.standard.setVolatileDomain(preferences, forName: UserDefaults.argumentDomain)
    NotificationCenter.default.post(name: UserDefaults.didChangeNotification, object: UserDefaults.standard)
    appearance.mode = scenario.2 ? .dark : .light
    navigation.sidebarCollapsed = scenario.3
    window.setContentSize(NSSize(width: scenario.4, height: scenario.4 == 960 ? 640 : 800))
    let page = scenario.1
    session.setCloudProvider(NavigationCatalog.item(for: page)?.cloudTypes?.first ?? 1)
    if scenario.0.hasPrefix("settings-"), let step = SecurityProtectionStep(rawValue: String(scenario.0.dropFirst("settings-".count))) {
        navigation.openSecurityStep(step)
    } else if page == .instanceDetail {
        navigation.openInstanceDetail(tenantID: "1", instanceID: "501")
    } else if scenario.0.hasPrefix("workspace-") || (scenario.0.hasPrefix("page-") &&
        (ConsoleNavigation.account.contains { $0.pages.contains(page) } || page == .tenantCreateBoot)) {
        navigation.openWorkspace(.init(parentTenantId: "1", regionTenantId: "1"), destination: scenario.1)
    } else {
        navigation.openWorkspace(nil, destination: scenario.1)
    }
    DispatchQueue.main.asyncAfter(deadline: .now() + (captureAllPages ? 0.85 : 4)) {
        Task { @MainActor in
            if !offscreenQA && scenario.0 == "tenants-narrow" {
                do { try await verifyTenantFixedActions(in: container) }
                catch {
                    let failure = "fixed table actions: \(error.localizedDescription)"
                    validationFailures.append(failure)
                    fputs("FAIL: \(failure)\n", stderr)
                }
            }
            if !offscreenQA && (scenario.0 == "proxy-narrow" || scenario.0 == "regions-english-narrow") {
                do {
                    if scenario.0 == "proxy-narrow" {
                        try await verifyBusinessTable(in: container, name: scenario.0, firstHeader: "名称", lastHeader: "操作",
                            headers: ["名称", "类型", "地址", "端口", "用户名", "密码", "租户", "强制", "连通状态", "操作"],
                            capture: { snapshot(scenario.0 + "-last-column") })
                    } else {
                        try verifyRegionHeaders(in: container)
                    }
                } catch {
                    let failure = "\(scenario.0) table layout: \(error.localizedDescription)"
                    validationFailures.append(failure)
                    fputs("FAIL: \(failure)\n", stderr)
                }
            }
            snapshot(scenario.0)
            index += 1
            next()
        }
    }
}

struct PreviewLogin: View {
    @ObservedObject var model: LoginFormModel
    @ObservedObject var appearance: AppearanceController
    var body: some View {
        let dark = appearance.isShellDark
        LoginRightPanel(model: model, dark: dark, backend: BackendController.shared,
            onLogin: {}, onRegister: {}, onSendCode: {}, onOAuth: { _ in })
            .environmentObject(appearance)
            .environmentObject(AppSession.shared)
    }
}
let formModel = LoginFormModel()
var formHost: NSHostingView<PreviewLogin>?
func finishFixture() {
    window.level = fixtureOriginalWindowLevel
    print("PASS: native fixture captures finished")
    if !validationFailures.isEmpty {
        validationFailures.forEach { print("FAIL: " + $0) }
        print("FAIL: \(validationFailures.count) validation check(s) failed")
    }
    exit(validationFailures.isEmpty ? 0 : 1)
}
func captureForm(_ step: Int) {
    guard step < 6 else {
        finishFixture()
        return
    }
    if step == 0 {
        formModel.modeActivated = true
        formModel.deploymentMode = .remote
        formModel.hasPersistedChoice = true
        formModel.serverURL = "https://oci-mac-preview.invalid"
        formModel.metaLoadedURL = formModel.serverURL
        formModel.allowRegister = true
        formModel.githubEnabled = true
        formModel.googleEnabled = true
        formModel.username = "preview"
        formModel.messageEnabled = true
        formModel.mfaEnabled = true
        let host = NSHostingView(rootView: PreviewLogin(model: formModel, appearance: appearance))
        host.frame = container.bounds
        host.autoresizingMask = [.width, .height]
        container.addSubview(host)
        formHost = host
    }
    let names = ["login-form-light", "login-form-dark-mfa", "register-english", "login-local-waiting",
                 "login-tenancy-gate", "login-verified-tenancy"]
    appearance.mode = step == 1 ? .dark : .light
    formModel.locale = step == 2 ? .enUS : .zhCN
    formModel.tab = step == 2 ? .register : .login
    formModel.verifyMethod = step == 1 ? .mfa : .message
    formModel.deploymentMode = step == 3 ? .local : .remote
    formModel.serverURL = step == 3 ? AppSession.localDefaultURL : "https://oci-mac-preview.invalid"
    formModel.allowRegister = step < 4
    formModel.tenancyGateEnabled = step >= 4
    formModel.tenancyVerified = step == 5
    formModel.verifiedTenancyName = step == 5 ? "fixture-account" : ""
    if step == 2 { window.setContentSize(NSSize(width: 960, height: 640)) }
    else { window.setContentSize(NSSize(width: 1280, height: 800)) }
    func resetFormScroll(_ view: NSView) {
        if let scroll = view as? NSScrollView, let document = scroll.documentView {
            let top = document.isFlipped ? 0 : max(0, document.bounds.height - scroll.contentView.bounds.height)
            scroll.contentView.scroll(to: NSPoint(x: 0, y: top))
            scroll.reflectScrolledClipView(scroll.contentView)
        }
        view.subviews.forEach(resetFormScroll)
    }
    resetFormScroll(container)
    DispatchQueue.main.asyncAfter(deadline: .now() + 1) {
        snapshot(names[step])
        if step <= 2 {
            func scrollForms(_ view: NSView) {
                if let scroll = view as? NSScrollView, let document = scroll.documentView {
                    let bottom = max(0, document.bounds.height - scroll.contentView.bounds.height)
                    scroll.contentView.scroll(to: NSPoint(x: 0, y: document.isFlipped ? bottom : 0))
                    scroll.reflectScrolledClipView(scroll.contentView)
                }
                view.subviews.forEach(scrollForms)
            }
            scrollForms(container)
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) {
                snapshot(names[step] + "-bottom")
                captureForm(step + 1)
            }
        } else { captureForm(step + 1) }
    }
}

@MainActor
func verifyContracts() async throws {
    precondition(AppSession.normalize("https://") == "https://")
    precondition(AppSession.normalize("https:") == "https://")
    precondition(AppSession.normalize("https://example.invalid/tenants") == "https://example.invalid")
    let login = LoginFormModel()
    precondition(!login.modeActivated && !login.canAttemptLogin(backendReady: true))
    login.modeActivated = true; login.deploymentMode = .remote
    precondition(!login.canAttemptLogin(backendReady: true))
    let fixtureOrigin = "https://oci-mac-preview.invalid"
    login.serverURL = fixtureOrigin
    login.metaLoadedURL = fixtureOrigin
    precondition(login.isRemoteServer && login.canAttemptLogin(backendReady: true))
    let initial = try await APIClient.shared.fetchLoginPageMeta(baseURL: fixtureOrigin)
    precondition(initial.tenancyGateEnabled && !initial.tenancyVerified && initial.factors?.mfaEnabled == false)
    login.tenancyGateEnabled = true
    precondition(login.needsTenancy && !login.canAttemptLogin(backendReady: true))
    try await APIClient.shared.verifyLoginTenancy(baseURL: fixtureOrigin, name: "fixture-account")
    let verified = try await APIClient.shared.fetchLoginPageMeta(baseURL: fixtureOrigin)
    precondition(verified.tenancyVerified && verified.verifiedTenancyName == "fixture-account" && verified.factors?.mfaEnabled == true)
    login.tenancyVerified = verified.tenancyVerified
    precondition(!login.needsTenancy && login.canAttemptLogin(backendReady: true))
    try await APIClient.shared.resetLoginTenancy(baseURL: fixtureOrigin)
    let cleared = try await APIClient.shared.fetchLoginPageMeta(baseURL: fixtureOrigin)
    precondition(!cleared.tenancyVerified)
    let protection = ProtectionService(baseURL: fixtureOrigin)
    let gateOn = try await protection.loginGateConfigured(), vault = try await protection.vaultStatus(detailed: true)
    let effective = try await protection.effectiveAllowlist(), whitelist = try await protection.allowlist()
    precondition(gateOn && !vault.enabled && vault.plaintextFiles == 3)
    precondition(!effective && whitelist.enabled && whitelist.emergencyBypass && whitelist.entries.first?.id == "sample-rule")
    precondition(AllowlistRule.valid("2001:db8::/32") && AllowlistRule.valid("192.0.2.1", prefixes: false))
    precondition(!AllowlistRule.valid("0.0.0.0/0") && !AllowlistRule.valid("::ffff:192.0.2.1/95"))
    precondition(!SecurityProtectionStep.accountConfigured("ＡＤＭＩＮ01") && SecurityProtectionStep.accountConfigured("fixture-operator"))
    let allowed = try await protection.matches(ip: "192.0.2.7", loopback: false, rules: whitelist.entries)
    precondition(allowed)
    // Public key generated solely for this synthetic encryption contract.
    let publicKey = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAptuiG86d+CvVwWeeRF4+A03tZZDvPEC7RrIjtC9m8zSLpzvT0ZvJ13O287YTLJbDDUiHo4VT+w/E4z3dTHde/N6Zd0ZFzW3npfT+ywTNpsLeDJmTrVF77tVtcFYvaeDRSiyRIMlnf4LB8uP+yG2//OlhM9a/fTyS4LfXk20hB7N/U1y+xns547IjeVN5+23AbmI0F8VO6y5D5yq9kP4z+JIFmEORfF3Gt+V8GK5LiCfg7KYpmFdvjiaP9pvWYerU1779PmiZHrWe3JQN/f0oRQ0uH7NSgFvs/208WSNN+glP7vbaHvSBZo7J2sCt+9HYvfFW6X4GbX8slg1NDb9BFwIDAQAB"
    let encrypted = try ProtectionService.vaultPayload(.rotate, publicKey: publicKey, current: "fixture-current-A1", new: "fixture-new-B2")
    precondition(Set(encrypted.keys) == Set(["encryptedCurrentSecret", "encryptedNewMasterPassword"]))
    for item in encrypted.values {
        guard let text = item as? String, let cipher = Data(base64Encoded: text), cipher.count == 256 else { throw APIError.invalidResponse }
    }
    do {
        _ = try ProtectionService.vaultPayload(.enable, publicKey: nil, current: "", new: "fixture-new-B2")
        fatalError("Vault accepted data without the server's public key")
    } catch APIError.serverMessage { }
    let service = InstancesService(baseURL: fixtureOrigin)
    let accounts = try await service.listParentTenants()
    let accountRegions = try await service.listRegions(parentId: "1")
    precondition(accounts.map(\.id) == ["1"] && accountRegions.map(\.id) == ["1", "2"])
    let sample: RedwoodRecord = ["permissionMode": "managed-v1", "permissionsJson": "[\"BASIC_READ\",\"COST_READ\"]"]
    precondition(ManagedTenantAccess.allows("COST_READ", context: sample))
    precondition(!ManagedTenantAccess.allows("REGION_SUBSCRIBE", context: sample))
    precondition(!ManagedTenantAccess.allows("BASIC_READ", context: ["permissionMode": "managed-v1", "permissionsJson": "broken"]))
    precondition(ManagedTenantAccess.allows("BASIC_READ", context: [:]))
    let instances = try await service.list(page: 0, size: 10, tenantId: nil)
    precondition(instances.content.map(\.state) == ["RUNNING", "STOPPED"])
    let groups = try await BootService(baseURL: fixtureOrigin).list(page: 0, size: 10, tenantId: "1")
    let polling = groups.content.last!
    precondition(polling.taskType == "RESIZE" && polling.targetInstanceDetailId == "502")
    let taskVM = BootViewModel()
    precondition(!BootActionPanel.actions(for: polling, model: taskVM).contains { ["add", "clone"].contains($0.id) })
    let navigation = NavigationState.shared
    navigation.setWorkspaceScope(.init(parentTenantId: "1", regionTenantId: ""))
    precondition(navigation.workspaceScope?.effectiveTenantId == "1")
    navigation.setWorkspaceScope(.init(parentTenantId: "1", regionTenantId: "2"))
    precondition(navigation.workspaceScope?.effectiveTenantId == "2")
    navigation.clearWorkspace()
    precondition(navigation.workspaceScope == nil)
    login.deploymentMode = .local
    precondition(login.isLocalActivated && !login.canAttemptLogin(backendReady: false))
    do {
        _ = try await APIClient.shared.performLogin(baseURL: "https://oci-mac-preview.invalid", username: "Fixture", password: "Fixture", verificationCode: nil, mfaCode: nil)
        fatalError("Invalid password accepted")
    } catch APIError.serverMessage(let message) { precondition(message == "fixture password rejected") }
    let parsed = try ApiTokensJSON.state(tokenMetadata)
    precondition(parsed.hasToken && parsed.form.expirationDays == 30)
    do { _ = try ApiTokensJSON.state([:]); fatalError("Incomplete metadata accepted") }
    catch is ApiTokenFailure {}
    let token = try await ApiTokensService(baseURL: "https://oci-mac-preview.invalid").material(revision: revision)
    precondition(token.metadata.revision == revision && !token.tokenValue.isEmpty)
    let form = ApiTokenForm(tokenName: "Fixture", expirationDays: 7, description: "")
    _ = try await ApiTokensService(baseURL: "https://oci-mac-preview.invalid").generate(form, revision: revision)
    do { _ = try await ApiTokensService(baseURL: "https://rejected.invalid").generate(form, revision: revision); fatalError("Conflict accepted") }
    catch let error as ApiTokenFailure { precondition(!error.writeAttempted && error.key == "conflict") }
    do { _ = try await ApiTokensService(baseURL: "https://unknown.invalid").generate(form, revision: revision); fatalError("Missing receipt accepted") }
    catch let error as ApiTokenFailure { precondition(error.writeAttempted) }
    let memo = try await MemoService(baseURL: "https://oci-mac-preview.invalid").get(id: 1)
    precondition(memo.revision == revision && memo.htmlContent?.contains("<strong>") == true)
    let mfa = try await MfaBackupService(baseURL: "https://oci-mac-preview.invalid").listKeys()
    precondition(mfa.count == 2 && mfa[0].revision == revision)
    let regions = RegionsViewModel()
    await regions.refresh()
    precondition(regions.mineLoaded && regions.mineCount == 2)
    precondition(Set(regions.mapRows.map(\.regionCode)) == Set(["ap-tokyo-1", "us-ashburn-1"]))
    let codes = try await MfaBackupService(baseURL: "https://oci-mac-preview.invalid").codes(ids: mfa.map(\.id))
    precondition(codes.codes.count == 2 && codes.validFor > 0 && codes.validFor <= 25)
    let goodReceipt = json(["success": true, "formatVersion": 2, "importedRows": 2, "preservedRows": 1,
                           "tables": [["table": "tenant", "importedRows": 2, "preservedRows": 1]]])
    let receipt = try MigrationJSON.parseReceipt(Data(goodReceipt.utf8), status: 200)
    precondition(receipt.importedRows == 2 && receipt.preservedRows == 1)
    do { _ = try MigrationJSON.parseReceipt(Data("{\"success\":true}".utf8), status: 200); fatalError("Incomplete migration receipt accepted") }
    catch let error as MigrationFailure { precondition(error.outcome == .unknown) }
    print("PASS: login mode gates, token conditional writes and unknown receipts, guarded note HTML, linked region map, MFA expiry, migration receipts")
    for check in try consoleOfflineChecks() { print("PASS: console: \(check)") }
    for check in try await TerminalFixture.run() { print("PASS: \(check)") }
}
Task { @MainActor in
    // The standalone table fixture owns the screen while it runs.
    window.orderOut(nil)
    do { if !layoutOnly && !offscreenQA { try await verifySharedTableLayout(captureDirectory: output) } }
    catch {
        let failure = "shared table layout: \(error.localizedDescription)"
        validationFailures.append(failure)
        fputs("FAIL: \(failure)\n", stderr)
    }
    if !offscreenQA { window.orderFront(nil) }
    do { if !layoutOnly { try await verifyContracts() } }
    catch {
        let failure = "fixture contract check: \(error)"
        validationFailures.append(failure)
        fputs("FAIL: \(failure)\n", stderr)
    }
    next()
}
app.run()
