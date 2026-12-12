import AppKit
import Combine
import SwiftUI

/// Detail pane: swaps child VC when NavigationState.selected changes.
/// Autoresizing only — no Auto Layout (avoids constraint loops with SwiftUI).
final class ContentHostViewController: NSViewController {
    private let session: AppSession
    private let navigation: NavigationState
    private var cancellables = Set<AnyCancellable>()
    private weak var currentChild: NSViewController?
    private var currentNav: NavID?
    private var routeBar: NSView?

    init(session: AppSession, navigation: NavigationState) {
        self.session = session
        self.navigation = navigation
        super.init(nibName: nil, bundle: nil)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func loadView() {
        let v = NSView(frame: NSRect(x: 0, y: 0, width: 800, height: 600))
        v.wantsLayer = true
        v.autoresizingMask = [.width, .height]
        view = v
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        let routes = NSHostingView(rootView: ConsoleRouteBar()
            .environmentObject(navigation).environmentObject(AppearanceController.shared))
        view.addSubview(routes)
        routeBar = routes

        navigation.selectionDidChange
            .receive(on: DispatchQueue.main)
            .sink { [weak self] nav in
                self?.replace(with: nav, force: false)
            }
            .store(in: &cancellables)

        navigation.reloadSelection
            .receive(on: DispatchQueue.main)
            .sink { [weak self] nav in self?.replace(with: nav, force: true) }
            .store(in: &cancellables)

        NotificationCenter.default.publisher(for: .ociReloadCurrentPage)
            .receive(on: DispatchQueue.main)
            .sink { [weak self] _ in
                guard let self = self, let nav = self.currentNav else { return }
                self.replace(with: nav, force: true)
            }
            .store(in: &cancellables)

        replace(with: navigation.selected, force: true)
    }

    override func viewDidLayout() {
        super.viewDidLayout()
        layoutContent()
    }

    private func layoutContent() {
        let bounds = view.bounds
        let height = min(40, bounds.height)
        routeBar?.frame = NSRect(x: 0, y: bounds.height - height, width: bounds.width, height: height)
        currentChild?.view.frame = NSRect(x: 0, y: 0, width: bounds.width, height: bounds.height - height)
    }

    private func replace(with nav: NavID, force: Bool) {
        if !force, nav == currentNav { return }
        currentNav = nav

        let child = FeatureRouter.makeViewController(for: nav, session: session, navigation: navigation)

        if let old = currentChild {
            old.view.removeFromSuperview()
            old.removeFromParent()
        }

        addChild(child)
        child.view.translatesAutoresizingMaskIntoConstraints = true
        child.view.autoresizingMask = [.width, .height]
        child.view.frame = view.bounds
        view.addSubview(child.view)
        currentChild = child
        layoutContent()

        view.window?.title = "OCI Start — \(NavigationCatalog.item(for: nav)?.title ?? nav.rawValue)"
    }
}

private struct ConsoleRouteBar: View {
    @EnvironmentObject private var navigation: NavigationState
    @EnvironmentObject private var appearance: AppearanceController
    @ObservedObject private var language = LanguageManager.shared
    private var dark: Bool { appearance.isDarkEffective }
    var body: some View {
        HStack(spacing: 12) {
            Button(action: { navigation.goBack() }) {
                Label(language.text("返回", "Back"), systemImage: "arrow.left").font(.system(size: 12))
            }.buttonStyle(PlainButtonStyle())
            Divider().frame(height: 18)
            if navigation.workspaceScope != nil && ConsoleNavigation.tenantTabs.contains(navigation.selected) {
                ScrollViewReader { reader in
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 14) {
                            ForEach(ConsoleNavigation.tenantTabs, id: \.self) { nav in
                                if let item = NavigationCatalog.item(for: nav) {
                                    Button(action: { navigation.select(nav) }) {
                                        Text(item.title).lineLimit(1).font(.system(size: 12, weight: nav == navigation.selected ? .semibold : .regular))
                                            .frame(height: 38)
                                            .overlay(Rectangle().fill(nav == navigation.selected ? AppTheme.brand(dark) : .clear).frame(height: 2), alignment: .bottom)
                                    }.id(nav).buttonStyle(PlainButtonStyle())
                                }
                            }
                        }
                    }
                    .onAppear { reader.scrollTo(navigation.selected, anchor: .center) }
                    .onChange(of: navigation.selected) { reader.scrollTo($0, anchor: .center) }
                }
            } else {
                Text(NavigationCatalog.item(for: navigation.selected).map { navigation.workspaceScope == nil ? $0.fleetTitle : $0.title } ?? "").font(.system(size: 13, weight: .semibold))
            }
            Spacer(minLength: 0)
        }.padding(.horizontal, 16).frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .leading)
        .foregroundColor(AppTheme.textPrimary(dark)).background(AppTheme.cardBg(dark))
        .overlay(Rectangle().fill(AppTheme.border(dark)).frame(height: 1), alignment: .bottom)
    }
}

private struct ConsolePageBack: ViewModifier {
    @State private var owner = UUID()
    let action: () -> Void
    func body(content: Content) -> some View {
        content.onAppear { NavigationState.shared.setPageBack(owner: owner, action: action) }
            .onDisappear { NavigationState.shared.removePageBack(owner: owner) }
    }
}

extension View {
    func consolePageBack(_ action: @escaping () -> Void) -> some View {
        modifier(ConsolePageBack(action: action))
    }
}

extension Notification.Name {
    static let ociReloadCurrentPage = Notification.Name("ociReloadCurrentPage")
}
