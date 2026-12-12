import SwiftUI

/// Native system monitor using the Vue console's shared visual tokens.
struct DashboardView: View {
    @EnvironmentObject private var appearance: AppearanceController
    @StateObject private var model = DashboardViewModel()
    @ObservedObject private var language = LanguageManager.shared
    @State private var showHost = false
    @State private var panelWidth: CGFloat = 0
    @State private var selectedMetrics: Set<String> = ["cpu", "memory", "disk"]

    private var dark: Bool { appearance.isDarkEffective }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack(spacing: 4) {
                    viewTab(language.text("业务总览", "Business overview"), icon: "chart.bar", host: false)
                    viewTab(language.text("主机监控", "Host monitoring"), icon: "cpu", host: true)
                }
                Divider()
                if showHost {
                    VStack(alignment: .leading, spacing: 16) {
                        pageHeader
                        if let err = model.errorText, !err.isEmpty {
                            errorBanner(err)
                        }
                        if !model.history.isEmpty {
                            statsGrid
                            monitorGrid
                        } else if model.isLoading {
                            ProgressView(language.text("正在读取主机指标", "Loading host metrics"))
                                .frame(maxWidth: .infinity).padding(32)
                        }
                    }
                    .onAppear { model.start() }
                    .onDisappear { model.stop() }
                } else {
                    DashboardBusinessView()
                }
            }
            .padding(.horizontal, 24)
            .padding(.top, 8)
            .padding(.bottom, 24)
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .background(DashboardTheme.bg(dark).ignoresSafeArea())
        .frame(minWidth: 0, maxWidth: .infinity, minHeight: 0, maxHeight: .infinity)
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in
            if showHost { model.refresh() }
        }
    }

    private func viewTab(_ title: String, icon: String, host: Bool) -> some View {
        Button { showHost = host } label: {
            Label(title, systemImage: icon)
                .font(.system(size: 14, weight: .semibold))
                .padding(.horizontal, 14).padding(.vertical, 8)
                .foregroundColor(showHost == host ? AppTheme.sidebarActive : DashboardTheme.muted(dark))
                .background(showHost == host ? AppTheme.statusBg(AppTheme.sidebarActive, dark) : Color.clear)
                .cornerRadius(AppTheme.controlRadius)
        }
        .buttonStyle(PlainButtonStyle())
        .accessibility(addTraits: showHost == host ? .isSelected : [])
    }

    // MARK: - Header

    private var pageHeader: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "desktopcomputer")
                Text(model.metrics.hostname.isEmpty ? language.text("服务器", "Server") : model.metrics.hostname)
                    .font(.system(size: 18, weight: .semibold))
                Spacer()
                if !model.history.isEmpty {
                    Circle().fill(model.paused || model.errorText != nil ? DashboardTheme.orange(dark) : DashboardTheme.green(dark))
                        .frame(width: 7, height: 7)
                    Text(model.lastUpdateText)
                        .font(.caption).foregroundColor(DashboardTheme.muted(dark))
                }
            }
            HStack(spacing: 10) {
                Picker(language.text("时间范围", "Time range"), selection: $model.windowMinutes) {
                    ForEach([5, 15, 60], id: \.self) { minutes in
                        Text("\(minutes) min").tag(minutes)
                    }
                }
                .labelsHidden().pickerStyle(SegmentedPickerStyle()).frame(width: 170)
                Picker(language.text("采样间隔", "Interval"), selection: Binding(get: { model.interval }, set: { model.selectInterval($0) })) {
                    ForEach([5, 10, 30], id: \.self) { seconds in Text("\(seconds) s").tag(seconds) }
                }.frame(maxWidth: 145)
                Spacer()
                AppButton(title: model.paused ? language.text("继续", "Resume") : language.text("暂停", "Pause"),
                          systemImage: model.paused ? "play.fill" : "pause.fill", kind: .secondary) {
                    model.togglePause()
                }
                AppButton(title: language.text("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary) {
                    model.refresh()
                }.disabled(model.isLoading)
            }
        }
        .foregroundColor(DashboardTheme.text(dark))
    }

    private func errorBanner(_ text: String) -> some View {
        HStack {
            Image(systemName: "exclamationmark.triangle.fill")
            Text(text)
                .font(.system(size: 14))
            Spacer()
            Button(language.text("重试", "Retry")) {
                model.refresh()
            }
            .buttonStyle(PlainButtonStyle())
        }
        .foregroundColor(DashboardTheme.red(dark))
        .padding(12)
        .background(DashboardTheme.red(dark).opacity(0.1))
        .cornerRadius(AppTheme.cardRadius)
    }

    private var statsGrid: some View {
        let data = model.metrics
        let samples = model.visibleSamples
        return LazyVGrid(columns: [GridItem(.adaptive(minimum: 145), spacing: 12)], spacing: 12) {
            hostMetric("CPU", String(format: "%.1f%%", data.cpuUsage), data.cpuModel,
                       color: DashboardTheme.blue(dark), samples: samples.map(\.cpu))
            hostMetric(language.text("内存", "Memory"), String(format: "%.1f%%", data.memoryUsage), DashboardFormat.memoryMB(data.usedMemory),
                       color: DashboardTheme.purple(dark), samples: samples.map(\.memory))
            hostMetric(language.text("磁盘", "Disk"), String(format: "%.1f%%", data.diskUsage), DashboardFormat.size(data.diskUsed),
                       color: DashboardTheme.orange(dark), samples: samples.map(\.disk))
            hostMetric(language.text("网络吞吐", "Network throughput"), DashboardFormat.speed(data.uploadSpeed + data.downloadSpeed),
                       language.text("上传 + 下载", "Upload + download"), color: DashboardTheme.cyan(dark),
                       samples: samples.map { $0.upload + $0.download })
        }
    }

    private func hostMetric(_ title: String, _ value: String, _ detail: String, color: Color, samples: [Double]) -> some View {
        VStack(alignment: .leading, spacing: 7) {
            Text(title).font(.system(size: 13, weight: .semibold)).foregroundColor(DashboardTheme.muted(dark))
            Text(value).font(.system(size: 23, weight: .bold).monospacedDigit())
                .foregroundColor(DashboardTheme.text(dark)).lineLimit(1).minimumScaleFactor(0.65)
            Text(detail.isEmpty ? "—" : detail).font(.caption).foregroundColor(DashboardTheme.muted(dark)).lineLimit(1)
            GeometryReader { geometry in
                Path { line in
                    guard samples.count >= 2 else { return }
                    let ceiling = max(1, samples.max() ?? 1)
                    for (index, value) in samples.enumerated() {
                        let x = geometry.size.width * CGFloat(index) / CGFloat(samples.count - 1)
                        let y = geometry.size.height * CGFloat(1 - max(0, value) / ceiling)
                        let point = CGPoint(x: x, y: y)
                        if index == 0 { line.move(to: point) } else { line.addLine(to: point) }
                    }
                }.stroke(color, lineWidth: 1.5)
            }.frame(height: 22).accessibility(hidden: true)
        }
        .padding(14).frame(maxWidth: .infinity, alignment: .leading)
        .background(DashboardTheme.surface(dark)).cornerRadius(AppTheme.cardRadius)
        .overlay(RoundedRectangle(cornerRadius: AppTheme.cardRadius).stroke(DashboardTheme.border(dark), lineWidth: 1))
    }

    private var monitorGrid: some View {
        VStack(alignment: .leading, spacing: 16) {
            panelRow { resourcePanel } right: { capacityPanel }
            panelRow { networkPanel } right: { systemPanel }
            HStack {
                Text(language.text("\(model.visibleSamples.count) 个采样点", "\(model.visibleSamples.count) samples"))
                Spacer()
                Text(model.lastUpdateText)
            }.font(.caption).foregroundColor(DashboardTheme.muted(dark))
        }
        .background(GeometryReader { proxy in
            Color.clear.onAppear { panelWidth = proxy.size.width }.onChange(of: proxy.size.width) { panelWidth = $0 }
        })
    }

    @ViewBuilder private func panelRow<L: View, R: View>(@ViewBuilder left: () -> L, @ViewBuilder right: () -> R) -> some View {
        if panelWidth >= 770 {
            HStack(alignment: .top, spacing: 16) { left(); right().frame(width: (panelWidth - 16) * 0.365) }
        } else { VStack(spacing: 16) { left(); right() } }
    }

    private var resourceSeries: [HostPlotSeries] {
        let samples = model.visibleSamples
        return [
            HostPlotSeries(id: "cpu", title: "CPU", color: DashboardTheme.blue(dark), values: samples.map(\.cpu)),
            HostPlotSeries(id: "memory", title: language.text("内存", "Memory"), color: DashboardTheme.green(dark), values: samples.map(\.memory)),
            HostPlotSeries(id: "disk", title: language.text("磁盘", "Disk"), color: DashboardTheme.orange(dark), values: samples.map(\.disk))
        ]
    }

    private var resourcePanel: some View {
        let series = resourceSeries
        return SectionCard(title: language.text("资源使用趋势", "Resource utilization")) {
            HStack {
                ForEach(series) { metric in
                    Button {
                        if selectedMetrics.contains(metric.id) {
                            if selectedMetrics.count > 1 { selectedMetrics.remove(metric.id) }
                        } else { selectedMetrics.insert(metric.id) }
                    } label: {
                        HStack(spacing: 4) { Circle().fill(metric.color).frame(width: 7, height: 7); Text(metric.title) }
                            .font(.caption).padding(5).opacity(selectedMetrics.contains(metric.id) ? 1 : 0.45)
                    }
                    .buttonStyle(PlainButtonStyle())
                    .accessibility(addTraits: selectedMetrics.contains(metric.id) ? [.isSelected] : [])
                }
            }
            timeline(series.filter { selectedMetrics.contains($0.id) }, ceiling: 100).frame(height: 175)
            Divider()
            HStack {
                stat(language.text("CPU 平均", "Average CPU"), pct(average(series[0].values)))
                stat(language.text("内存峰值", "Peak memory"), pct(series[1].values.max()))
                stat(language.text("磁盘峰值", "Peak disk"), pct(series[2].values.max()))
            }
        }
    }

    private var capacityPanel: some View {
        let m = model.metrics
        return SectionCard(title: language.text("容量分布", "Capacity")) {
            HStack(spacing: 12) {
                capacityRing(language.text("内存", "Memory"), m.memoryUsage, DashboardTheme.green(dark),
                             total: DashboardFormat.memoryMB(m.totalMemory), used: DashboardFormat.memoryMB(m.usedMemory), free: DashboardFormat.memoryMB(m.availableMemory))
                capacityRing(language.text("磁盘", "Disk"), m.diskUsage, DashboardTheme.orange(dark),
                             total: DashboardFormat.size(m.diskTotal), used: DashboardFormat.size(m.diskUsed), free: DashboardFormat.size(m.diskFree))
            }.padding(.vertical, 12)
            Divider()
            fact(language.text("交换空间", "Swap"), m.swapTotal == 0 ? language.text("未配置", "No swap") : "\(DashboardFormat.memoryMB(m.swapUsed)) / \(DashboardFormat.memoryMB(m.swapTotal))")
        }
    }

    private func capacityRing(_ title: String, _ percent: Double, _ color: Color, total: String, used: String, free: String) -> some View {
        VStack(spacing: 6) {
            ZStack {
                Circle().stroke(AppTheme.inputBg(dark), lineWidth: 9)
                Circle().trim(from: 0, to: CGFloat(min(100, max(0, percent)) / 100))
                    .stroke(color, lineWidth: 9).rotationEffect(.degrees(-90))
                VStack { Text(pct(percent)).font(.headline); Text(title).font(.caption) }
            }.frame(width: 86, height: 86).padding(.vertical, 10)
            Text(total).fontWeight(.semibold)
            Text(language.text("已用 ", "Used ") + used)
            Text(language.text("可用 ", "Free ") + free)
        }.font(.caption).frame(maxWidth: .infinity)
    }

    private var networkPanel: some View {
        let m = model.metrics, samples = model.visibleSamples
        let up = HostPlotSeries(id: "up", title: language.text("上传", "Upload"), color: DashboardTheme.blue(dark), values: samples.map(\.upload))
        let down = HostPlotSeries(id: "down", title: language.text("下载", "Download"), color: DashboardTheme.green(dark), values: samples.map(\.download))
        return SectionCard(title: language.text("网络流量趋势", "Network throughput")) {
            HStack {
                stat(language.text("累计上传", "Total upload"), DashboardFormat.size(m.totalUploadBytes))
                stat(language.text("累计下载", "Total download"), DashboardFormat.size(m.totalDownloadBytes))
                Text("KiB/s").font(.caption)
            }
            HStack(spacing: 12) {
                ForEach([up, down]) { metric in Label(metric.title, systemImage: "circle.fill").font(.caption).foregroundColor(metric.color) }
            }
            timeline([up, down]).frame(height: 155)
            Divider()
            HStack {
                stat(language.text("平均下载", "Average download"), speed(average(down.values)))
                stat(language.text("上传峰值", "Peak upload"), speed(up.values.max()))
                stat(language.text("下载峰值", "Peak download"), speed(down.values.max()))
            }
        }
    }

    private var systemPanel: some View {
        let m = model.metrics, samples = model.visibleSamples
        let procs = HostPlotSeries(id: "processes", title: language.text("进程", "Processes"), color: DashboardTheme.green(dark), values: samples.map(\.processes))
        let threads = HostPlotSeries(id: "threads", title: language.text("线程", "Threads"), color: DashboardTheme.orange(dark), values: samples.map(\.threads))
        return SectionCard(title: language.text("系统信息", "Host information")) {
            HStack {
                Image(systemName: "clock")
                stat(language.text("运行时间", "Uptime"), DashboardFormat.uptime(m.systemUptime))
            }.padding(10).background(AppTheme.statusBg(AppTheme.sidebarActive, dark)).cornerRadius(AppTheme.controlRadius)
            fact(language.text("操作系统", "Operating system"), m.osName)
            fact(language.text("架构", "Architecture"), m.osArch)
            fact(language.text("处理器", "CPU model"), m.cpuModel)
            fact(language.text("物理 / 逻辑核心", "Physical / logical cores"), "\(m.cpuPhysicalCount) / \(m.cpuLogicalCount)")
            fact(language.text("频率 / 温度", "Frequency / temperature"), String(format: "%.2f GHz / %.1f °C", m.cpuFrequency, m.cpuTemperature))
            Divider()
            HStack { stat(procs.title, String(m.totalProcesses)); stat(threads.title, String(m.threadCount)) }
            timeline([procs, threads], labels: false).frame(height: 42)
        }
    }

    private func stat(_ title: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.caption).foregroundColor(DashboardTheme.muted(dark))
            Text(value).font(.system(size: 14, weight: .semibold).monospacedDigit()).lineLimit(1).minimumScaleFactor(0.7)
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
    private func fact(_ title: String, _ value: String) -> some View {
        HStack {
            Text(title).font(.caption).foregroundColor(DashboardTheme.muted(dark))
            Spacer(minLength: 5)
            Text(value.isEmpty ? "—" : value).font(.caption).lineLimit(1).truncationMode(.middle).help(value)
        }
    }
    private func average(_ values: [Double]) -> Double? { values.isEmpty ? nil : values.reduce(0, +) / Double(values.count) }
    private func pct(_ value: Double?) -> String { value.map { String(format: "%.1f%%", $0) } ?? "—" }
    private func speed(_ value: Double?) -> String { value.map(DashboardFormat.speed) ?? "—" }

    private func timeline(_ series: [HostPlotSeries], ceiling: Double? = nil, labels: Bool = true) -> some View {
        let samples = model.visibleSamples
        let maxY = ceiling ?? max(1, series.compactMap { $0.values.max() }.max() ?? 1) * 1.08
        return VStack(spacing: 4) {
            ZStack {
                GeometryReader { geo in
                    Path { path in
                        for i in 0...3 {
                            let y = geo.size.height * CGFloat(i) / 3
                            path.move(to: CGPoint(x: 0, y: y)); path.addLine(to: CGPoint(x: geo.size.width, y: y))
                        }
                    }.stroke(AppTheme.border(dark), style: StrokeStyle(lineWidth: 0.7, dash: [3, 4]))
                    ForEach(series) { metric in
                        Path { path in
                            guard let first = samples.first?.sampledAt, let last = samples.last?.sampledAt,
                                  last > first, metric.values.count == samples.count else { return }
                            for (index, value) in metric.values.enumerated() {
                                let x = samples[index].sampledAt.timeIntervalSince(first) / last.timeIntervalSince(first)
                                let p = CGPoint(x: geo.size.width * CGFloat(x), y: geo.size.height * CGFloat(1 - min(1, max(0, value / maxY))))
                                if index == 0 { path.move(to: p) } else { path.addLine(to: p) }
                            }
                        }.stroke(metric.color, lineWidth: 2)
                    }
                }
                if samples.count < 2 && labels {
                    Text(language.text("正在收集采样数据", "Collecting samples")).font(.caption).foregroundColor(DashboardTheme.muted(dark))
                }
            }
            if labels, let first = samples.first, let last = samples.last {
                HStack { Text(first.timeLabel); Spacer(); Text(last.timeLabel) }.font(.caption).foregroundColor(DashboardTheme.muted(dark))
            }
        }
    }
}

private struct HostPlotSeries: Identifiable {
    let id, title: String
    let color: Color
    let values: [Double]
}

enum DashboardTheme {
    static func bg(_ dark: Bool) -> Color { AppTheme.pageBg(dark) }
    static func surface(_ dark: Bool) -> Color { AppTheme.cardBg(dark) }
    static func border(_ dark: Bool) -> Color { AppTheme.border(dark) }
    static func text(_ dark: Bool) -> Color { AppTheme.textPrimary(dark) }
    static func muted(_ dark: Bool) -> Color { AppTheme.textSecondary(dark) }
    static func blue(_ dark: Bool) -> Color { AppTheme.sidebarActive }
    static func green(_ dark: Bool) -> Color { AppTheme.success }
    static func orange(_ dark: Bool) -> Color { AppTheme.warning(dark) }
    static func red(_ dark: Bool) -> Color { Color(hex: dark ? "ff9a93" : "b3261e") }
    static func purple(_ dark: Bool) -> Color { AppTheme.success }
    static func cyan(_ dark: Bool) -> Color { AppTheme.sidebarActive }
    static func gaugeTrack(_ dark: Bool) -> Color { AppTheme.inputBg(dark) }
    static func gaugeCenter(_ dark: Bool) -> Color { AppTheme.cardBg(dark) }
}

private struct DashboardBusinessView: View {
    typealias Snapshot = DashboardBusinessSnapshot
    @StateObject private var model = DashboardBusinessModel()
    @ObservedObject private var language = LanguageManager.shared
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var navigation: NavigationState
    @State private var distribution = 0

    private var dark: Bool { appearance.isDarkEffective }
    private var columns: [GridItem] { [GridItem(.adaptive(minimum: 258), spacing: 12, alignment: .top)] }
    private func tr(_ zh: String, _ en: String) -> String { language.text(zh, en) }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 12) {
                Text(tr("业务总览", "Business overview")).font(.system(size: 24, weight: .bold))
                Spacer()
                Picker(tr("统计周期", "Period"), selection: Binding(get: { model.days }, set: { model.selectPeriod($0) })) {
                    Text(tr("近 7 天", "Last 7 days")).tag(7)
                    Text(tr("近 30 天", "Last 30 days")).tag(30)
                }
                .labelsHidden().pickerStyle(SegmentedPickerStyle()).frame(maxWidth: 190)
                AppButton(title: tr("刷新", "Refresh"), systemImage: "arrow.clockwise", kind: .secondary) { model.refresh() }
                    .disabled(model.loading)
            }
            if model.failed {
                Text(model.snapshot == nil ? tr("业务统计暂时不可用，请重试。", "Business statistics are unavailable. Try refreshing.")
                     : tr("更新失败，当前显示上次成功读取的数据。", "Refresh failed. Showing the last successful snapshot."))
                    .foregroundColor(DashboardTheme.red(dark))
            }
            if let data = model.snapshot {
                snapshotContent(data)
            } else if model.loading {
                ProgressView(tr("正在读取业务统计", "Loading business statistics"))
                    .frame(maxWidth: .infinity).padding(40)
            }
        }
        .foregroundColor(AppTheme.textPrimary(dark))
        .onAppear { model.start() }
        .onDisappear { model.stop() }
        .onReceive(NotificationCenter.default.publisher(for: .ociReloadCurrentPage)) { _ in model.refresh() }
    }

    @ViewBuilder private func snapshotContent(_ data: Snapshot) -> some View {
        let online = data.monitoring.first { $0.key == "online" }?.count ?? 0
        let installed = online + (data.monitoring.first { $0.key == "stale" }?.count ?? 0)
        let active = data.accountStates.first { $0.key == "active" }?.count ?? 0
        let running = data.instanceStates.first { $0.key == "running" }?.count ?? 0
        LazyVGrid(columns: [GridItem(.adaptive(minimum: 155), spacing: 12)], alignment: .leading, spacing: 12) {
            kpi(tr("OCI 租户", "OCI accounts"), value: data.accounts, detail: tr("有效", "Active") + " · \(active)", icon: "person.2", nav: .tenants)
            kpi(tr("OCI 实例", "OCI instances"), value: data.instances, detail: tr("运行中", "Running") + " · \(running)", icon: "server.rack", nav: .instances)
            kpi(tr("探针覆盖", "Probe coverage"), value: installed, detail: tr("在线", "Online") + " · \(online)", icon: "antenna.radiowaves.left.and.right", nav: .vpsList)
            kpi(tr("控制台操作", "Console operations"), value: data.operations.total, detail: tr("近 \(data.days) 天", "Last \(data.days) days"), icon: "list.bullet.rectangle", nav: .auditLogs)
        }
        SectionCard(title: tr("当前资源", "Current resources")) {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 135), spacing: 12)], alignment: .leading, spacing: 12) {
                measure(tr("已用区域", "Regions in use"), value: String(data.regions))
                capacity("OCPU", value: data.ocpus, known: data.knownCpuInstances, total: data.instances)
                capacity(tr("内存 (GiB)", "Memory (GiB)"), value: data.memoryGiB, known: data.knownMemoryInstances, total: data.instances)
                capacity(tr("启动卷 (GiB)", "Boot volumes (GiB)"), value: data.bootVolumeGiB, known: data.knownVolumeInstances, total: data.instances)
            }
        }
        if let plans = data.planTypes {
            SectionCard(title: tr("租户画像", "Account profile")) {
                LazyVGrid(columns: columns, alignment: .leading, spacing: 16) {
                    breakdown(tr("账号类型", "Plan type"), buckets: plans)
                    if let entities = data.entityTypes { breakdown(tr("账号主体", "Entity type"), buckets: entities) }
                    if let ages = data.accountAges { breakdown(tr("存活天数分布", "Account age"), buckets: ages) }
                    if let spans = data.regionSpans { breakdown(tr("订阅区域数", "Subscribed regions"), buckets: spans) }
                }
            }
        }
        LazyVGrid(columns: columns, alignment: .leading, spacing: 12) {
            SectionCard(title: tr("实例分布", "Instance distribution")) {
                Picker(tr("分布维度", "Distribution"), selection: $distribution) {
                    Text(tr("状态", "State")).tag(0)
                    Text(tr("架构", "Architecture")).tag(1)
                    Text(tr("探针", "Monitoring")).tag(2)
                }.labelsHidden().pickerStyle(SegmentedPickerStyle())
                distributionChart([data.instanceStates, data.architectures, data.monitoring][distribution], center: String(data.instances))
                sectionLink(distribution == 2 ? tr("查看探针", "View probes") : tr("查看实例", "View instances"),
                            nav: distribution == 2 ? .vpsList : .instances)
            }
            SectionCard(title: tr("租户健康", "Account health")) {
                distributionChart(data.accountStates, center: data.accounts > 0 ? String(format: "%.0f%%", Double(active) * 100 / Double(data.accounts)) : "—")
                sectionLink(tr("查看租户", "View accounts"), nav: .tenants)
            }
            SectionCard(title: tr("区域排行", "Regions by instance count")) {
                bucketRows(data.regionRanking, literalLabels: true)
                sectionLink(tr("查看区域", "View regions"), nav: .regions)
            }
            SectionCard(title: tr("租户排行", "Accounts by instance count")) {
                bucketRows(data.tenantRanking, literalLabels: true)
                sectionLink(tr("查看租户", "View accounts"), nav: .tenants)
            }
            activity(tr("操作趋势", "Console operations"), data.operations, nav: .auditLogs)
            activity(tr("邮件趋势", "Email activity"), data.email, nav: .email)
        }
        SectionCard(title: tr("开机统计", "Launch statistics")) {
            LazyVGrid(columns: [GridItem(.adaptive(minimum: 128), spacing: 12)], alignment: .leading, spacing: 12) {
                measure(tr("API 调用", "API calls"), value: String(data.launch.totalApiCalls))
                measure(tr("Boot 实例", "Boot instances"), value: String(data.launch.totalBootInstances))
                measure(tr("尝试", "Attempts"), value: String(data.launch.totalAttempts))
                measure(tr("成功", "Successful"), value: String(data.launch.successfulAttempts))
                measure(tr("失败", "Failed"), value: String(data.launch.failCounts))
            }
        }
        Text("\(data.startDate) – \(data.endDate) · \(data.timeZone) · " +
             tr("更新于 ", "Updated ") + DateFormatter.localizedString(from: Date(timeIntervalSince1970: data.generatedAt / 1000),
                                                                       dateStyle: .short, timeStyle: .short))
            .font(.system(size: 13)).foregroundColor(AppTheme.textSecondary(dark))
    }

    private func kpi(_ title: String, value: Int, detail: String, icon: String, nav: NavID) -> some View {
        Button(action: { navigation.select(nav) }) {
            SectionCard {
                HStack {
                    Label(title, systemImage: icon).font(.system(size: 14, weight: .semibold))
                    Spacer(minLength: 2)
                    Image(systemName: "arrow.up.right").font(.system(size: 12))
                }.foregroundColor(AppTheme.sidebarActive)
                Text(String(value)).font(.system(size: 28, weight: .semibold).monospacedDigit())
                Text(detail).font(.system(size: 13)).foregroundColor(AppTheme.textSecondary(dark))
            }
        }.buttonStyle(PlainButtonStyle())
    }

    private func measure(_ title: String, value: String, note: String? = nil) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).font(.system(size: 13)).foregroundColor(AppTheme.textSecondary(dark))
            Text(value).font(.system(size: 21, weight: .semibold).monospacedDigit())
            if let note = note { Text(note).font(.system(size: 12)).foregroundColor(AppTheme.textSecondary(dark)) }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    private func capacity(_ title: String, value: Int, known: Int, total: Int) -> some View {
        measure(title, value: known == 0 && total > 0 ? "—" : String(value),
                note: known < total ? tr("已知 \(known) / \(total)", "Known: \(known) / \(total)") : nil)
    }

    private func breakdown(_ title: String, buckets: [Snapshot.Bucket]) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(title).font(.system(size: 14, weight: .semibold))
            bucketRows(buckets)
        }
    }

    private func sectionLink(_ title: String, nav: NavID) -> some View {
        Button(action: { navigation.select(nav) }) {
            HStack(spacing: 5) { Text(title); Image(systemName: "arrow.right") }
                .font(.system(size: 13, weight: .semibold))
                .foregroundColor(AppTheme.sidebarActive)
        }.buttonStyle(PlainButtonStyle())
    }

    private func distributionChart(_ buckets: [Snapshot.Bucket], center: String) -> some View {
        let total = CGFloat(max(1, buckets.reduce(0) { $0 + $1.count }))
        let colors = [AppTheme.sidebarActive, AppTheme.success, DashboardTheme.orange(dark), AppTheme.textMuted(dark)]
        return HStack(spacing: 16) {
            ZStack {
                Circle().stroke(AppTheme.border(dark), lineWidth: 9)
                ForEach(buckets.indices, id: \.self) { index in
                    let start = CGFloat(buckets.prefix(index).reduce(0) { $0 + $1.count }) / total
                    Circle().trim(from: start, to: min(1, start + CGFloat(buckets[index].count) / total))
                        .stroke(colors[index % colors.count], lineWidth: 9)
                        .rotationEffect(.degrees(-90))
                }
                Text(center).font(.system(size: 19, weight: .semibold)).minimumScaleFactor(0.65).lineLimit(1).padding(9)
            }.frame(width: 76, height: 76)
            VStack(spacing: 7) {
                ForEach(buckets.indices, id: \.self) { index in
                    HStack(spacing: 5) {
                        Circle().fill(colors[index % colors.count]).frame(width: 7, height: 7)
                        Text(bucketName(buckets[index]))
                        Spacer(minLength: 2)
                        Text(String(buckets[index].count)).font(.system(size: 13).monospacedDigit())
                    }
                }
            }.font(.system(size: 13))
        }.padding(.vertical, 6)
    }

    private func bucketRows(_ buckets: [Snapshot.Bucket], literalLabels: Bool = false) -> some View {
        let maximum = max(1, buckets.map(\.count).max() ?? 0)
        return VStack(alignment: .leading, spacing: 7) {
            if buckets.isEmpty { Text(tr("暂无数据", "No data")).foregroundColor(AppTheme.textSecondary(dark)) }
            ForEach(buckets) { bucket in
                VStack(alignment: .leading, spacing: 3) {
                    HStack {
                        Text(literalLabels ? bucket.label : bucketName(bucket))
                        Spacer(minLength: 4)
                        Text(String(bucket.count)).font(.system(size: 13).monospacedDigit())
                    }.font(.system(size: 13))
                    GeometryReader { proxy in
                        Rectangle().fill(AppTheme.sidebarActive)
                            .frame(width: proxy.size.width * CGFloat(bucket.count) / CGFloat(maximum))
                    }
                    .frame(height: 3).background(AppTheme.border(dark)).accessibility(hidden: true)
                }
            }
        }
    }

    private func bucketName(_ bucket: Snapshot.Bucket) -> String {
        let names: [String: (String, String)] = [
            "active": ("有效", "Active"), "inactive": ("失效", "Inactive"), "unknown": ("未知", "Unknown"),
            "running": ("运行中", "Running"), "stopped": ("已停止", "Stopped"), "transitioning": ("变更中", "Transitioning"),
            "arm": ("Arm", "Arm"), "x86": ("x86", "x86"), "online": ("在线", "Online"), "stale": ("离线", "Stale"),
            "uninstalled": ("未安装", "Not installed"), "free": ("普通号", "Free tier"), "upgrade": ("升级号", "Upgraded"),
            "personal": ("个人", "Personal"), "corporate": ("公司", "Corporate"), "under1m": ("不足 1 月", "Under 1 month"),
            "m1to3": ("1–3 月", "1–3 months"), "m3to6": ("3–6 月", "3–6 months"), "m6to12": ("6–12 月", "6–12 months"),
            "over1y": ("一年以上", "Over a year"), "r1": ("1 区", "1 region"), "r2": ("2 区", "2 regions"),
            "r3": ("3 区", "3 regions"), "r4plus": ("4 区以上", "4+ regions")
        ]
        guard let pair = names[bucket.key] else { return bucket.label }
        return tr(pair.0, pair.1)
    }

    private func activity(_ title: String, _ activity: Snapshot.Activity, nav: NavID) -> some View {
        let maximum = max(1, activity.daily.map(\.total).max() ?? 0)
        return SectionCard(title: title) {
            HStack {
                Text(String(activity.total)).font(.system(size: 23, weight: .semibold).monospacedDigit())
                Spacer()
                Text(tr("近 \(activity.daily.count) 天", "Last \(activity.daily.count) days")).foregroundColor(AppTheme.textSecondary(dark))
            }
            HStack(alignment: .bottom, spacing: 2) {
                ForEach(activity.daily) { day in
                    VStack(spacing: 0) {
                        Rectangle().fill(AppTheme.textMuted(dark)).frame(height: 72 * CGFloat(day.unknown) / CGFloat(maximum))
                        Rectangle().fill(DashboardTheme.red(dark)).frame(height: 72 * CGFloat(day.failed) / CGFloat(maximum))
                        Rectangle().fill(AppTheme.sidebarActive).frame(height: 72 * CGFloat(day.success) / CGFloat(maximum))
                    }
                    .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottom)
                    .contentShape(Rectangle())
                    .help("\(day.date) · \(day.total)")
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text("\(day.date) · \(day.total)"))
                }
            }.frame(height: 72)
            HStack {
                Text(activity.daily.first?.date ?? "")
                Spacer()
                Text(activity.daily.last?.date ?? "")
            }.font(.system(size: 12)).foregroundColor(AppTheme.textSecondary(dark))
            Text(tr("成功 \(activity.success)   失败 \(activity.failed)   未知 \(activity.unknown)",
                    "Successful \(activity.success)   Failed \(activity.failed)   Unknown \(activity.unknown)"))
                .font(.system(size: 13)).foregroundColor(AppTheme.textSecondary(dark))
            sectionLink(nav == .email ? tr("查看邮件", "View email") : tr("查看审计日志", "View audit log"), nav: nav)
        }
    }
}
