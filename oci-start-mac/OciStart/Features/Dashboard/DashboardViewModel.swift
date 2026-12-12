import Foundation
import Combine

@MainActor
final class DashboardViewModel: ObservableObject {
    @Published private(set) var metrics = SystemMetrics()
    @Published private(set) var history: [NetworkSample] = []
    @Published private(set) var lastUpdateText = ""
    @Published private(set) var isLoading = false
    @Published private(set) var errorText: String?
    @Published var windowMinutes = 15
    @Published private(set) var interval = 10
    @Published private(set) var paused = false

    private var timer: Timer?
    private var request: Task<Void, Never>?
    private var visible = false

    var visibleSamples: [NetworkSample] {
        guard let newest = history.last else { return [] }
        let cutoff = newest.sampledAt.addingTimeInterval(-Double(windowMinutes * 60))
        return history.filter { $0.sampledAt >= cutoff }
    }

    func start() {
        visible = true
        refresh()
        schedule()
    }

    func stop() {
        visible = false
        timer?.invalidate()
        timer = nil
        request?.cancel()
        request = nil
        isLoading = false
    }

    func selectInterval(_ seconds: Int) {
        guard [5, 10, 30].contains(seconds) else { return }
        interval = seconds
        schedule()
    }

    func togglePause() {
        paused.toggle()
        if !paused { refresh() }
        schedule()
    }

    func refresh() {
        guard visible, request == nil else { return }
        isLoading = true
        request = Task {
            do {
                let data: SystemMetrics
                do {
                    data = try await fetchMetrics("/monitor/stats")
                } catch {
                    guard !Task.isCancelled else { return }
                    if case APIError.unauthorized = error { throw error }
                    data = try await fetchMetrics("/boot/stats")
                }
                guard !Task.isCancelled else { return }
                let now = Date()
                let label = DateFormatter.localizedString(from: now, dateStyle: .none, timeStyle: .medium)
                history.removeAll { $0.sampledAt < now.addingTimeInterval(-3600) }
                history.append(NetworkSample(sampledAt: now, timeLabel: label, upload: data.uploadSpeed, download: data.downloadSpeed,
                                             cpu: data.cpuUsage, memory: data.memoryUsage, disk: data.diskUsage,
                                             processes: Double(data.totalProcesses), threads: Double(data.threadCount)))
                metrics = data
                lastUpdateText = data.timestamp.isEmpty ? label : data.timestamp
                errorText = nil
            } catch {
                guard !Task.isCancelled else { return }
                errorText = error.localizedDescription
            }
            isLoading = false
            request = nil
        }
    }

    private func fetchMetrics(_ path: String) async throws -> SystemMetrics {
        let api = APIClient.shared
        let raw = try await api.getJSON(api.makeURL(AppSession.shared.serverURL, path: path))
        let envelope = try JSONDecoder().decode(APIEnvelope<SystemMetrics>.self, from: raw)
        guard envelope.success, let metrics = envelope.data else { throw APIError.invalidResponse }
        return metrics
    }

    private func schedule() {
        timer?.invalidate()
        timer = nil
        guard visible, !paused else { return }
        let next = Timer(timeInterval: Double(interval), repeats: true) { [weak self] _ in
            guard let model = self else { return }
            Task { @MainActor in model.refresh() }
        }
        timer = next
        RunLoop.main.add(next, forMode: .common)
    }

    deinit {
        timer?.invalidate()
        request?.cancel()
    }
}

@MainActor
final class DashboardBusinessModel: ObservableObject {
    @Published private(set) var snapshot: DashboardBusinessSnapshot?
    @Published private(set) var days = 7
    @Published private(set) var loading = false
    @Published private(set) var failed = false

    private var request: Task<Void, Never>?
    private var timer: Timer?

    func start() {
        stop()
        refresh()
        let timer = Timer(timeInterval: 60, repeats: true) { [weak self] _ in
            guard let model = self else { return }
            Task { @MainActor in model.refresh() }
        }
        self.timer = timer
        RunLoop.main.add(timer, forMode: .common)
    }

    func stop() {
        timer?.invalidate()
        timer = nil
        request?.cancel()
        request = nil
        loading = false
    }

    func selectPeriod(_ value: Int) {
        guard days != value, value == 7 || value == 30 else { return }
        days = value
        request?.cancel()
        request = nil
        failed = false
        refresh()
    }

    func refresh() {
        guard request == nil else { return }
        loading = true
        let period = days
        request = Task {
            do {
                let api = APIClient.shared
                let url = try api.makeURL(AppSession.shared.serverURL, path: "/api/dashboard/business", query: ["days": String(period)])
                let raw = try await api.getJSON(url)
                let envelope = try JSONDecoder().decode(APIEnvelope<DashboardBusinessSnapshot>.self, from: raw)
                guard envelope.success, let data = envelope.data, data.days == period,
                      data.operations.daily.count == period, data.email.daily.count == period else {
                    throw APIError.invalidResponse
                }
                guard !Task.isCancelled else { return }
                snapshot = data
                failed = false
            } catch {
                guard !Task.isCancelled else { return }
                failed = true
            }
            loading = false
            request = nil
        }
    }

    deinit {
        request?.cancel()
        timer?.invalidate()
    }
}
