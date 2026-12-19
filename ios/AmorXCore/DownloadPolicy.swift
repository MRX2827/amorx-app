import Foundation

// Pure download rules shared by the app and the unit tests. Nothing here touches the network,
// the file system or UI, so every decision can be verified without a device.

/// Why one piece of a song could not be fetched. Only some failures are worth another attempt.
public enum TransferFailure: Equatable, Sendable {
    case http(status: Int, retryAfter: TimeInterval?)
    /// An NSURLError code such as a timeout or a dropped connection.
    case network(code: Int)
    /// Bytes already on disk do not match the server's file; start the song again.
    case damagedPartial
    /// Malformed range or empty body. Asking again returns the same answer.
    case unusable
}

public enum TransferRetry: Equatable, Sendable {
    case retry(after: TimeInterval, refreshLink: Bool)
    case giveUp
}

public enum RetryPolicy {
    /// Retries per range. The counter restarts after every range that arrives intact.
    public static let maxRetries = 4
    private static let permanentNetworkCodes: Set<Int> = [-999, -1000, -1002, -1100, -1101, -1102, -1103, -1202]

    /// 1, 4, 9, 16 seconds: patient enough for a weak signal, short enough to feel alive.
    public static func backoff(retry: Int) -> TimeInterval {
        let step = Double(max(1, min(retry, maxRetries)))
        return step * step
    }

    public static func decide(_ failure: TransferFailure, retriesUsed: Int) -> TransferRetry {
        guard retriesUsed < maxRetries else { return .giveUp }
        let next = retriesUsed + 1
        let wait = backoff(retry: next)
        switch failure {
        case .unusable:
            return .giveUp
        case .damagedPartial:
            return .retry(after: 0.5, refreshLink: true)
        case let .http(status, retryAfter):
            switch status {
            case 403, 410:
                // Signed links expire; a fresh one usually fixes it at once.
                return .retry(after: next == 1 ? 0.5 : wait, refreshLink: true)
            case 404, 416:
                return .retry(after: wait, refreshLink: true)
            case 429:
                return .retry(after: min(120, max(wait, retryAfter ?? 15)), refreshLink: false)
            case 408, 425, 500...599:
                return .retry(after: wait, refreshLink: next >= 2)
            default:
                return .giveUp
            }
        case let .network(code):
            if permanentNetworkCodes.contains(code) { return .giveUp }
            return .retry(after: wait, refreshLink: next >= 2)
        }
    }
}

/// Picks how many bytes to ask for next. A slow connection gets smaller pieces so that a drop
/// costs seconds, not minutes; a fast one keeps the 2 MB piece size used by the Android app.
public enum ChunkPlanner {
    public static let maximum: Int64 = 2 * 1024 * 1024
    public static let minimum: Int64 = 256 * 1024
    public static let targetSeconds: Double = 20
    private static let step: Int64 = 64 * 1024

    public static func size(forSpeed bytesPerSecond: Double?) -> Int64 {
        guard let speed = bytesPerSecond, speed.isFinite, speed > 0 else { return maximum }
        let wanted = Int64(min(Double(maximum), speed * targetSeconds))
        return min(maximum, max(minimum, wanted / step * step))
    }

    public static func afterFailure(_ current: Int64?) -> Int64 {
        max(minimum, (current ?? maximum) / 2 / step * step)
    }
}

/// Decides how many songs may be in flight. It opens up to 60 on a fast connection, like Android,
/// and backs off on a slow one so finished songs keep arriving instead of 60 half-songs.
public struct ConcurrencyGovernor: Equatable, Sendable {
    public static let ceiling = 60
    public static let floor = 3
    public static let growAbove: Double = 96 * 1024
    public static let shrinkBelow: Double = 40 * 1024
    public private(set) var limit: Int

    public init(start: Int = 8) { limit = min(Self.ceiling, max(Self.floor, start)) }

    /// Call about once a second with the total speed and the number of songs actually receiving data.
    public mutating func observe(bytesPerSecond: Double, transferring: Int) {
        guard transferring > 0, bytesPerSecond.isFinite, bytesPerSecond >= 0 else { return }
        let share = bytesPerSecond / Double(transferring)
        if transferring >= limit - 1, share >= Self.growAbove {
            limit = min(Self.ceiling, limit + max(2, limit / 2))
        } else if transferring >= 5, share < Self.shrinkBelow {
            limit = max(Self.floor, min(limit, transferring) - 2)
        }
    }
}

public struct BatchProgress: Equatable, Sendable {
    public var total = 0
    public var finished = 0
    public var failed = 0
    public var running = 0
    /// Sum of the fractions (0...1) of songs that are downloading right now.
    public var partial = 0.0
    public var bytesPerSecond = 0.0
    public init(total: Int = 0, finished: Int = 0, failed: Int = 0, running: Int = 0, partial: Double = 0, bytesPerSecond: Double = 0) {
        self.total = total; self.finished = finished; self.failed = failed
        self.running = running; self.partial = partial; self.bytesPerSecond = bytesPerSecond
    }
    public var completed: Int { finished + failed }
    public var isActive: Bool { total > completed }
    public var queued: Int { max(0, total - completed - running) }
    public var fraction: Double {
        guard total > 0 else { return 0 }
        let live = min(max(0, partial), Double(running))
        return min(1, max(0, (Double(completed) + live) / Double(total)))
    }
    /// Rounded down so the label never says 100% before the last song is done.
    public var percent: Int { Int((fraction * 100).rounded(.down)) }
}

/// Bookkeeping for one run of downloads, from the first queued song to the last finished one.
public struct DownloadSession: Equatable, Sendable {
    public private(set) var total = 0
    public private(set) var finished = 0
    public private(set) var failed = 0
    private var open = Set<String>()
    public init() {}

    public var isIdle: Bool { open.isEmpty }
    public var openCount: Int { open.count }
    public func contains(_ id: String) -> Bool { open.contains(id) }

    /// Adds songs to the run. A new run starts from zero when the previous one is over.
    @discardableResult
    public mutating func add(_ ids: [String]) -> [String] {
        if open.isEmpty { total = 0; finished = 0; failed = 0 }
        var added: [String] = []
        for id in ids where open.insert(id).inserted { total += 1; added.append(id) }
        return added
    }

    /// Songs that were never added (a single manual download, a test fixture) are ignored.
    public mutating func complete(_ id: String, success: Bool) {
        guard open.remove(id) != nil else { return }
        if success { finished += 1 } else { failed += 1 }
    }

    public mutating func reset() { self = DownloadSession() }

    public func snapshot(running: Int, partial: Double, bytesPerSecond: Double) -> BatchProgress {
        BatchProgress(total: total, finished: finished, failed: failed, running: min(running, open.count), partial: partial, bytesPerSecond: bytesPerSecond)
    }
}

public enum SpeedLabel {
    /// "850 КБ/с" or "1,4 МБ/с"; empty while the speed is unknown.
    public static func text(_ bytesPerSecond: Double) -> String {
        guard bytesPerSecond.isFinite, bytesPerSecond >= 1024 else { return "" }
        if bytesPerSecond >= 1024 * 1024 {
            return String(format: "%.1f", bytesPerSecond / 1_048_576).replacingOccurrences(of: ".", with: ",") + " МБ/с"
        }
        return "\(Int(bytesPerSecond / 1024)) КБ/с"
    }
}
