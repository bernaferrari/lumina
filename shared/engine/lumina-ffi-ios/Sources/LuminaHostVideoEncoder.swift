import CoreImage
import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

@objc public class LuminaHostVideoPacket: NSObject {
    @objc public let width: UInt32
    @objc public let height: UInt32
    @objc public let timestampUs: UInt64
    @objc public let keyframe: Bool
    @objc public let payload: Data

    @objc public init(width: UInt32, height: UInt32, timestampUs: UInt64, keyframe: Bool, payload: Data) {
        self.width = width
        self.height = height
        self.timestampUs = timestampUs
        self.keyframe = keyframe
        self.payload = payload
    }
}

private final class EncodedHostPicture {
    let ready = DispatchSemaphore(value: 0)
    private let lock = NSLock()
    private var result: Result<LuminaHostVideoPacket, NSError>?

    func complete(_ result: Result<LuminaHostVideoPacket, NSError>) {
        lock.lock()
        self.result = result
        lock.unlock()
        ready.signal()
    }

    func take() throws -> LuminaHostVideoPacket? {
        lock.lock()
        defer { lock.unlock() }
        return try result?.get()
    }
}

/// A verified H264 encoder with serialized configuration, encoding and teardown.
@objc public class LuminaHostVideoEncoder: NSObject {
    @objc public let codec = "H264"
    private let lifecycle = NSLock()
    private let imageContext = CIContext(options: [.cacheIntermediates: false])
    private var session: VTCompressionSession?
    private var width: Int32 = 0
    private var height: Int32 = 0
    private var maximumWidth: Int32 = 0
    private var maximumHeight: Int32 = 0
    private var fps: Int32 = 30
    private var bitrateBps: Int32 = 12_000_000
    private var configured = false
    private var keyframeRequested = false
    private var nextFrameTimestampUs: Int64?
#if LUMINA_HOST_ENCODER_TESTS
    private var outputDeliveryGate: (() -> Void)?

    // Hold the real VideoToolbox completion in the deadline/recovery fixture.
    func setOutputDeliveryGate(_ gate: (() -> Void)?) {
        lifecycle.lock()
        outputDeliveryGate = gate
        lifecycle.unlock()
    }
#endif

    @objc public func configure(width: Int32, height: Int32, fps: Int32, bitrateKbps: Int32) throws {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        guard (320...8192).contains(width), (240...8192).contains(height),
            Int64(width) * Int64(height) * 4 <= 128 * 1024 * 1024,
            (1...240).contains(fps), (1000...200000).contains(bitrateKbps)
        else { throw failure(1, "Choose supported screen sharing settings.") }
        if configured && maximumWidth == width && maximumHeight == height && self.fps == fps
            && bitrateBps == bitrateKbps * 1000
        {
            return
        }
        configured = false
        nextFrameTimestampUs = nil
        releaseSession()
        maximumWidth = width
        maximumHeight = height
        self.fps = fps
        bitrateBps = bitrateKbps * 1000
        try createSession(width: even(width), height: even(height))
        configured = true
    }

    @objc public func requestKeyframe() {
        lifecycle.lock()
        keyframeRequested = true
        lifecycle.unlock()
    }

    @objc public func releaseEncoder() {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        configured = false
        keyframeRequested = false
        nextFrameTimestampUs = nil
        releaseSession()
    }

    deinit { releaseEncoder() }

    public func encode(sampleBuffer: CMSampleBuffer) throws -> LuminaHostVideoPacket? {
        lifecycle.lock()
        defer { lifecycle.unlock() }
        guard configured, let image = CMSampleBufferGetImageBuffer(sampleBuffer) else { return nil }
        let pts = CMTimeConvertScale(
            CMSampleBufferGetPresentationTimeStamp(sampleBuffer), timescale: 1_000_000, method: .default)
        guard pts.isNumeric && pts.value >= 0 else {
            throw failure(3, "The captured picture has an invalid timestamp.")
        }
        // ExpectedFrameRate is only an encoder hint. Admit captured pictures at
        // the negotiated rate before resizing or encoding them. A recovery request
        // remains pending until the next admitted picture rather than bypassing it.
        if let nextFrameTimestampUs, pts.value < nextFrameTimestampUs { return nil }
        let inputWidth = CVPixelBufferGetWidth(image)
        let inputHeight = CVPixelBufferGetHeight(image)
        guard inputWidth > 0 && inputHeight > 0 else { return nil }
        let scale = min(1.0, Double(maximumWidth) / Double(inputWidth), Double(maximumHeight) / Double(inputHeight))
        let outputWidth = max(2, even(Int32(Double(inputWidth) * scale)))
        let outputHeight = max(2, even(Int32(Double(inputHeight) * scale)))
        if session == nil || width != outputWidth || height != outputHeight {
            releaseSession()
            try createSession(width: outputWidth, height: outputHeight)
        }
        guard let session else { throw failure(2, "Screen sharing cannot start the encoder.") }
        let source = try scaled(image, width: outputWidth, height: outputHeight, session: session)
        let output = EncodedHostPicture()
#if LUMINA_HOST_ENCODER_TESTS
        let outputDeliveryGate = outputDeliveryGate
#endif
        let properties: CFDictionary? =
            keyframeRequested
            ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        let status = VTCompressionSessionEncodeFrame(
            session, imageBuffer: source, presentationTimeStamp: pts,
            duration: CMTime(value: 1, timescale: fps), frameProperties: properties, infoFlagsOut: nil,
            outputHandler: { status, _, sample in
#if LUMINA_HOST_ENCODER_TESTS
                outputDeliveryGate?()
#endif
                guard status == noErr, let sample, let packet = LuminaH264WirePacket.packet(sample) else {
                    output.complete(
                        .failure(
                            NSError(
                                domain: "LuminaHostEncoder", code: Int(status),
                                userInfo: [NSLocalizedDescriptionKey: "Screen sharing could not encode the picture."])))
                    return
                }
                output.complete(.success(packet))
            })
        guard status == noErr else { throw failure(Int(status), "Screen sharing could not encode the picture.") }
        let (deadline, overflow) = pts.value.addingReportingOverflow(1_000_000 / Int64(fps))
        nextFrameTimestampUs = overflow ? Int64.max : deadline
        guard output.ready.wait(timeout: .now() + .milliseconds(200)) == .success else {
            // The encoder may reference this omitted picture in later deltas.
            // Force an independent recovery picture at the next admitted PTS.
            keyframeRequested = true
            return nil
        }
        let packet = try output.take()
        if packet?.keyframe == true { keyframeRequested = false }
        return packet
    }

    private func scaled(_ input: CVPixelBuffer, width: Int32, height: Int32, session: VTCompressionSession) throws
        -> CVPixelBuffer
    {
        if CVPixelBufferGetWidth(input) == Int(width) && CVPixelBufferGetHeight(input) == Int(height) { return input }
        guard let pool = VTCompressionSessionGetPixelBufferPool(session) else {
            throw failure(4, "Screen sharing cannot resize the picture.")
        }
        var output: CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault, pool, &output) == kCVReturnSuccess, let output
        else {
            throw failure(4, "Screen sharing cannot resize the picture.")
        }
        let transform = CGAffineTransform(
            scaleX: CGFloat(width) / CGFloat(CVPixelBufferGetWidth(input)),
            y: CGFloat(height) / CGFloat(CVPixelBufferGetHeight(input)))
        imageContext.render(
            CIImage(cvPixelBuffer: input).transformed(by: transform), to: output,
            bounds: CGRect(x: 0, y: 0, width: Int(width), height: Int(height)),
            colorSpace: CGColorSpaceCreateDeviceRGB())
        return output
    }

    private func createSession(width: Int32, height: Int32) throws {
        var newSession: VTCompressionSession?
        // Hardware acceleration is enabled by default. The explicit key was
        // added to iOS in17.4, while viewing and hosting support iOS15 onward.
        var specification: CFDictionary?
        if #available(iOS 17.4, macOS 10.9, *) {
            specification = [kVTVideoEncoderSpecification_EnableHardwareAcceleratedVideoEncoder: true] as CFDictionary
        }
        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault, width: width, height: height,
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: specification,
            imageBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey: width, kCVPixelBufferHeightKey: height,
                kCVPixelBufferIOSurfacePropertiesKey: [:],
            ] as CFDictionary,
            compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &newSession)
        guard status == noErr, let newSession else {
            throw failure(2, "This device cannot encode screen sharing. You can still view another computer from it.")
        }
        let settings: [(CFString, CFTypeRef)] = [
            (kVTCompressionPropertyKey_RealTime, kCFBooleanTrue),
            (kVTCompressionPropertyKey_AllowFrameReordering, kCFBooleanFalse),
            (kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_Baseline_AutoLevel),
            (kVTCompressionPropertyKey_AverageBitRate, bitrateBps as CFNumber),
            (kVTCompressionPropertyKey_ExpectedFrameRate, fps as CFNumber),
            (kVTCompressionPropertyKey_MaxKeyFrameInterval, fps as CFNumber),
        ]
        for (key, value) in settings {
            guard VTSessionSetProperty(newSession, key: key, value: value) == noErr else {
                VTCompressionSessionInvalidate(newSession)
                throw failure(2, "This device cannot configure screen sharing.")
            }
        }
        guard VTCompressionSessionPrepareToEncodeFrames(newSession) == noErr else {
            VTCompressionSessionInvalidate(newSession)
            throw failure(2, "This device cannot prepare screen sharing.")
        }
        session = newSession
        self.width = width
        self.height = height
    }

    private func releaseSession() {
        if let session {
            // Callbacks own their individual output record, never a raw encoder pointer.
            VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(session)
        }
        session = nil
        width = 0
        height = 0
    }

    private func even(_ value: Int32) -> Int32 { value - value % 2 }
    private func failure(_ code: Int, _ message: String) -> NSError {
        NSError(domain: "LuminaHostEncoder", code: code, userInfo: [NSLocalizedDescriptionKey: message])
    }
}
