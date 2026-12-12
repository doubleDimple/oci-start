import SwiftUI

/// 原生对象存储（对齐 Web `/oci/storage/page` · `oci_object_storage.ftl`）。
struct StorageView: View {
    @EnvironmentObject private var session: AppSession
    @EnvironmentObject private var appearance: AppearanceController
    @StateObject private var model = StorageViewModel()
    @ObservedObject private var language = LanguageManager.shared

    @State private var bucketTab = BucketWorkspaceTab.objects
    @State private var objectSearch = ""
    private var scope: StorageBucketScope? {
        guard let item = model.selectedBucket, !model.selectedTenantId.isEmpty else { return nil }
        let namespace = item.namespace.isEmpty ? model.namespace : item.namespace
        return namespace.isEmpty ? nil : StorageBucketScope(tenantID: model.selectedTenantId, namespace: namespace, name: item.name)
    }
    private var visibleObjects: [StorageObjectItem] {
        let query = objectSearch.trimmingCharacters(in: .whitespacesAndNewlines)
        return query.isEmpty ? model.objects : model.objects.filter { $0.name.localizedCaseInsensitiveContains(query) }
    }
    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        PageScaffold(
            title: "对象存储",
            subtitle: "OCI Object Storage · 存储桶与对象管理",
            systemImage: "externaldrive",
            layout: .workspace,
            toolbar: { EmptyView() },
            content: {
                VStack(spacing: 0) {
                    filterBar
                        .padding(.horizontal, 8)
                    HStack(spacing: 10) {
                        ConsoleMetric(title: language.text("已加载存储桶", "Loaded buckets"),
                                      value: model.selectedTenantId.isEmpty || model.bucketsLoading ? "—" : String(model.buckets.count),
                                      detail: model.hasMoreBuckets ? language.text("可加载更多", "More available") : language.text("当前租户", "Selected tenant"), tone: .info)
                        ConsoleMetric(title: language.text("公开访问桶", "Public buckets"),
                                      value: model.selectedTenantId.isEmpty || model.bucketsLoading ? "—" : String(model.buckets.filter { ["ObjectRead", "ObjectReadWithoutList"].contains($0.publicAccess) }.count),
                                      detail: language.text("允许匿名读取", "Allow public reads"), tone: .warning)
                        ConsoleMetric(title: language.text("当前页对象数", "Current page objects"),
                                      value: model.selectedBucket == nil || model.objectsLoading ? "—" : String(model.objects.count),
                                      detail: model.selectedBucket?.name ?? language.text("选择存储桶", "Select a bucket"), tone: .success)
                        ConsoleMetric(title: language.text("断点续传任务", "Resumable uploads"),
                                      value: model.resumableCount.map(String.init) ?? "—",
                                      detail: language.text("未完成的分片上传", "In-progress uploads"), tone: .neutral)
                    }.padding(.horizontal, AppTheme.pagePadding).padding(.top, 4)
                    HStack(alignment: .top, spacing: 14) {
                        bucketPanel
                            .frame(minWidth: 260, idealWidth: 320, maxWidth: 380)
                        objectPanel
                            .frame(minWidth: 0, maxWidth: .infinity)
                    }
                    .padding(AppTheme.pagePadding)
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .appLoading(model.isLoading)
            }
        )
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
        .onAppear { model.start() }
        .onChange(of: scope) { _ in bucketTab = .objects; objectSearch = "" }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in
            Task { await model.reloadAll() }
        }
        .sheet(item: $model.activeSheet) { sheet in
            StorageSheetHost(sheet: sheet, model: model)
                .environmentObject(appearance)
        }
        .environmentObject(appearance)
    }

    // MARK: - Toolbar / filter

    private var toolbar: some View {
        HStack(spacing: 8) {
            if let error = model.errorText, !error.isEmpty {
                PageErrorIndicator(message: error, retry: { Task { await model.reloadAll() } })
            }
            AppButton(title: "刷新", systemImage: "arrow.clockwise", kind: .secondary) {
                Task { await model.reloadAll() }
            }
        }
    }

    private var filterBar: some View {
        FilterBar(
            leading: {
                HStack(spacing: 10) {
                    Text("租户")
                        .font(.system(size: 13, weight: .semibold))
                        .foregroundColor(AppTheme.textSecondary(dark))
                    SelectMenu(
                        options: model.parentTenants.map {
                            SelectOption(id: $0.id, title: model.tenantLabel($0))
                        },
                        selection: Binding(
                            get: { model.selectedTenantId.isEmpty ? nil : model.selectedTenantId },
                            set: { model.onTenantChanged($0) }
                        ),
                        placeholder: "选择租户…",
                        width: 260,
                        allowClear: true
                    )
                }
            },
            trailing: {
                toolbar
                AppButton(title: "刷新桶", systemImage: "arrow.clockwise", kind: .secondary) {
                    model.refreshBuckets()
                }
            }
        )
    }


    // MARK: - Bucket panel

    private var bucketPanel: some View {
        panelCard {
            panelHeader(
                title: "存储桶",
                systemImage: "externaldrive.fill",
                trailing: {
                    AppButton(title: "创建", systemImage: "plus", kind: .primary) {
                        model.openCreateBucket()
                    }
                }
            )

            SearchField(
                text: $model.bucketSearch,
                placeholder: "搜索存储桶…",
                fillsWidth: true
            )

            Group {
                if model.bucketsLoading && model.buckets.isEmpty {
                    loadingBox
                } else if model.filteredBuckets.isEmpty {
                    EmptyStateView(
                        icon: "externaldrive",
                        title: model.selectedTenantId.isEmpty ? "请选择租户" : "暂无存储桶",
                        subtitle: model.selectedTenantId.isEmpty
                            ? "先在上方选择 OCI 租户"
                            : "点击「创建」新建存储桶"
                    )
                    .frame(minHeight: 180)
                } else {
                    ScrollView {
                        VStack(spacing: 0) {
                            ForEach(model.filteredBuckets) { b in
                                bucketRow(b)
                                Divider().opacity(0.3)
                            }
                            if model.hasMoreBuckets && model.bucketSearch.trimmingCharacters(in: .whitespaces).isEmpty {
                                Button(action: { model.loadMoreBuckets() }) {
                                    HStack {
                                        Spacer()
                                        if model.bucketsLoading {
                                            ProgressView().scaleEffect(0.7)
                                        }
                                        Text("加载更多")
                                            .font(.system(size: 14, weight: .medium))
                                        Spacer()
                                    }
                                    .padding(.vertical, 10)
                                    .foregroundColor(AppTheme.sidebarActive)
                                }
                                .buttonStyle(PlainButtonStyle())
                            }
                        }
                    }
                }
            }
            .frame(maxHeight: .infinity)
        }
    }

    private func bucketRow(_ b: StorageBucketItem) -> some View {
        let active = model.selectedBucket?.name == b.name
        return HStack(alignment: .center, spacing: 8) {
            Button(action: { model.selectBucket(b) }) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(b.name)
                        .font(.system(size: 14, weight: .semibold))
                        .foregroundColor(AppTheme.textPrimary(dark))
                        .lineLimit(1)
                    if !b.createdText.isEmpty {
                        Text(b.createdText)
                            .font(.system(size: 13))
                            .foregroundColor(AppTheme.textSecondary(dark))
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .contentShape(Rectangle())
            }
            .buttonStyle(PlainButtonStyle())

            StatusBadge(text: b.accessLabel, tone: b.accessTone)

            Button(action: { model.deleteBucket(b) }) {
                Image(systemName: "trash")
                    .font(.system(size: 11, weight: .semibold))
                    .foregroundColor(Color(hex: "f85149"))
                    .padding(6)
                    .background(Color(hex: "f85149").opacity(0.12))
                    .cornerRadius(6)
            }
            .buttonStyle(PlainButtonStyle())
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 10)
        .background(active ? AppTheme.sidebarActive.opacity(0.12) : Color.clear)
        .cornerRadius(6)
    }

    // MARK: - Object panel

    private var objectPanel: some View {
        panelCard {
            panelHeader(
                title: objectTitle,
                systemImage: "folder",
                trailing: {
                    if model.selectedBucket != nil && bucketTab == .objects {
                        HStack(spacing: 6) {
                            AppButton(title: "上传", systemImage: "arrow.up", kind: .primary) {
                                model.pickAndUpload()
                            }
                            AppButton(title: "刷新", systemImage: "arrow.clockwise", kind: .secondary) {
                                model.refreshObjects()
                            }
                        }
                    }
                }
            )

            if scope != nil {
                Picker("", selection: $bucketTab) {
                    Text(language.text("对象", "Objects")).tag(BucketWorkspaceTab.objects)
                    Text(language.text("预认证外链", "PAR links")).tag(BucketWorkspaceTab.links)
                    Text(language.text("属性与配额", "Settings and quota")).tag(BucketWorkspaceTab.settings)
                }.pickerStyle(SegmentedPickerStyle()).labelsHidden()
                if bucketTab == .objects {
                    if let context = scope {
                        HStack {
                            if let count = model.resumableCount {
                                Text(language.text("未完成的分片上传 · \(count)", "In-progress multipart uploads · \(count)"))
                                    .font(.caption).foregroundColor(.secondary)
                            }
                            Spacer()
                            AppButton(title: language.text("续传任务", "Resumable uploads"), kind: .secondary, enabled: !model.uploadRunning) {
                                model.activeSheet = .uploadHistory(context)
                            }
                        }
                    }
                    SearchField(text: $objectSearch, placeholder: language.text("搜索当前页对象", "Search objects on this page"), fillsWidth: true)
                }
            }

            Group {
                if model.selectedBucket == nil {
                    EmptyStateView(
                        icon: "hand.point.left",
                        title: "选择左侧存储桶",
                        subtitle: "查看并管理桶中的对象"
                    )
                    .frame(minHeight: 220)
                } else if let context = scope, bucketTab != .objects {
                    StorageBucketWorkspace(scope: context, tab: bucketTab, model: model)
                        .id([context.tenantID, context.namespace, context.name, bucketTab.rawValue])
                } else if model.objectsLoading && model.objects.isEmpty {
                    loadingBox
                } else if model.objects.isEmpty {
                    EmptyStateView(
                        icon: "doc",
                        title: "桶内暂无对象",
                        subtitle: "点击「上传」添加文件",
                        actionTitle: "上传文件",
                        action: { model.pickAndUpload() }
                    )
                    .frame(minHeight: 220)
                } else {
                    VStack(spacing: 0) {
                        objectHeader
                        ScrollView {
                            VStack(spacing: 0) {
                                if visibleObjects.isEmpty {
                                    Text(language.text("当前页没有匹配的对象", "No matching objects on this page")).foregroundColor(.secondary).padding()
                                }
                                ForEach(visibleObjects) { o in
                                    objectRow(o)
                                    Divider().opacity(0.3)
                                }
                            }
                        }
                        objectPager
                    }
                }
            }
            .frame(maxHeight: .infinity)
        }
    }

    private var objectTitle: String {
        if let b = model.selectedBucket {
            return "对象 · \(b.name)"
        }
        return "对象"
    }

    private var objectHeader: some View {
        HStack(spacing: 0) {
            Text("名称").frame(maxWidth: .infinity, alignment: .leading)
            Text("大小").frame(width: 88, alignment: .trailing)
            Text("修改时间").frame(width: 130, alignment: .leading)
            Text("操作").frame(width: 160, alignment: .trailing)
        }
        .font(.system(size: 11, weight: .semibold))
        .foregroundColor(AppTheme.textSecondary(dark))
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .background(AppTheme.pageBg(dark).opacity(0.5))
    }

    private func objectRow(_ o: StorageObjectItem) -> some View {
        HStack(spacing: 0) {
            Text(o.name)
                .font(.system(size: 14, weight: .medium))
                .foregroundColor(AppTheme.textPrimary(dark))
                .lineLimit(1)
                .frame(maxWidth: .infinity, alignment: .leading)
                .help(o.name)

            Text(o.sizeText)
                .font(.system(size: 12, design: .monospaced))
                .foregroundColor(AppTheme.textSecondary(dark))
                .frame(width: 88, alignment: .trailing)

            Text(o.modifiedText)
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
                .frame(width: 130, alignment: .leading)

            HStack(spacing: 4) {
                if o.isPreviewable {
                    iconBtn("eye", help: "预览") { model.previewObject(o) }
                }
                iconBtn("arrow.down", help: "下载") { model.downloadObject(o) }
                if let context = scope {
                    iconBtn("link.badge.plus", help: language.text("创建对象外链", "Create object PAR")) { model.activeSheet = .createPar(context, o.name) }
                }
                iconBtn("link", help: "预签名链接") { model.openPresigned(o) }
                iconBtn("trash", help: "删除", danger: true) { model.deleteObject(o) }
            }
            .frame(width: 160, alignment: .trailing)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 9)
    }

    private func iconBtn(_ system: String, help: String, danger: Bool = false, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: system)
                .font(.system(size: 11, weight: .semibold))
                .foregroundColor(danger ? Color(hex: "f85149") : AppTheme.sidebarActive)
                .padding(6)
                .background(
                    (danger ? Color(hex: "f85149") : AppTheme.sidebarActive).opacity(0.12)
                )
                .cornerRadius(6)
        }
        .buttonStyle(PlainButtonStyle())
        .help(help)
    }

    private var objectPager: some View {
        HStack(spacing: 10) {
            Text(model.objectPageLabel)
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
            Spacer()
            Button(action: { model.objectPrevPage() }) {
                Label("上一页", systemImage: "chevron.left")
                    .font(.system(size: 11, weight: .medium))
            }
            .buttonStyle(PlainButtonStyle())
            .disabled(model.objectPageIndex <= 0)
            .opacity(model.objectPageIndex <= 0 ? 0.35 : 1)

            Button(action: { model.objectNextPage() }) {
                HStack(spacing: 4) {
                    Text("下一页").font(.system(size: 11, weight: .medium))
                    Image(systemName: "chevron.right")
                        .font(.system(size: 11, weight: .semibold))
                }
            }
            .buttonStyle(PlainButtonStyle())
            .disabled(!model.objectHasNext)
            .opacity(model.objectHasNext ? 1 : 0.35)
        }
        .padding(.horizontal, 10)
        .padding(.vertical, 8)
        .overlay(
            Rectangle()
                .frame(height: 1)
                .foregroundColor(AppTheme.border(dark).opacity(0.5)),
            alignment: .top
        )
    }

    // MARK: - Shared

    private func panelCard<Content: View>(@ViewBuilder content: () -> Content) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            content()
        }
        .padding(12)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .background(AppTheme.cardBg(dark))
        .cornerRadius(10)
        .overlay(
            RoundedRectangle(cornerRadius: 10)
                .stroke(AppTheme.border(dark).opacity(0.7), lineWidth: 1)
        )
    }

    private func panelHeader<Trailing: View>(
        title: String,
        systemImage: String,
        @ViewBuilder trailing: () -> Trailing
    ) -> some View {
        HStack(spacing: 8) {
            Image(systemName: systemImage)
                .font(.system(size: 12, weight: .semibold))
                .foregroundColor(AppTheme.sidebarActive)
            Text(title)
                .font(.system(size: 14, weight: .semibold))
                .foregroundColor(AppTheme.textPrimary(dark))
                .lineLimit(1)
            Spacer()
            trailing()
        }
    }

    private var loadingBox: some View {
        HStack {
            Spacer()
            ProgressView().scaleEffect(0.8)
            Text("加载中…")
                .font(.system(size: 13))
                .foregroundColor(AppTheme.textSecondary(dark))
            Spacer()
        }
        .padding(.vertical, 48)
    }
}
