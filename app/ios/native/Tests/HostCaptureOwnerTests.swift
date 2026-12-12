import CoreMedia
import XCTest

final class HostCaptureOwnerTests: XCTestCase {
    private func makeDummySampleBuffer(ptsUs: Int64) throws -> CMSampleBuffer {
        var formatDesc: CMFormatDescription?
        let status = CMFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            mediaType: kCMMediaType_Video,
            mediaSubType: kCMVideoCodecType_H264,
            extensions: nil,
            formatDescriptionOut: &formatDesc
        )
        XCTAssertEqual(status, noErr)
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMTime(value: ptsUs, timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        var sample: CMSampleBuffer?
        let sampleStatus = CMSampleBufferCreate(
            allocator: kCFAllocatorDefault,
            dataBuffer: nil,
            dataReady: true,
            makeDataReadyCallback: nil,
            refcon: nil,
            formatDescription: formatDesc,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 0,
            sampleSizeArray: nil,
            sampleBufferOut: &sample
        )
        XCTAssertEqual(sampleStatus, noErr)
        return try XCTUnwrap(sample)
    }

    func testLifecycleBeginStopAndRestart() throws {
        let owner = LuminaHostCaptureOwner()
        XCTAssertFalse(owner.isRunning)

        var prepareCalls = 0
        let firstEpoch = try owner.begin { epoch in
            prepareCalls += 1
            XCTAssertGreaterThan(epoch, 0)
            // Re-entrant serial access inside prepare must not deadlock.
            XCTAssertEqual(owner.serial { 42 }, 42)
        }
        XCTAssertTrue(owner.isRunning)
        XCTAssertTrue(owner.isCurrent(epoch: firstEpoch))
        XCTAssertEqual(prepareCalls, 1)

        // Idempotent begin while already active returns the same epoch without re-running prepare.
        let sameEpoch = try owner.begin { _ in
            prepareCalls += 1
        }
        XCTAssertEqual(sameEpoch, firstEpoch)
        XCTAssertEqual(prepareCalls, 1)

        // Stopping with a mismatched epoch is a no-op.
        var teardownCalls = 0
        XCTAssertNil(owner.stop(epoch: firstEpoch + 99) { teardownCalls += 1 })
        XCTAssertTrue(owner.isRunning)
        XCTAssertEqual(teardownCalls, 0)

        // Stopping the active epoch transitions to .stopping and runs teardown.
        let stopEpoch = try XCTUnwrap(owner.stop(epoch: firstEpoch) { teardownCalls += 1 })
        XCTAssertEqual(teardownCalls, 1)
        XCTAssertFalse(owner.isRunning)
        XCTAssertFalse(owner.isCurrent(epoch: firstEpoch))
        XCTAssertTrue(owner.isCurrent(epoch: stopEpoch))

        // Starting again while stopping is refused with code 2.
        XCTAssertThrowsError(try owner.begin { _ in }) { error in
            let nsError = error as NSError
            XCTAssertEqual(nsError.domain, "LuminaIosHost")
            XCTAssertEqual(nsError.code, 2)
        }

        // Wrong stopping epoch does not clear stopping state.
        owner.finishedStopping(epoch: stopEpoch + 1)
        XCTAssertThrowsError(try owner.begin { _ in })

        // Matching stopping epoch returns to idle so a new session can start.
        owner.finishedStopping(epoch: stopEpoch)
        let secondEpoch = try owner.begin { _ in prepareCalls += 1 }
        XCTAssertGreaterThan(secondEpoch, stopEpoch)
        XCTAssertTrue(owner.isRunning)
        XCTAssertEqual(prepareCalls, 2)
    }

    func testFailedPrepareLeavesOwnerIdle() throws {
        let owner = LuminaHostCaptureOwner()
        struct Boom: Error {}

        XCTAssertThrowsError(try owner.begin { _ in throw Boom() })
        XCTAssertFalse(owner.isRunning)

        let epoch = try owner.begin { _ in }
        XCTAssertTrue(owner.isRunning)
        XCTAssertTrue(owner.isCurrent(epoch: epoch))
    }

    func testPerformDropsStaleEpochWork() throws {
        let owner = LuminaHostCaptureOwner()
        let epoch = try owner.begin { _ in }

        let activeRan = expectation(description: "active epoch perform ran")
        owner.perform(epoch: epoch) {
            activeRan.fulfill()
        }
        wait(for: [activeRan], timeout: 2.0)

        var staleRan = false
        owner.perform(epoch: epoch + 1) {
            staleRan = true
        }
        let drain = expectation(description: "queue drained")
        owner.perform(epoch: epoch) {
            drain.fulfill()
        }
        wait(for: [drain], timeout: 2.0)
        XCTAssertFalse(staleRan)
    }

    func testOfferCoalescesLatestFrameAndRejectsStaleEpoch() throws {
        let owner = LuminaHostCaptureOwner()
        let epoch = try owner.begin { _ in }

        let staleSample = try makeDummySampleBuffer(ptsUs: 100)
        var staleConsumed = false
        owner.offer(epoch: epoch + 1, sample: staleSample) { _ in
            staleConsumed = true
        }

        let firstStarted = expectation(description: "first frame entered consumer")
        let releaseFirst = DispatchSemaphore(value: 0)
        let latestConsumed = expectation(description: "latest frame consumed")
        var consumedPts: [Int64] = []

        let s1 = try makeDummySampleBuffer(ptsUs: 1)
        let s2 = try makeDummySampleBuffer(ptsUs: 2)
        let s3 = try makeDummySampleBuffer(ptsUs: 3)

        owner.offer(epoch: epoch, sample: s1) { buf in
            consumedPts.append(CMSampleBufferGetPresentationTimeStamp(buf).value)
            firstStarted.fulfill()
            releaseFirst.wait()
        }
        wait(for: [firstStarted], timeout: 2.0)

        // While s1 is consuming on the serial queue, offer s2 then s3; s2 must be overwritten by s3.
        owner.offer(epoch: epoch, sample: s2) { buf in
            consumedPts.append(CMSampleBufferGetPresentationTimeStamp(buf).value)
        }
        owner.offer(epoch: epoch, sample: s3) { buf in
            consumedPts.append(CMSampleBufferGetPresentationTimeStamp(buf).value)
            latestConsumed.fulfill()
        }
        releaseFirst.signal()
        wait(for: [latestConsumed], timeout: 2.0)

        XCTAssertFalse(staleConsumed)
        XCTAssertEqual(consumedPts, [1, 3])
    }
}
