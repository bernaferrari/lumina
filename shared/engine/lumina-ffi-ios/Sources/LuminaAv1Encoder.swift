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

    @objc public init(
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool,
        payload: Data
    ) {
        self.width = width
        self.height = height
        self.timestampUs = timestampUs
        self.keyframe = keyframe
        self.payload = payload
    }
}

@objc public class LuminaAv1Encoder: NSObject {
    private var session: VTCompressionSession?
    private var width: Int32 = 0
    private var height: Int32 = 0
    private var fps: Int32 = 30
    private var bitrateBps: Int32 = 12_000_000
    private let lock = NSLock()
    private var pending: [CMTimeValue: DispatchSemaphore] = [:]
    private var latestPacket: LuminaHostVideoPacket?

    @objc public func configure(width: Int32, height: Int32, fps: Int32, bitrateKbps: Int32) {
        self.fps = max(1, fps)
        self.bitrateBps = max(1_000_000, bitrateKbps * 1000)
        ensureSession(width: even(width), height: even(height))
    }

    @objc public func releaseEncoder() {
        if let session {
            VTCompressionSessionInvalidate(session)
        }
        session = nil
        width = 0
        height = 0
    }

    @objc(encodeSampleBuffer:)
    public func encode(sampleBuffer: CMSampleBuffer) -> LuminaHostVideoPacket? {
        guard let imageBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else { return nil }
        let frameWidth = Int32(CVPixelBufferGetWidth(imageBuffer))
        let frameHeight = Int32(CVPixelBufferGetHeight(imageBuffer))
        ensureSession(width: even(frameWidth), height: even(frameHeight))
        guard let session else { return nil }

        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let semaphore = DispatchSemaphore(value: 0)
        lock.lock()
        pending[pts.value] = semaphore
        lock.unlock()

        VTCompressionSessionEncodeFrame(
            session,
            imageBuffer: imageBuffer,
            presentationTimeStamp: pts,
            duration: .invalid,
            frameProperties: nil,
            sourceFrameRefcon: nil,
            infoFlagsOut: nil
        )

        _ = semaphore.wait(timeout: .now() + .milliseconds(80))

        lock.lock()
        let packet = latestPacket
        pending.removeValue(forKey: pts.value)
        lock.unlock()
        return packet
    }

    private func ensureSession(width: Int32, height: Int32) {
        if session != nil && self.width == width && self.height == height { return }
        releaseEncoder()
        self.width = width
        self.height = height

        var callback = VTCompressionOutputCallbackRecord(
            compressionOutputCallback: { refCon, _, status, _, sampleBuffer in
                guard status == noErr, let sampleBuffer, let refCon else { return }
                let encoder = Unmanaged<LuminaAv1Encoder>.fromOpaque(refCon).takeUnretainedValue()
                encoder.handleEncodedSample(sampleBuffer)
            },
            compressionOutputRefCon: UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque())
        )

        var newSession: VTCompressionSession?
        let status = VTCompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            width: width,
            height: height,
            codecType: kCMVideoCodecType_AV1,
            encoderSpecification: nil,
            imageBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            ] as CFDictionary,
            compressedDataAllocator: nil,
            outputCallback: &callback,
            compressionSessionOut: &newSession
        )
        guard status == noErr, let newSession else { return }
        session = newSession
        VTSessionSetProperty(session!, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session!, key: kVTCompressionPropertyKey_ProfileLevel, value: kVTProfileLevel_AV1_Main_AutoLevel)
        VTSessionSetProperty(session!, key: kVTCompressionPropertyKey_AverageBitRate, value: bitrateBps as CFNumber)
        VTSessionSetProperty(session!, key: kVTCompressionPropertyKey_ExpectedFrameRate, value: fps as CFNumber)
        VTSessionSetProperty(session!, key: kVTCompressionPropertyKey_MaxKeyFrameInterval, value: fps as CFNumber)
        VTCompressionSessionPrepareToEncodeFrames(session!)
    }

    private func handleEncodedSample(_ sampleBuffer: CMSampleBuffer) {
        guard let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }
        var length = 0
        var dataPointer: UnsafeMutablePointer<Int8>?
        guard CMBlockBufferGetDataPointer(
            dataBuffer,
            atOffset: 0,
            lengthAtOffsetOut: nil,
            totalLengthOut: &length,
            dataPointerOut: &dataPointer
        ) == noErr, let dataPointer, length > 0 else { return }

        let payload = Data(bytes: dataPointer, count: length)
        let attachments = CMSampleBufferGetSampleAttachmentsArray(sampleBuffer, createIfNecessary: false) as? [[CFString: Any]]
        let notSync = attachments?.first?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false
        let pts = CMSampleBufferGetPresentationTimeStamp(sampleBuffer)
        let packet = LuminaHostVideoPacket(
            width: UInt32(width),
            height: UInt32(height),
            timestampUs: UInt64(max(0, pts.value)),
            keyframe: !notSync,
            payload: payload
        )

        lock.lock()
        latestPacket = packet
        for semaphore in pending.values {
            semaphore.signal()
        }
        lock.unlock()
    }

    private func even(_ value: Int32) -> Int32 {
        value - (value % 2)
    }
}