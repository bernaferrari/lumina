import CoreImage
import CoreVideo
import Metal
import QuartzCore
import UIKit

@objc public class LuminaGpuVideoView: UIView {
    public override class var layerClass: AnyClass { CAMetalLayer.self }
    @objc public static func supportsPresentationProof() -> Bool {
        #if targetEnvironment(simulator)
        return false
        #else
        return MTLCreateSystemDefaultDevice() != nil
        #endif
    }

    @objc public var framePresented: ((NSNumber?) -> Void)?

    private let pendingLock = NSLock()
    private let renderingQueue = DispatchQueue(label: "app.lumina.video-presentation", qos: .userInteractive)
    private var pending: (CVPixelBuffer, Int64, UInt64)?
    private var rendering = false
    private var attachmentEpoch: UInt64 = 0
    private var lastPresentationTime: CFTimeInterval = 0
    private var renderer: (CAMetalLayer, CIContext, MTLCommandQueue)?

    public override init(frame: CGRect) {
        super.init(frame: frame)
        guard let device = MTLCreateSystemDefaultDevice(), let commands = device.makeCommandQueue() else { return }
        let metalLayer = layer as! CAMetalLayer
        metalLayer.device = device
        metalLayer.pixelFormat = .bgra8Unorm
        metalLayer.framebufferOnly = false
        metalLayer.colorspace = CGColorSpace(name: CGColorSpace.sRGB)
        renderer = (metalLayer, CIContext(mtlDevice: device, options: [.cacheIntermediates: false]), commands)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { return nil }

    public override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.scale ?? contentScaleFactor
        (layer as! CAMetalLayer).drawableSize = CGSize(
            width: max(1, (bounds.width * scale).rounded()), height: max(1, (bounds.height * scale).rounded()))
        scheduleRenderIfPending()
    }

    func beginAttachment() -> UInt64 {
        pendingLock.lock()
        attachmentEpoch &+= 1
        pending = nil
        let epoch = attachmentEpoch
        pendingLock.unlock()
        resetPresentation(epoch)
        return epoch
    }

    func resetDecodedFrames(epoch: UInt64) {
        _ = renewAttachment(epoch: epoch)
    }

    func renewAttachment(epoch: UInt64) -> UInt64? {
        pendingLock.lock()
        guard attachmentEpoch == epoch else { pendingLock.unlock(); return nil }
        attachmentEpoch &+= 1
        pending = nil
        let renewed = attachmentEpoch
        pendingLock.unlock()
        resetPresentation(renewed)
        return renewed
    }

    private func resetPresentation(_ epoch: UInt64) {
        DispatchQueue.main.async { [weak self] in
            guard let self, self.isCurrent(epoch) else { return }
            self.lastPresentationTime = 0
            self.framePresented?(nil)
        }
    }

    private func isCurrent(_ epoch: UInt64) -> Bool {
        pendingLock.lock()
        defer { pendingLock.unlock() }
        return attachmentEpoch == epoch
    }

    private func scheduleRenderIfPending() {
        pendingLock.lock()
        let shouldSchedule = pending != nil && !rendering
        if shouldSchedule { rendering = true }
        pendingLock.unlock()
        if shouldSchedule { renderingQueue.async { [weak self] in self?.renderLatest() } }
    }

    func offerDecoded(pixelBuffer: CVPixelBuffer, timestampUs: Int64, epoch: UInt64) -> Bool {
        guard renderer != nil else { return false }
        pendingLock.lock()
        guard attachmentEpoch == epoch else { pendingLock.unlock(); return false }
        pending = (pixelBuffer, timestampUs, epoch)
        let schedule = !rendering
        rendering = true
        pendingLock.unlock()
        if schedule { renderingQueue.async { [weak self] in self?.renderLatest() } }
        return true
    }

    private func renderLatest() {
        pendingLock.lock()
        let next = pending
        pending = nil
        if next == nil { rendering = false }
        pendingLock.unlock()
        guard let (pixelBuffer, timestamp, epoch) = next else { return }

        guard isCurrent(epoch) else {
            renderingQueue.async { [weak self] in self?.renderLatest() }
            return
        }
        guard let (metalLayer, context, queue) = renderer,
              let drawable = metalLayer.nextDrawable(),
              let command = queue.makeCommandBuffer() else {
            // Preserve the first keyframe when enqueued before layoutSubviews() sizes the layer.
            pendingLock.lock()
            if attachmentEpoch == epoch && pending == nil {
                pending = (pixelBuffer, timestamp, epoch)
            }
            rendering = false
            pendingLock.unlock()
            return
        }
        let image = CIImage(cvPixelBuffer: pixelBuffer)
        let bounds = CGRect(x: 0, y: 0, width: drawable.texture.width, height: drawable.texture.height)
        guard image.extent.width > 0, image.extent.height > 0, bounds.width > 0, bounds.height > 0 else {
            renderingQueue.async { [weak self] in self?.renderLatest() }
            return
        }
        let scale = min(bounds.width / image.extent.width, bounds.height / image.extent.height)
        let fitted = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale))
        let centered = fitted.transformed(by: CGAffineTransform(
            translationX: bounds.midX - fitted.extent.midX, y: bounds.midY - fitted.extent.midY))
        let background = CIImage(color: .clear).cropped(to: bounds)
        context.render(centered.composited(over: background), to: drawable.texture, commandBuffer: command,
                       bounds: bounds, colorSpace: CGColorSpace(name: CGColorSpace.sRGB)!)
        #if !targetEnvironment(simulator)
        drawable.addPresentedHandler { [weak self] shown in
            let time = shown.presentedTime
            DispatchQueue.main.async {
                guard let self, self.isCurrent(epoch), self.window != nil, time > self.lastPresentationTime else { return }
                self.lastPresentationTime = time
                self.framePresented?(NSNumber(value: timestamp))
            }
        }
        #endif
        command.addCompletedHandler { [weak self] _ in
            // Keep the decoded surface alive until Core Image finishes sampling it.
            withExtendedLifetime(pixelBuffer) {}
            self?.renderingQueue.async { [weak self] in self?.renderLatest() }
        }
        command.present(drawable)
        command.commit()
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

    func resetFrames() {
        lock.lock()
        defer { lock.unlock() }
        guard let view, let renewed = view.renewAttachment(epoch: epoch) else { return }
        epoch = renewed
    }

    func enqueue(pixelBuffer: CVPixelBuffer, timestampUs: Int64) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return view?.offerDecoded(pixelBuffer: pixelBuffer, timestampUs: timestampUs, epoch: epoch) ?? false
    }
}
