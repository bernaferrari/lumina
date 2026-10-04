import CoreMedia
import Foundation

/// One serial owner for capture configuration, bounded latest-frame delivery and stop.
final class LuminaHostCaptureOwner {
    private enum Phase {
        case idle
        case active(UInt64)
        case stopping(UInt64)
    }
    private struct OfferedFrame {
        let epoch: UInt64
        let sample: CMSampleBuffer
        let consume: (CMSampleBuffer) -> Void
    }
    private let queue = DispatchQueue(label: "com.lumina.ios-host", qos: .userInitiated)
    private let queueKey = DispatchSpecificKey<Bool>()
    private var phase = Phase.idle
    private var generation: UInt64 = 0
    private let mailboxLock = NSLock()
    private var acceptedEpoch: UInt64?
    private var publishedGeneration: UInt64 = 0
    private var offered: OfferedFrame?
    private var drainScheduled = false

    init() { queue.setSpecific(key: queueKey, value: true) }
    var isRunning: Bool {
        mailboxLock.lock()
        defer { mailboxLock.unlock() }
        return acceptedEpoch != nil
    }

    func begin(prepare: (UInt64) throws -> Void) throws -> UInt64 {
        try serial {
            switch phase {
            case .active(let epoch): return epoch
            case .stopping:
                throw NSError(
                    domain: "LuminaIosHost", code: 2,
                    userInfo: [NSLocalizedDescriptionKey: "Screen sharing is stopping. Try again in a moment."])
            case .idle: break
            }
            generation &+= 1
            let epoch = generation
            try prepare(epoch)
            phase = .active(epoch)
            mailboxLock.lock()
            acceptedEpoch = epoch
            publishedGeneration = epoch
            mailboxLock.unlock()
            return epoch
        }
    }

    func perform(epoch: UInt64, _ operation: @escaping () -> Void) {
        queue.async { [self] in
            guard case .active(let current) = phase, current == epoch else { return }
            operation()
        }
    }

    func offer(epoch: UInt64, sample: CMSampleBuffer, consume: @escaping (CMSampleBuffer) -> Void) {
        mailboxLock.lock()
        guard acceptedEpoch == epoch else {
            mailboxLock.unlock()
            return
        }
        offered = OfferedFrame(epoch: epoch, sample: sample, consume: consume)
        let schedule = !drainScheduled
        drainScheduled = true
        mailboxLock.unlock()
        if schedule { queue.async { [self] in drainNext() } }
    }

    @discardableResult
    func stop(epoch: UInt64? = nil, teardown: () -> Void) -> UInt64? {
        serial {
            guard case .active(let current) = phase, epoch == nil || epoch == current else { return nil }
            generation &+= 1
            let stopping = generation
            phase = .stopping(stopping)
            mailboxLock.lock()
            acceptedEpoch = nil
            publishedGeneration = stopping
            offered = nil
            mailboxLock.unlock()
            teardown()
            return stopping
        }
    }

    func finishedStopping(epoch: UInt64) {
        serial { if case .stopping(let current) = phase, current == epoch { phase = .idle } }
    }

    func isCurrent(epoch: UInt64) -> Bool {
        mailboxLock.lock()
        defer { mailboxLock.unlock() }
        return publishedGeneration == epoch
    }

    func serial<T>(_ operation: () throws -> T) rethrows -> T {
        if DispatchQueue.getSpecific(key: queueKey) == true { return try operation() }
        return try queue.sync(execute: operation)
    }

    private func drainNext() {
        mailboxLock.lock()
        let frame = offered
        offered = nil
        mailboxLock.unlock()
        if let frame, case .active(let current) = phase, current == frame.epoch { frame.consume(frame.sample) }
        mailboxLock.lock()
        let again = offered != nil
        drainScheduled = again
        mailboxLock.unlock()
        // Yield after one encode so queued stop/configuration cannot starve.
        if again { queue.async { [self] in drainNext() } }
    }
}
