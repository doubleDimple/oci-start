import Foundation
import Combine

/// Cross-page tenant filter when jumping from 租户详情 → 实例列表 / 开机管理.
struct PendingTenantListFilter: Equatable {
    var parentTenantId: String
    var regionTenantId: String

    var effectiveTenantId: String {
        regionTenantId.isEmpty ? parentTenantId : regionTenantId
    }
}

/// Touched from AppKit + SwiftUI; create/use on main thread only (not type-isolated,
/// avoids AppDelegate property-init MainActor deadlock on Big Sur).
final class NavigationState: ObservableObject {
    static let shared = NavigationState()

    /// Fires after `selected` changes (for AppKit hosts).
    let selectionDidChange = PassthroughSubject<NavID, Never>()
    let reloadSelection = PassthroughSubject<NavID, Never>()

    @Published var selected: NavID = .dashboard {
        didSet {
            guard selected != oldValue else { return }
            selectionDidChange.send(selected)
            // Keep the parent section open for the selected page
            if let section = NavigationCatalog.section(for: selected) {
                expandedSection = section
            }
        }
    }
    @Published var searchText: String = ""
    /// Shared, in-memory account/region for the current signed-in workspace.
    @Published private(set) var workspaceScope: PendingTenantListFilter?

    func setWorkspaceScope(_ scope: PendingTenantListFilter?) {
        guard workspaceScope != scope else { return }
        workspaceScope = scope
    }

    private(set) var detailTenantID: String?
    private(set) var detailInstanceID: String?

    func openInstanceDetail(tenantID: String, instanceID: String) {
        guard !tenantID.isEmpty, !instanceID.isEmpty, canLeaveCurrentPage() else { return }
        rememberLocation()
        detailTenantID = tenantID
        detailInstanceID = instanceID
        if selected == .instanceDetail {
            reloadSelection.send(.instanceDetail)
        } else {
            performSelection(.instanceDetail, record: false)
        }
    }

    @Published var fleetAccountCount: Int64?

    func clearWorkspace() {
        fleetAccountCount = nil
        pageHistory.removeAll()
        requestedSecurityStep = nil
        securityOnboardingVisible = false
        pendingScopeSelection = nil
        detailTenantID = nil
        detailInstanceID = nil
        setWorkspaceScope(nil)
        pendingInstancesFilter = nil
        pendingBootFilter = nil
        pendingAiChatTenantId = nil
    }

    func resetProvider(to landing: NavID) {
        clearWorkspace()
        performSelection(landing, record: false)
    }

    func openWorkspace(_ scope: PendingTenantListFilter?, destination: NavID) {
        guard canLeaveCurrentPage(), workspaceScope != scope || destination != selected else { return }
        rememberLocation()
        pendingInstancesFilter = nil
        pendingBootFilter = nil
        setWorkspaceScope(scope)
        if destination == selected {
            reloadSelection.send(destination)
        } else {
            performSelection(destination, record: false)
        }
    }
    /// Accordion: at most one first-level section expanded (nil = all collapsed).
    @Published var expandedSection: NavSection? = .service
    @Published var sidebarCollapsed: Bool {
        didSet { UserDefaults.standard.set(sidebarCollapsed, forKey: "sidebarCollapsed") }
    }

    /// Consumed once by InstancesViewModel on appear.
    private var pendingInstancesFilter: PendingTenantListFilter?
    /// Consumed once by BootViewModel on appear.
    private var pendingBootFilter: PendingTenantListFilter?
    /// 租户列表「AI」→ AI 对话页预选租户；由 AiChatViewModel 消费一次。
    private var pendingAiChatTenantId: Int64?
    /// 递增以通知已在 AI 对话页时再次切入（同页不重建 VC）。
    @Published private(set) var aiChatOpenToken: Int = 0

    private var leaveGuardOwner: UUID?
    private var leaveGuard: (() -> Bool)?
    private var backOwner: UUID?
    private var backAction: (() -> Void)?
    func setPageBack(owner: UUID, action: @escaping () -> Void) {
        backOwner = owner
        backAction = action
    }
    func removePageBack(owner: UUID) {
        if backOwner == owner { backOwner = nil; backAction = nil }
    }
    private var pendingScopeSelection: UUID?
    private struct Location {
        let page: NavID
        let scope: PendingTenantListFilter?
        let detailTenant: String?
        let detailInstance: String?
    }
    private var pageHistory: [Location] = []
    private func rememberLocation() {
        pageHistory.append(Location(page: selected, scope: workspaceScope, detailTenant: detailTenantID, detailInstance: detailInstanceID))
        if pageHistory.count > 64 { pageHistory.removeFirst() }
    }

    func setLeaveGuard(owner: UUID, _ check: @escaping () -> Bool) {
        leaveGuardOwner = owner
        leaveGuard = check
    }

    func removeLeaveGuard(owner: UUID) {
        guard leaveGuardOwner == owner else { return }
        leaveGuardOwner = nil
        leaveGuard = nil
    }

    func canLeaveCurrentPage() -> Bool { leaveGuard?() ?? true }

    private init() {
        sidebarCollapsed = UserDefaults.standard.bool(forKey: "sidebarCollapsed")
        // Open only the section of the default page
        expandedSection = NavigationCatalog.section(for: selected) ?? .service
    }

    @Published var securityOnboardingVisible = false
    @Published private(set) var requestedSecurityStep: SecurityProtectionStep?

    func openSecurityStep(_ step: SecurityProtectionStep) {
        guard canLeaveCurrentPage() else { return }
        requestedSecurityStep = step
        securityOnboardingVisible = false
        if selected != .settings { performSelection(.settings) }
    }

    func takeSecurityStep() -> SecurityProtectionStep? {
        let step = requestedSecurityStep
        requestedSecurityStep = nil
        return step
    }

    func select(_ nav: NavID) {
        if nav == .securityOnboarding {
            securityOnboardingVisible = true
            return
        }
        guard nav != selected, canLeaveCurrentPage() else { return }
        pendingScopeSelection = nil
        if workspaceScope == nil && ConsoleNavigation.requiresAccount.contains(nav) {
            let token = UUID()
            pendingScopeSelection = token
            let base = AppSession.shared.serverURL
            Task { @MainActor in
                do {
                    let parents = try await InstancesService(baseURL: base).listParentTenants()
                    guard self.pendingScopeSelection == token, AppSession.shared.isLoggedIn,
                          AppSession.shared.serverURL == base, self.canLeaveCurrentPage() else { return }
                    guard let account = parents.first else {
                        ToastCenter.shared.error(LanguageManager.shared.text("请先添加云账户", "Add a cloud account first"))
                        self.performSelection(.tenants)
                        return
                    }
                    self.openWorkspace(.init(parentTenantId: account.id, regionTenantId: account.id), destination: nav)
                } catch {
                    if self.pendingScopeSelection == token { ToastCenter.shared.error(error.localizedDescription) }
                }
            }
            return
        }
        performSelection(nav)
    }

    private func performSelection(_ nav: NavID, record: Bool = true) {
        pendingScopeSelection = nil
        if selected != nav && record { rememberLocation() }
        Task { @MainActor in FloatingMenuDismiss.all() }
        selected = nav
    }

    func goBack() {
        guard canLeaveCurrentPage() else { return }
        if let action = backAction { action(); return }
        if let back = pageHistory.popLast() {
            pendingScopeSelection = nil
            setWorkspaceScope(back.scope)
            detailTenantID = back.detailTenant
            detailInstanceID = back.detailInstance
            if selected == back.page { reloadSelection.send(back.page) }
            else { selected = back.page }
        } else {
            select(selected == .dashboard ? .tenants : .dashboard)
        }
    }

    /// 租户详情 → 实例列表（对齐 Web `/oci/list?tenantId=`）
    func openInstances(parentId: String, regionId: String) {
        guard canLeaveCurrentPage() else { return }
        pendingInstancesFilter = PendingTenantListFilter(
            parentTenantId: parentId,
            regionTenantId: regionId
        )
        setWorkspaceScope(pendingInstancesFilter)
        performSelection(.instances)
    }

    /// 租户详情 → 开机/抢机任务（对齐 Web `/boot/fullBootList?tenantId=`）
    func openBootTasks(parentId: String, regionId: String) {
        guard canLeaveCurrentPage() else { return }
        pendingBootFilter = PendingTenantListFilter(
            parentTenantId: parentId,
            regionTenantId: regionId
        )
        setWorkspaceScope(pendingBootFilter)
        performSelection(.boot)
    }

    func takePendingInstancesFilter() -> PendingTenantListFilter? {
        let f = pendingInstancesFilter
        pendingInstancesFilter = nil
        return f
    }

    func takePendingBootFilter() -> PendingTenantListFilter? {
        let f = pendingBootFilter
        pendingBootFilter = nil
        return f
    }

    /// 租户管理「AI」按钮 → 跳转 AI 对话整页并预选该租户（对齐 Web `/ai/chat?tenantId=`）
    func openAiChat(tenantId: Int64) {
        guard canLeaveCurrentPage() else { return }
        guard tenantId > 0 else {
            performSelection(.aiChat)
            return
        }
        pendingAiChatTenantId = tenantId
        aiChatOpenToken &+= 1
        performSelection(.aiChat)
    }

    func takePendingAiChatTenantId() -> Int64? {
        let id = pendingAiChatTenantId
        pendingAiChatTenantId = nil
        return id
    }

    /// Click first-level header: open this one and close others; click again to collapse.
    func toggleSection(_ section: NavSection) {
        if expandedSection == section {
            expandedSection = nil
        } else {
            expandedSection = section
        }
    }

    func isSectionExpanded(_ section: NavSection) -> Bool {
        expandedSection == section
    }
}
