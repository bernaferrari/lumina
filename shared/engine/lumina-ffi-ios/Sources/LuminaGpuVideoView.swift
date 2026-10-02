import AVFoundation
import CoreMedia
import CoreVideo
import UIKit

@objc public class LuminaGpuVideoView: UIView {
    @objc public let displayLayer = AVSampleBufferDisplayLayer()
    private let pendingLock = NSLock()
    private var pending: (CVPixelBuffer, Int64)?
    private var drainScheduled = false

    func offerDecoded(pixelBuffer: CVPixelBuffer, timestampUs: Int64) {
        pendingLock.lock()
        pending = (pixelBuffer, timestampUs)
        let schedule = !drainScheduled
        drainScheduled = true
        pendingLock.unlock()
        if schedule {
            DispatchQueue.main.async { [weak self] in
                guard let self else { return }
                self.pendingLock.lock()
                let next = self.pending
                self.pending = nil
                self.drainScheduled = false
                self.pendingLock.unlock()
                if let next { self.enqueue(pixelBuffer: next.0, timestampUs: next.1) }
            }
        }
    }

    func resetDecodedFrames() {
        pendingLock.lock()
        pending = nil
        pendingLock.unlock()
        DispatchQueue.main.async { [weak self] in self?.displayLayer.flushAndRemoveImage() }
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

    @objc public func enqueue(pixelBuffer: CVPixelBuffer, timestampUs: Int64) {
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

@objc public class LuminaPresentTarget: NSObject {
    @objc public static let shared = LuminaPresentTarget()
    private let lock = NSLock()
    private weak var view: LuminaGpuVideoView?

    @objc public func attach(_ view: LuminaGpuVideoView) {
        lock.lock()
        self.view = view
        lock.unlock()
    }

    @objc public func detach() {
        lock.lock()
        view = nil
        lock.unlock()
    }

    @objc public var isAttached: Bool {
        lock.lock()
        defer { lock.unlock() }
        return view != nil
    }

    @objc public func enqueue(pixelBuffer: CVPixelBuffer, timestampUs: Int64) -> Bool {
        lock.lock()
        let target = view
        lock.unlock()
        guard let target else { return false }
        target.offerDecoded(pixelBuffer: pixelBuffer, timestampUs: timestampUs)
        return true
    }
}
