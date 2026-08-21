import AVFoundation
import CoreMedia
import CoreVideo
import UIKit

@objc public class LuminaGpuVideoView: UIView {
    @objc public let displayLayer = AVSampleBufferDisplayLayer()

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
        if Thread.isMainThread {
            target.enqueue(pixelBuffer: pixelBuffer, timestampUs: timestampUs)
        } else {
            let retained = Unmanaged.passRetained(pixelBuffer)
            DispatchQueue.main.async {
                target.enqueue(pixelBuffer: retained.takeUnretainedValue(), timestampUs: timestampUs)
                retained.release()
            }
        }
        return true
    }
}
