import XCTest
@testable import AmorXCore

final class DownloadPolicyTests: XCTestCase {
    func testTemporaryFailuresRetryWithGrowingPauseAndGiveUpAfterFourRetries() {
        XCTAssertEqual([1, 2, 3, 4].map { RetryPolicy.backoff(retry: $0) }, [1, 4, 9, 16])
        XCTAssertEqual(RetryPolicy.decide(.network(code: -1001), retriesUsed: 0), .retry(after: 1, refreshLink: false))
        XCTAssertEqual(RetryPolicy.decide(.network(code: -1005), retriesUsed: 1), .retry(after: 4, refreshLink: true))
        XCTAssertEqual(RetryPolicy.decide(.http(status: 503, retryAfter: nil), retriesUsed: 2), .retry(after: 9, refreshLink: true))
        XCTAssertEqual(RetryPolicy.decide(.network(code: -1001), retriesUsed: 4), .giveUp)
    }

    func testExpiredLinksAreRefreshedAndRateLimitsAreRespected() {
        XCTAssertEqual(RetryPolicy.decide(.http(status: 403, retryAfter: nil), retriesUsed: 0), .retry(after: 0.5, refreshLink: true))
        XCTAssertEqual(RetryPolicy.decide(.http(status: 410, retryAfter: nil), retriesUsed: 1), .retry(after: 4, refreshLink: true))
        XCTAssertEqual(RetryPolicy.decide(.http(status: 429, retryAfter: nil), retriesUsed: 0), .retry(after: 15, refreshLink: false))
        XCTAssertEqual(RetryPolicy.decide(.http(status: 429, retryAfter: 900), retriesUsed: 0), .retry(after: 120, refreshLink: false))
        XCTAssertEqual(RetryPolicy.decide(.damagedPartial, retriesUsed: 0), .retry(after: 0.5, refreshLink: true))
    }

    func testBrokenResponsesAndCancellationAreNeverRetried() {
        XCTAssertEqual(RetryPolicy.decide(.unusable, retriesUsed: 0), .giveUp)
        XCTAssertEqual(RetryPolicy.decide(.network(code: -999), retriesUsed: 0), .giveUp)
        XCTAssertEqual(RetryPolicy.decide(.http(status: 401, retryAfter: nil), retriesUsed: 0), .giveUp)
        XCTAssertEqual(RetryPolicy.decide(.http(status: 200, retryAfter: nil), retriesUsed: 0), .giveUp)
    }

    func testChunksShrinkOnSlowLinksAndKeepTwoMegabytesOnFastOnes() {
        XCTAssertEqual(ChunkPlanner.size(forSpeed: nil), 2 * 1024 * 1024)
        XCTAssertEqual(ChunkPlanner.size(forSpeed: 50_000_000), 2 * 1024 * 1024)
        XCTAssertEqual(ChunkPlanner.size(forSpeed: 110 * 1024), 2 * 1024 * 1024)
        XCTAssertEqual(ChunkPlanner.size(forSpeed: 40 * 1024), 768 * 1024)   // 20 s of data, aligned to 64 KB
        XCTAssertEqual(ChunkPlanner.size(forSpeed: 1), ChunkPlanner.minimum)
        XCTAssertEqual(ChunkPlanner.size(forSpeed: .nan), ChunkPlanner.maximum)
        XCTAssertEqual(ChunkPlanner.afterFailure(nil), 1024 * 1024)
        XCTAssertEqual(ChunkPlanner.afterFailure(ChunkPlanner.minimum), ChunkPlanner.minimum)
        // Every planned size must still be a valid range request.
        XCTAssertEqual(AudioByteRange.request(offset: 0, chunkSize: ChunkPlanner.size(forSpeed: 40 * 1024)), "bytes=0-786431")
    }

    func testGovernorOpensUpToSixtyOnFastLinksAndBacksOffOnSlowOnes() {
        var fast = ConcurrencyGovernor()
        XCTAssertEqual(fast.limit, 8)
        for _ in 0..<12 { fast.observe(bytesPerSecond: 20_000_000, transferring: fast.limit) }
        XCTAssertEqual(fast.limit, ConcurrencyGovernor.ceiling)

        var slow = ConcurrencyGovernor()
        for _ in 0..<12 { slow.observe(bytesPerSecond: 150 * 1024, transferring: slow.limit) }
        XCTAssertEqual(slow.limit, 4)   // about 37 KB/s per song, just inside the comfortable band
        XCTAssertGreaterThanOrEqual(slow.limit, ConcurrencyGovernor.floor)

        var idle = ConcurrencyGovernor()
        idle.observe(bytesPerSecond: 0, transferring: 0)
        idle.observe(bytesPerSecond: 20_000_000, transferring: 3)   // queue not saturated: no growth
        XCTAssertEqual(idle.limit, 8)
        var middle = ConcurrencyGovernor(start: 20)
        middle.observe(bytesPerSecond: 60 * 1024 * 20, transferring: 20)   // 60 KB/s each: hold
        XCTAssertEqual(middle.limit, 20)
    }

    func testBatchProgressNeverReachesOneHundredBeforeTheLastSong() {
        var batch = BatchProgress(total: 4, finished: 1, failed: 1, running: 2, partial: 1.0)
        XCTAssertEqual(batch.fraction, 0.75, accuracy: 0.0001)
        XCTAssertEqual(batch.percent, 75)
        XCTAssertEqual(batch.queued, 0); XCTAssertTrue(batch.isActive)
        batch.partial = 1.99; XCTAssertEqual(batch.percent, 99)
        batch.partial = 9; XCTAssertEqual(batch.fraction, 1, accuracy: 0.0001)   // capped by running songs
        XCTAssertEqual(BatchProgress(total: 64, finished: 12, running: 8).queued, 44)
        XCTAssertEqual(BatchProgress().fraction, 0)
        XCTAssertFalse(BatchProgress(total: 3, finished: 2, failed: 1).isActive)
        XCTAssertEqual(BatchProgress(total: 3, finished: 2, failed: 1).percent, 100)
    }

    func testSessionCountsEachSongOnceAndStartsFreshAfterFinishing() {
        var session = DownloadSession()
        XCTAssertEqual(session.add(["a", "b", "c"]), ["a", "b", "c"])
        XCTAssertEqual(session.add(["c", "d"]), ["d"])          // already queued songs are not counted twice
        session.complete("a", success: true)
        session.complete("a", success: true)                    // duplicate callback
        session.complete("zzz", success: true)                  // song that was never part of the run
        session.complete("b", success: false)
        XCTAssertEqual([session.total, session.finished, session.failed, session.openCount], [4, 1, 1, 2])
        XCTAssertFalse(session.isIdle)
        let snapshot = session.snapshot(running: 5, partial: 0.5, bytesPerSecond: 1000)
        XCTAssertEqual(snapshot.running, 2); XCTAssertEqual(snapshot.total, 4)
        session.complete("c", success: true); session.complete("d", success: true)
        XCTAssertTrue(session.isIdle); XCTAssertEqual(session.finished, 3)
        XCTAssertEqual(session.add(["x"]), ["x"])
        XCTAssertEqual([session.total, session.finished, session.failed], [1, 0, 0])
        session.reset(); XCTAssertTrue(session.isIdle); XCTAssertEqual(session.total, 0)
    }

    func testSpeedIsShownInRussianUnits() {
        XCTAssertEqual(SpeedLabel.text(0), "")
        XCTAssertEqual(SpeedLabel.text(800), "")
        XCTAssertEqual(SpeedLabel.text(850 * 1024), "850 КБ/с")
        XCTAssertEqual(SpeedLabel.text(1.5 * 1024 * 1024), "1,5 МБ/с")
        XCTAssertEqual(SpeedLabel.text(.infinity), "")
    }
}
