import Foundation
import Combine

extension FileManager {
    static let musicRoot: URL = {
        let url = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("Music", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }()
}

@MainActor final class Library: ObservableObject {
    @Published var playlist: [Track] = []
    @Published var favorites: [Track] = []
    @Published var recent: [Track] = []
    @Published var code: String?
    @Published var theme = UserDefaults.standard.string(forKey: "theme") ?? "system"
    private var user = "local"
    var didLike: ((Track, Bool) -> Void)?
    struct Saved: Codable { var playlist: [Track] = []; var favorites: [Track] = []; var recent: [Track] = []; var code: String? }
    private var file: URL { FileManager.musicRoot.appendingPathComponent("library-\(user).json") }
    func changeUser(_ uid: String?) {
        user = uid ?? "local"
        let value = (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode(Saved.self, from: $0) } ?? Saved()
        playlist = value.playlist; favorites = value.favorites; recent = value.recent; code = value.code
    }
    func save() {
        do { try JSONEncoder().encode(Saved(playlist: playlist, favorites: favorites, recent: recent, code: code)).write(to: file, options: .atomic) }
        catch { print("AmorX library write failed") }
    }
    func add(_ songs: [Track]) { playlist = Array(Track.unique(playlist + songs).prefix(1000)); save() }
    func like(_ track: Track) { if favorites.contains(where: { $0.id == track.id }) { favorites.removeAll { $0.id == track.id } } else { favorites.insert(track, at: 0) }; save(); didLike?(track, favorites.contains { $0.id == track.id }) }
    func remember(_ track: Track) { recent = Array(([track] + recent.filter { $0.id != track.id }).prefix(30)); save() }
}

final class Downloads: NSObject, ObservableObject, URLSessionDownloadDelegate {
    static let shared = Downloads()
    @Published private(set) var tracks: [Track] = []
    /// Songs that are resolving a link or receiving data, with progress 0...1. Refreshed four times a second.
    @Published private(set) var pending: [String: Double] = [:]
    /// Songs of the current run that are waiting for a free slot.
    @Published private(set) var queued: Set<String> = []
    @Published private(set) var batch = BatchProgress()
    /// True while the progress card is on screen: during a run of two or more songs and a few seconds after it.
    @Published private(set) var batchVisible = false
    @Published private(set) var failedTracks: [Track] = []
    @Published var issue: String?
    var backgroundCompletion: (() -> Void)?
    private(set) var lastFailure: String?
    private(set) var usedForegroundFallback = false
    private struct Transfer: Codable {
        let track: Track
        let url: URL
        var offset: Int64 = 0
        var total: Int64? = nil
        var attempts = 0
        var foreground: Bool? = nil
        /// Size of the next range request; shrinks on slow connections (see ChunkPlanner).
        var chunk: Int64? = nil
    }
    /// A failed range together with the error to show if it cannot be retried.
    private struct TransferProblem: Error { let failure: TransferFailure; let error: Error }
    private lazy var session: URLSession = {
        let config = URLSessionConfiguration.background(withIdentifier: "com.amorx.ios.downloads")
        config.isDiscretionary = false; config.sessionSendsLaunchEvents = true; config.waitsForConnectivity = true
        config.timeoutIntervalForRequest = 60; config.timeoutIntervalForResource = 900
        config.httpMaximumConnectionsPerHost = 12
        return URLSession(configuration: config, delegate: self, delegateQueue: .main)
    }()
    // Recover downloads while the app is running if the system transfer daemon
    // cannot start a background task. Keep the same range/file validation path.
    private lazy var foregroundSession: URLSession = {
        let config = URLSessionConfiguration.default
        config.waitsForConnectivity = true
        config.timeoutIntervalForRequest = 60; config.timeoutIntervalForResource = 900
        config.httpMaximumConnectionsPerHost = 12
        return URLSession(configuration: config, delegate: self, delegateQueue: .main)
    }()
    private struct ActiveTransfer { let task: URLSessionDownloadTask; let foreground: Bool }
    private var activeTasks: [String: ActiveTransfer] = [:]
    private var retiredTasks = Set<ObjectIdentifier>()
    private var isForeground = false
    private(set) var handoffCount = 0
    private(set) var usedBackgroundSession = false

    // Queue for runs of many songs. Links are resolved a few at a time, transfers are opened as many
    // as the connection can feed (ConcurrencyGovernor, up to 60), and everything else waits here.
    private static let resolveSlots = 6
    private var waiting: [Track] = []
    private var resolving = Set<String>()
    private var retrying = Set<String>()
    private var live: [String: Double] = [:]
    private var run = DownloadSession()
    private var governor = ConcurrencyGovernor()
    private var generation = 0
    private var hideToken = 0
    private var windowBytes: Int64 = 0
    private var speed = 0.0
    private var ticker: Task<Void, Never>?
    // The task description is JSON; decoding it on every progress callback is wasteful with many tasks.
    private var decoded: [ObjectIdentifier: Transfer] = [:]
    private var started: [ObjectIdentifier: Date] = [:]

    func setForeground(_ active: Bool) {
        guard isForeground != active else { return }
        isForeground = active
        // Restart only the current uncommitted range. Completed ranges stay on disk.
        for entry in Array(activeTasks.values) where entry.foreground != active {
            guard var work = transfer(entry.task) else { continue }
            retiredTasks.insert(ObjectIdentifier(entry.task))
            entry.task.cancel(); work.foreground = nil; handoffCount += 1
            do { try enqueue(work) } catch { fail(work.track, error) }
        }
    }
    private var localFiles: [String: URL] = [:]
    private var index: URL { FileManager.musicRoot.appendingPathComponent("downloads.json") }
    override init() {
        super.init()
        let files = (try? FileManager.default.contentsOfDirectory(at: FileManager.musicRoot, includingPropertiesForKeys: nil)) ?? []
        for file in files where ["m4a", "mp3", "aac", "wav", "aiff", "caf", "flac"].contains(file.pathExtension.lowercased()) {
            let id = file.deletingPathExtension().lastPathComponent
            if safe(id) { localFiles[id] = file }
        }
        tracks = ((try? Data(contentsOf: index)).flatMap { try? JSONDecoder().decode([Track].self, from: $0) } ?? []).filter { local($0) != nil }
    }
    func reconnect() {
        session.getAllTasks { tasks in DispatchQueue.main.async {
            for task in tasks where task.state != .completed && task.state != .canceling && !self.retiredTasks.contains(ObjectIdentifier(task)) {
                if let download = task as? URLSessionDownloadTask, let work = self.transfer(task), self.activeTasks[work.track.id] == nil {
                    self.activeTasks[work.track.id] = ActiveTransfer(task: download, foreground: false)
                    self.pending[work.track.id] = work.total.map { Double(work.offset) / Double(max(1, $0)) } ?? 0
                    // Downloads that kept running while the app was closed belong to the progress card too.
                    if self.run.isIdle { self.failedTracks = []; self.hideToken &+= 1 }
                    self.run.add([work.track.id]); self.batchVisible = self.run.total >= 2
                    self.startTicker(); self.publishBatch()
                    if self.isForeground { self.isForeground = false; self.setForeground(true) }
                }
            }
        } }
    }
    private func safe(_ id: String) -> Bool { id.range(of: "^[A-Za-z0-9_-]{1,80}$", options: .regularExpression) != nil }
    private func part(_ track: Track) -> URL { FileManager.musicRoot.appendingPathComponent(track.id + ".part") }
    func local(_ track: Track) -> URL? { localFiles[track.id] }

    /// One song, started ahead of anything still waiting in a bigger run.
    @MainActor func download(_ track: Track) async { enqueueRun([track], front: true) }
    /// Any number of songs. They are all accepted at once; the pipeline opens transfers as fast as the connection allows.
    @MainActor func downloadAll(_ list: [Track]) async { enqueueRun(list, front: false) }

    /// Stops everything, removes unfinished files and clears the progress card.
    @MainActor func cancelAll() {
        generation &+= 1; hideToken &+= 1
        let unfinished = Set(activeTasks.keys).union(resolving).union(retrying)
        for entry in activeTasks.values { retiredTasks.insert(ObjectIdentifier(entry.task)); entry.task.cancel() }
        activeTasks.removeAll(); resolving.removeAll(); retrying.removeAll(); waiting.removeAll()
        for id in unfinished { try? FileManager.default.removeItem(at: FileManager.musicRoot.appendingPathComponent(id + ".part")) }
        queued = []; pending = [:]; live = [:]; failedTracks = []
        run.reset(); batch = BatchProgress(); batchVisible = false; speed = 0
    }
    /// Starts the songs that failed in the last run again.
    @MainActor func retryFailed() {
        let again = failedTracks
        failedTracks = []; hideToken &+= 1
        enqueueRun(again, front: false)
    }
    @MainActor func dismissSummary() {
        guard run.isIdle else { return }
        hideToken &+= 1; batchVisible = false; failedTracks = []
    }

    private func enqueueRun(_ list: [Track], front: Bool) {
        let fresh = Track.unique(list).filter { safe($0.id) && local($0) == nil && pending[$0.id] == nil && !queued.contains($0.id) && !run.contains($0.id) }
        guard !fresh.isEmpty else { return }
        if run.isIdle { failedTracks = []; hideToken &+= 1 }
        run.add(fresh.map(\.id))
        waiting = front ? fresh + waiting : waiting + fresh
        queued.formUnion(fresh.map(\.id))
        batchVisible = run.total >= 2
        publishBatch(); startTicker(); pump()
    }
    private func pump() {
        while !waiting.isEmpty, resolving.count < Self.resolveSlots, activeTasks.count + resolving.count + retrying.count < governor.limit {
            let track = waiting.removeFirst()
            queued.remove(track.id)
            resolving.insert(track.id); pending[track.id] = 0; live[track.id] = 0
            let token = generation
            Task { @MainActor in await self.begin(track, token: token) }
        }
    }
    @MainActor private func begin(_ track: Track, token: Int) async {
        do {
            let url = try await resolve(track)
            guard token == generation else { return }
            resolving.remove(track.id)
            try? FileManager.default.removeItem(at: part(track))
            try enqueue(Transfer(track: track, url: url))
            pump()
        } catch {
            guard token == generation else { return }
            resolving.remove(track.id)
            fail(track, error)
        }
    }
    /// Link extraction hits the network too, so a dropped connection there is retried like a transfer.
    private func resolve(_ track: Track) async throws -> URL {
        var used = 0
        while true {
            do { return try await MusicSearch.stream(track) }
            catch {
                let failure = error as NSError
                guard failure.domain == NSURLErrorDomain,
                      case let .retry(delay, _) = RetryPolicy.decide(.network(code: failure.code), retriesUsed: used) else { throw error }
                used += 1
                await AudioLinkCache.shared.invalidate(track.id)
                try await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
            }
        }
    }

    // MARK: progress

    private var isIdle: Bool { waiting.isEmpty && resolving.isEmpty && retrying.isEmpty && activeTasks.isEmpty }
    private func startTicker() {
        guard ticker == nil else { return }
        ticker = Task { @MainActor [weak self] in
            var beat = 0
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 250_000_000)
                guard let self = self else { return }
                beat += 1
                self.tick(everySecond: beat % 4 == 0)
                if self.isIdle { self.speed = 0; self.publishBatch(); self.ticker = nil; return }
            }
        }
    }
    private func tick(everySecond: Bool) {
        let instant = Double(windowBytes) / 0.25
        windowBytes = 0
        speed = speed == 0 ? instant : speed * 0.75 + instant * 0.25
        // One published change per tick instead of one per received packet.
        var shown = pending
        for id in pending.keys { if let value = live[id], shown[id] != value { shown[id] = value } }
        if shown != pending { pending = shown }
        if everySecond { governor.observe(bytesPerSecond: speed, transferring: activeTasks.count) }
        publishBatch(); pump()
    }
    private func publishBatch() {
        let mine = activeTasks.keys.filter { run.contains($0) }
        let snapshot = run.snapshot(running: mine.count, partial: mine.reduce(0) { $0 + (live[$1] ?? 0) }, bytesPerSecond: speed)
        if snapshot != batch { batch = snapshot }
    }
    private func markDone(_ track: Track, success: Bool) {
        let counted = run.contains(track.id)
        run.complete(track.id, success: success)
        guard counted else { return }
        if run.isIdle { finishRun() } else { publishBatch() }
    }
    private func finishRun() {
        publishBatch()
        guard run.total >= 2 else { batchVisible = false; return }
        batchVisible = true
        guard run.failed == 0 else { return }   // failures stay on screen until dismissed or retried
        hideToken &+= 1
        let token = hideToken
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 4_000_000_000)
            if token == self.hideToken { self.dismissSummary() }
        }
    }

    #if targetEnvironment(simulator)
    @MainActor func verifyFixture(_ track: Track, url: URL) async -> URL? {
        guard LayoutPreview.isActive, url.host == "127.0.0.1" else { return nil }
        pending[track.id] = 0; lastFailure = nil; usedForegroundFallback = false; usedBackgroundSession = false; handoffCount = 0
        do { try enqueue(Transfer(track: track, url: url)) } catch { fail(track, error) }
        if url.path == "/handoff" {
            try? await Task.sleep(nanoseconds: 150_000_000); setForeground(false)
            try? await Task.sleep(nanoseconds: 150_000_000); setForeground(true)
        }
        let deadline = Date().addingTimeInterval(80)
        while pending[track.id] != nil && Date() < deadline { try? await Task.sleep(nanoseconds: 100_000_000) }
        return local(track)
    }
    #endif
    private func enqueue(_ work: Transfer) throws {
        var request = URLRequest(url: work.url, timeoutInterval: 60)
        request.setValue(AudioByteRange.request(offset: work.offset, chunkSize: work.chunk ?? ChunkPlanner.maximum, total: work.total), forHTTPHeaderField: "Range")
        request.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        let foreground = work.foreground == true || isForeground
        if !foreground { usedBackgroundSession = true }
        let transport = foreground ? foregroundSession : session
        let task = transport.downloadTask(with: request)
        task.priority = URLSessionTask.highPriority
        task.taskDescription = String(decoding: try JSONEncoder().encode(work), as: UTF8.self)
        decoded[ObjectIdentifier(task)] = work; started[ObjectIdentifier(task)] = Date()
        activeTasks[work.track.id] = ActiveTransfer(task: task, foreground: foreground)
        task.resume()
        startTicker()
    }

    func remove(_ track: Track) {
        if let url = local(track) { try? FileManager.default.removeItem(at: url) }
        localFiles.removeValue(forKey: track.id)
        tracks.removeAll { $0.id == track.id }; save()
    }
    func importAudio(_ url: URL) throws -> Track {
        let allowed = url.startAccessingSecurityScopedResource(); defer { if allowed { url.stopAccessingSecurityScopedResource() } }
        let id = "local_" + UUID().uuidString.lowercased()
        let track = Track(id: id, title: url.deletingPathExtension().lastPathComponent, artist: "Локальный файл")
        let suffix = url.pathExtension.lowercased()
        guard ["m4a", "mp3", "aac", "wav", "aiff", "caf", "flac"].contains(suffix) else { throw AppIssue("Этот формат аудио не поддерживается") }
        let destination = FileManager.musicRoot.appendingPathComponent(id + "." + suffix)
        try FileManager.default.copyItem(at: url, to: destination)
        localFiles[track.id] = destination
        tracks.insert(track, at: 0); save(); return track
    }
    private func save() { do { try JSONEncoder().encode(tracks).write(to: index, options: .atomic) } catch { issue = "Не удалось сохранить список скачанного" } }
    private func transfer(_ task: URLSessionTask) -> Transfer? {
        if let known = decoded[ObjectIdentifier(task)] { return known }
        guard let data = task.taskDescription?.data(using: .utf8) else { return nil }
        var value = try? JSONDecoder().decode(Transfer.self, from: data)
        // Adopt downloads already running when upgrading from 1327.
        if value == nil, let track = try? JSONDecoder().decode(Track.self, from: data), let url = task.originalRequest?.url { value = Transfer(track: track, url: url) }
        if let value = value { decoded[ObjectIdentifier(task)] = value }
        return value
    }
    private func fail(_ track: Track, _ error: Error) {
        lastFailure = String(describing: error)
        let id = track.id
        activeTasks.removeValue(forKey: id); resolving.remove(id); retrying.remove(id)
        live.removeValue(forKey: id); pending.removeValue(forKey: id)
        try? FileManager.default.removeItem(at: part(track))
        // Inside a run the card reports failures; one alert per song would bury the screen.
        if run.contains(id), run.total >= 2 { failedTracks.append(track) }
        else { issue = "«\(track.title)»: \(error.localizedDescription)" }
        markDone(track, success: false)
        pump()
    }
    /// Retries a range after a pause, or gives up. Finished ranges stay on disk and are not fetched again.
    private func scheduleRetry(_ work: Transfer, after failure: TransferFailure, error: Error) {
        switch RetryPolicy.decide(failure, retriesUsed: work.attempts) {
        case .giveUp:
            fail(work.track, error)
        case let .retry(delay, refresh):
            var next = work
            next.attempts += 1; next.chunk = ChunkPlanner.afterFailure(work.chunk)
            let id = work.track.id, token = generation
            retrying.insert(id)
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(delay * 1_000_000_000))
                guard token == self.generation, self.retrying.contains(id) else { return }
                do {
                    if refresh {
                        // A new link may point at another stream, so the song starts again from the first byte.
                        await AudioLinkCache.shared.invalidate(id)
                        let url = try await self.resolve(work.track)
                        guard token == self.generation, self.retrying.contains(id) else { return }
                        try? FileManager.default.removeItem(at: self.part(work.track))
                        var fresh = Transfer(track: work.track, url: url)
                        fresh.attempts = next.attempts; fresh.foreground = work.foreground; fresh.chunk = next.chunk
                        self.live[id] = 0
                        self.retrying.remove(id); try self.enqueue(fresh)
                    } else {
                        self.retrying.remove(id); try self.enqueue(next)
                    }
                } catch {
                    guard token == self.generation else { return }
                    self.retrying.remove(id); self.fail(work.track, error)
                }
            }
        }
    }
    private func finish(_ work: Transfer, file: URL) throws {
        let target = FileManager.musicRoot.appendingPathComponent(work.track.id + ".m4a")
        if FileManager.default.fileExists(atPath: target.path) { try FileManager.default.removeItem(at: target) }
        try FileManager.default.moveItem(at: file, to: target)
        if file != part(work.track) { try? FileManager.default.removeItem(at: part(work.track)) }
        localFiles[work.track.id] = target
        tracks = Track.unique(tracks + [work.track]); save()
        pending.removeValue(forKey: work.track.id); live.removeValue(forKey: work.track.id); retrying.remove(work.track.id)
        markDone(work.track, success: true)
        if let source = work.track.artwork { Task { _ = await QualityArtworkStore.shared.data(source, persist: true) } }
        pump()
    }
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64, totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard !retiredTasks.contains(ObjectIdentifier(downloadTask)), let work = transfer(downloadTask) else { return }
        windowBytes += bytesWritten
        let response = downloadTask.response as? HTTPURLResponse
        let total = work.total ?? response?.value(forHTTPHeaderField: "Content-Range")?.split(separator: "/").last.flatMap { Int64($0) }
        // Stored quietly; tick() publishes it, so a fast link cannot redraw the lists on every packet.
        if let total = total, total > 0 { live[work.track.id] = min(1, Double(work.offset + totalBytesWritten) / Double(total)) }
        else if response?.statusCode == 200, totalBytesExpectedToWrite > 0 { live[work.track.id] = Double(totalBytesWritten) / Double(totalBytesExpectedToWrite) }
    }
    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard !retiredTasks.contains(ObjectIdentifier(downloadTask)), var work = transfer(downloadTask), safe(work.track.id) else { return }
        if activeTasks[work.track.id]?.task === downloadTask { activeTasks.removeValue(forKey: work.track.id) }
        guard let response = downloadTask.response as? HTTPURLResponse else {
            scheduleRetry(work, after: .network(code: NSURLErrorBadServerResponse), error: AppIssue("Нет ответа сервера")); return
        }
        if !(200...299).contains(response.statusCode) {
            let wait = response.value(forHTTPHeaderField: "Retry-After").flatMap { Double($0) }
            scheduleRetry(work, after: .http(status: response.statusCode, retryAfter: wait), error: AppIssue("Не удалось скачать аудио (\(response.statusCode))")); return
        }
        do {
            let length = Int64(try location.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
            guard length > 0 else { throw TransferProblem(failure: .network(code: NSURLErrorBadServerResponse), error: AppIssue("Сервер вернул пустой аудиофайл")) }
            if response.statusCode == 200 { try finish(work, file: location); return }
            guard response.statusCode == 206,
                  let range = AudioByteRange(response.value(forHTTPHeaderField: "Content-Range"), offset: work.offset, received: length) else {
                throw TransferProblem(failure: .unusable, error: AppIssue("Не удалось скачать аудио (\(response.statusCode))"))
            }
            let target = part(work.track)
            if work.offset == 0 { try? FileManager.default.removeItem(at: target); try FileManager.default.moveItem(at: location, to: target) }
            else {
                let actual = Int64(try target.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0)
                guard actual == work.offset, work.total == range.total else { throw TransferProblem(failure: .damagedPartial, error: AppIssue("Загрузка прервалась. Повторите скачивание")) }
                let input = try FileHandle(forReadingFrom: location), output = try FileHandle(forWritingTo: target)
                defer { try? input.close(); try? output.close() }
                try output.seekToEnd()
                while let bytes = try input.read(upToCount: 64 * 1024), !bytes.isEmpty { try output.write(contentsOf: bytes) }
                try output.synchronize()
            }
            if range.complete { try finish(work, file: target) }
            else {
                work.offset = range.end + 1; work.total = range.total; work.attempts = 0
                // Size the next piece from how fast this one arrived.
                if let begun = started[ObjectIdentifier(downloadTask)], Date().timeIntervalSince(begun) > 0.05 {
                    work.chunk = ChunkPlanner.size(forSpeed: Double(length) / Date().timeIntervalSince(begun))
                }
                try enqueue(work)
            }
        } catch let problem as TransferProblem {
            scheduleRetry(work, after: problem.failure, error: problem.error)
        } catch { fail(work.track, error) }
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        let key = ObjectIdentifier(task)
        let known = decoded.removeValue(forKey: key)
        started.removeValue(forKey: key)
        if retiredTasks.remove(key) != nil { return }
        guard var work = known ?? transfer(task) else { return }
        decoded.removeValue(forKey: key)
        if activeTasks[work.track.id]?.task === task { activeTasks.removeValue(forKey: work.track.id) }
        guard let error = error else { return }
        let failure = error as NSError
        if session.configuration.identifier != nil, failure.domain == NSURLErrorDomain, failure.code == NSURLErrorUnknown {
            // Changing transport is separate from the retry/link refresh policy.
            work.foreground = true; usedForegroundFallback = true
            do { try enqueue(work) } catch { fail(work.track, error) }
        } else { scheduleRetry(work, after: .network(code: failure.code), error: error) }
    }
    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        let done = backgroundCompletion; backgroundCompletion = nil; done?()
    }
}
