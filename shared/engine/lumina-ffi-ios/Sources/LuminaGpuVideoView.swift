import AVFoundation
import CoreMedia
import CoreVideo
import UIKit

@objc public class LuminaGpuVideoView: UIView {
    @objc public let displayLayer = AVSampleBufferDisplayLayer()
    private let pendingLock = NSLock()
    private var pending: (CVPixelBuffer, Int64)?
    private var drainScheduled = false
    private var attachmentEpoch: UInt64 = 0

    func beginAttachment() -> UInt64 {
        pendingLock.lock()
        attachmentEpoch &+= 1
        pending = nil
        drainScheduled = false
        let epoch = attachmentEpoch
        pendingLock.unlock()
        flush(epoch: epoch)
        return epoch
    }

    func offerDecoded(pixelBuffer: CVPixelBuffer, timestampUs: Int64, epoch: UInt64) -> Bool {
        pendingLock.lock()
        guard attachmentEpoch == epoch else { pendingLock.unlock(); return false }
        pending = (pixelBuffer, timestampUs)
        let schedule = !drainScheduled
        drainScheduled = true
        pendingLock.unlock()
        if schedule {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.pendingLock.lock()
                defer { self.pendingLock.unlock() }
                guard self.attachmentEpoch == epoch else { return }
                let next = self.pending
                self.pending = nil
                self.drainScheduled = false
                if let next { self.enqueue(pixelBuffer: next.0, timestampUs: next.1) }
            }
        }
        return true
    }

    func resetDecodedFrames(epoch: UInt64) {
        pendingLock.lock()
        guard attachmentEpoch == epoch else { pendingLock.unlock(); return }
        attachmentEpoch &+= 1
        pending = nil
        drainScheduled = false
        let retiredEpoch = attachmentEpoch
        pendingLock.unlock()
        flush(epoch: retiredEpoch)
    }

    private func flush(epoch: UInt64) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.pendingLock.lock()
            defer { self.pendingLock.unlock() }
            guard self.attachmentEpoch == epoch else { return }
            self.displayLayer.flushAndRemoveImage()
        }
    }

    public override init(frame: CGRect) {
        super.init(frame: frame)
        displayLayer.videoGravity = .resizeAspect
        displayLayer.frame = bounds
        layer.addSublayer(displayLayer)
        backgroundColor = .black
        isOpaque = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        return nil
    }

    public override func layoutSubviews() {
        super.layoutSubviews()
        displayLayer.frame = bounds
    }

    private func enqueue(pixelBuffer: CVPixelBuffer, timestampUs: Int64) {
        if displayLayer.status == .failed {
            displayLayer.flushAndRemoveImage()
        }
        guard displayLayer.isReadyForMoreMediaData else { return }
        var format: CMVideoFormatDescription?
        let formatStatus = CMVideoFormatDescriptionCreateForImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescriptionOut: &format
        )
        guard formatStatus == noErr, let format else { return }
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMTime(value: timestampUs, timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        var sample: CMSampleBuffer?
        let sampleStatus = CMSampleBufferCreateReadyWithImageBuffer(
            allocator: kCFAllocatorDefault,
            imageBuffer: pixelBuffer,
            formatDescription: format,
            sampleTiming: &timing,
            sampleBufferOut: &sample
        )
        guard sampleStatus == noErr, let sample else { return }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) {
            let dictionary = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dictionary, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        displayLayer.enqueue(sample)
    }
}

/// A decoder owns its presentation target; queued UI work carries its attachment epoch.
public class LuminaPresentTarget {
    private let lock = NSLock()
    private weak var view: LuminaGpuVideoView?
    private var epoch: UInt64 = 0

    func attach(_ next: LuminaGpuVideoView) {
        lock.lock()
        defer { lock.unlock() }
        if view === next { return }
        view?.resetDecodedFrames(epoch: epoch)
        epoch = next.beginAttachment()
        view = next
    }

    func detach() {
        lock.lock()
        defer { lock.unlock() }
        view?.resetDecodedFrames(epoch: epoch)
        view = nil
    }

    func enqueue(pixelBuffer: CVPixelBuffer, timestampUs: Int64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return view?.offerDecoded(pixelBuffer: pixelBuffer, timestampUs: timestampUs, epoch: epoch) ?? false
    }
}
