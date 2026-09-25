import Accelerate
import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

@objc public class LuminaDecodedFrame: NSObject {
    @objc public let width: UInt32
    @objc public let height: UInt32
    @objc public let timestampUs: UInt64
    /// Decoded RGBA pixels. On the CPU readback path this is a `Data(bytesNoCopy:)`
    /// VIEW over decoder-owned staging: it is not copied, and it stays valid only
    /// until the frame after next permutes into the same staging buffer (the
    /// decoder rotates two buffers). Receivers must finish with the bytes — copy
    /// or render — before then; the Kotlin frame pump in RustEngineBridge.ios.kt
    /// owns that copy. The hardware-present path emits an empty `Data` instead.
    @objc public let rgba: Data

    @objc public init(width: UInt32, height: UInt32, timestampUs: UInt64, rgba: Data) {
        self.width = width
        self.height = height
        self.timestampUs = timestampUs
        self.rgba = rgba
    }

    @objc public static func empty(width: UInt32, height: UInt32, timestampUs: UInt64) -> LuminaDecodedFrame {
        LuminaDecodedFrame(width: width, height: height, timestampUs: timestampUs, rgba: Data())
    }
}

private enum LuminaVideoCodecKind: String {
    case av1 = "AV1"
    case vp9 = "VP9"
    case vp8 = "VP8"

    init(capabilitiesJson: String) {
        let pattern = #""video_codec"\s*:\s*"([A-Z0-9_]+)""#
        guard
            let regex = try? NSRegularExpression(pattern: pattern),
            let match = regex.firstMatch(
                in: capabilitiesJson,
                range: NSRange(capabilitiesJson.startIndex..., in: capabilitiesJson)
            ),
            let range = Range(match.range(at: 1), in: capabilitiesJson)
        else {
            self = .av1
            return
        }
        self = LuminaVideoCodecKind(rawValue: String(capabilitiesJson[range])) ?? .av1
    }

    var cmCodecType: CMVideoCodecType? {
        switch self {
        case .av1:
            return kCMVideoCodecType_AV1
        case .vp9:
            return kCMVideoCodecType_VP9
        case .vp8:
            return nil
        }
    }
}

@objc public class LuminaVideoDecoder: NSObject {
    private var session: VTDecompressionSession?
    private var width: Int32 = 0
    private var height: Int32 = 0
    private var activeCodec: LuminaVideoCodecKind = .av1
    private var hardwareCodec: LuminaVideoCodecKind?
    // Double-buffered RGBA staging owned by the decoder. vImage permutes each
    // decoded BGRA frame into one of the two buffers and the emitted
    // LuminaDecodedFrame wraps that memory with `Data(bytesNoCopy:)` — no copy
    // at handoff. Buffers alternate per frame so frame N's view is still
    // readable while frame N+1 permutes into the other buffer; a view is stale
    // after two more decodes. The Kotlin frame pump mirrors this rotation with
    // its own two buffers, and downstream only ever consumes the newest frame,
    // which is what makes a two-deep rotation sufficient. Never wrap these
    // buffers in a copying `Data(...)`: that reintroduces the per-frame copy
    // this layout exists to avoid.
    private var rgbaBufferA: UnsafeMutablePointer<UInt8>?
    private var rgbaBufferB: UnsafeMutablePointer<UInt8>?
    private var rgbaCapacityA = 0
    private var rgbaCapacityB = 0
    private var useBufferA = true
    private var currentTimestampUs: UInt64 = 0
    private var pending: [UInt64: DispatchSemaphore] = [:]
    private var latestFrame: LuminaDecodedFrame?
    private let lock = NSLock()
    private let decodeQueue = DispatchQueue(label: "com.lumina.video-decode", qos: .userInteractive)

    /// Returns the staging buffer for this frame, growing it when the frame
    /// dimensions changed, and rotates to the other buffer for the next call.
    private func rgbaStagingBuffer(byteCount: Int) -> UnsafeMutablePointer<UInt8>? {
        guard byteCount > 0 else { return nil }
        if useBufferA {
            if rgbaCapacityA < byteCount {
                rgbaBufferA?.deallocate()
                rgbaBufferA = UnsafeMutablePointer<UInt8>.allocate(capacity: byteCount)
                rgbaCapacityA = byteCount
            }
            useBufferA = false
            return rgbaBufferA
        }
        if rgbaCapacityB < byteCount {
            rgbaBufferB?.deallocate()
            rgbaBufferB = UnsafeMutablePointer<UInt8>.allocate(capacity: byteCount)
            rgbaCapacityB = byteCount
        }
        useBufferA = true
        return rgbaBufferB
    }

    @objc public func configure(capabilitiesJson: String) {
        activeCodec = LuminaVideoCodecKind(capabilitiesJson: capabilitiesJson)
        hardwareCodec = resolveHardwareCodec(for: activeCodec)
        if hardwareCodec == nil {
            releaseDecoder()
        }
    }

    @objc(decodeWithPayload:width:height:timestampUs:keyframe:)
    public func decode(
        payload: Data,
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool
    ) -> LuminaDecodedFrame? {
        decodeQueue.sync {
            if let hardwareCodec {
                return decodeHardware(
                    payload: payload,
                    width: width,
                    height: height,
                    timestampUs: timestampUs,
                    keyframe: keyframe,
                    codec: hardwareCodec
                )
            }
            return decodeSoftware(payload: payload, timestampUs: timestampUs)
        }
    }

    @objc public func releaseDecoder() {
        decodeQueue.sync {
            if let session {
                VTDecompressionSessionInvalidate(session)
            }
            session = nil
            width = 0
            height = 0
            hardwareCodec = nil
            rgbaBufferA?.deallocate()
            rgbaBufferA = nil
            rgbaCapacityA = 0
            rgbaBufferB?.deallocate()
            rgbaBufferB = nil
            rgbaCapacityB = 0
            LuminaFfi.releaseVpxDecoder()
        }
    }

    private func resolveHardwareCodec(for preferred: LuminaVideoCodecKind) -> LuminaVideoCodecKind? {
        let candidates: [LuminaVideoCodecKind]
        switch preferred {
        case .vp8:
            candidates = [.vp9, .av1]
        case .vp9:
            candidates = [.vp9, .av1]
        case .av1:
            candidates = [.av1, .vp9]
        }

        for candidate in candidates {
            guard let codecType = candidate.cmCodecType else { continue }
            if canCreateHardwareSession(codecType: codecType) {
                return candidate
            }
        }
        return nil
    }

    private func canCreateHardwareSession(codecType: CMVideoCodecType) -> Bool {
        var formatDescription: CMFormatDescription?
        let status = CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: codecType,
            width: 640,
            height: 480,
            extensions: nil,
            formatDescriptionOut: &formatDescription
        )
        guard status == noErr, let formatDescription else { return false }

        var session: VTDecompressionSession?
        let attr: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey: 640,
            kCVPixelBufferHeightKey: 480,
        ]
        let decoderSpecification: CFDictionary = {
            if #available(iOS 17.0, *) {
                return [kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: true] as CFDictionary
            }
            return [:] as CFDictionary
        }()
        let vtStatus = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDescription,
            decoderSpecification: decoderSpecification,
            imageBufferAttributes: attr as CFDictionary,
            outputCallback: nil,
            decompressionSessionOut: &session
        )
        if let session {
            VTDecompressionSessionInvalidate(session)
        }
        return vtStatus == noErr
    }

    private func decodeSoftware(payload: Data, timestampUs: UInt64) -> LuminaDecodedFrame? {
        guard let frame = LuminaFfi.decodeVpxFrame(
            codec: activeCodec.rawValue,
            payload: payload,
            timestampUs: timestampUs
        ) else {
            return nil
        }
        return LuminaDecodedFrame(
            width: frame.width,
            height: frame.height,
            timestampUs: frame.timestampUs,
            rgba: frame.data
        )
    }

    private func decodeHardware(
        payload: Data,
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool,
        codec: LuminaVideoCodecKind
    ) -> LuminaDecodedFrame? {
        ensureSession(width: Int32(width), height: Int32(height), codec: codec)
        guard let session else { return decodeSoftware(payload: payload, timestampUs: timestampUs) }

        var blockBuffer: CMBlockBuffer?
        payload.withUnsafeBytes { rawBuffer in
            guard let base = rawBuffer.baseAddress else { return }
            CMBlockBufferCreateWithMemoryBlock(
                allocator: kCFAllocatorDefault,
                memoryBlock: nil,
                blockLength: payload.count,
                blockAllocator: kCFAllocatorDefault,
                customBlockSource: nil,
                offsetToData: 0,
                dataLength: payload.count,
                flags: 0,
                blockBufferOut: &blockBuffer
            )
            if let blockBuffer {
                CMBlockBufferReplaceDataBytes(
                    with: base,
                    blockBuffer: blockBuffer,
                    offsetIntoDestination: 0,
                    dataLength: payload.count
                )
            }
        }
        guard let blockBuffer else { return nil }

        var sampleBuffer: CMSampleBuffer?
        var timing = CMSampleTimingInfo(
            duration: .invalid,
            presentationTimeStamp: CMTime(value: Int64(timestampUs), timescale: 1_000_000),
            decodeTimeStamp: .invalid
        )
        CMSampleBufferCreateReady(
            allocator: kCFAllocatorDefault,
            dataBuffer: blockBuffer,
            formatDescription: nil,
            sampleCount: 1,
            sampleTimingEntryCount: 1,
            sampleTimingArray: &timing,
            sampleSizeEntryCount: 0,
            sampleSizeArray: nil,
            sampleBufferOut: &sampleBuffer
        )
        guard let sampleBuffer else { return nil }

        let semaphore = DispatchSemaphore(value: 0)
        lock.lock()
        currentTimestampUs = timestampUs
        pending[timestampUs] = semaphore
        lock.unlock()

        let flags: VTDecodeFrameFlags = keyframe ? [] : ._EnableAsynchronousDecompression
        let decodeStatus = VTDecompressionSessionDecodeFrame(
            session,
            sampleBuffer: sampleBuffer,
            flags: flags,
            frameRefcon: nil,
            infoFlagsOut: nil
        )
        if decodeStatus != noErr {
            lock.lock()
            pending.removeValue(forKey: timestampUs)
            lock.unlock()
            return decodeSoftware(payload: payload, timestampUs: timestampUs)
        }

        _ = semaphore.wait(timeout: .now() + .milliseconds(16))

        lock.lock()
        let frame = latestFrame
        pending.removeValue(forKey: timestampUs)
        lock.unlock()
        return frame
    }

    private func ensureSession(width: Int32, height: Int32, codec: LuminaVideoCodecKind) {
        if session != nil && self.width == width && self.height == height && hardwareCodec == codec { return }
        if let session {
            VTDecompressionSessionInvalidate(session)
        }
        session = nil
        self.width = width
        self.height = height
        hardwareCodec = codec

        guard let codecType = codec.cmCodecType else { return }

        var formatDescription: CMFormatDescription?
        CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: codecType,
            width: width,
            height: height,
            extensions: nil,
            formatDescriptionOut: &formatDescription
        )

        guard let formatDescription else { return }

        var callback = VTDecompressionOutputCallbackRecord(
            decompressionOutputCallback: { refCon, _, status, _, imageBuffer, _, _ in
                guard status == noErr, let imageBuffer, let refCon else { return }
                let decoder = Unmanaged<LuminaVideoDecoder>.fromOpaque(refCon).takeUnretainedValue()
                decoder.handleDecodedFrame(imageBuffer)
            },
            decompressionOutputRefCon: UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque())
        )

        let decoderSpecification: CFDictionary = {
            if #available(iOS 17.0, *) {
                return [kVTVideoDecoderSpecification_EnableHardwareAcceleratedVideoDecoder: true] as CFDictionary
            }
            return [:] as CFDictionary
        }()

        VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDescription,
            decoderSpecification: decoderSpecification,
            imageBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey: width,
                kCVPixelBufferHeightKey: height,
                kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
            ] as CFDictionary,
            outputCallback: &callback,
            decompressionSessionOut: &session
        )
    }

    private func handleDecodedFrame(_ imageBuffer: CVImageBuffer) {
        let frameWidth = UInt32(CVPixelBufferGetWidth(imageBuffer))
        let frameHeight = UInt32(CVPixelBufferGetHeight(imageBuffer))
        lock.lock()
        let timestampUs = currentTimestampUs
        lock.unlock()
        if LuminaPresentTarget.shared.enqueue(pixelBuffer: imageBuffer, timestampUs: Int64(bitPattern: timestampUs)) {
            lock.lock()
            latestFrame = LuminaDecodedFrame.empty(
                width: frameWidth,
                height: frameHeight,
                timestampUs: timestampUs
            )
            for semaphore in pending.values {
                semaphore.signal()
            }
            lock.unlock()
            return
        }

        CVPixelBufferLockBaseAddress(imageBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(imageBuffer, .readOnly) }

        guard let base = CVPixelBufferGetBaseAddress(imageBuffer) else { return }
        let rgbaWidth = CVPixelBufferGetWidth(imageBuffer)
        let rgbaHeight = CVPixelBufferGetHeight(imageBuffer)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(imageBuffer)
        let rgbaSize = rgbaWidth * rgbaHeight * 4

        // Permute straight into the rotated staging buffer — the one unavoidable
        // copy on this path (BGRA→RGBA) — and hand the bytes out as a zero-copy
        // view. The Kotlin pump's synchronous copy in the frame delegate is the
        // only remaining per-frame copy after it.
        guard let staging = rgbaStagingBuffer(byteCount: rgbaSize) else { return }

        var srcBuffer = vImage_Buffer(
            data: base,
            height: vImagePixelCount(rgbaHeight),
            width: vImagePixelCount(rgbaWidth),
            rowBytes: bytesPerRow
        )
        var destBuffer = vImage_Buffer(
            data: staging,
            height: vImagePixelCount(rgbaHeight),
            width: vImagePixelCount(rgbaWidth),
            rowBytes: rgbaWidth * 4
        )
        var map: [UInt8] = [2, 1, 0, 3]
        map.withUnsafeMutableBufferPointer { pointer in
            vImagePermuteChannels_ARGB8888(
                &srcBuffer,
                &destBuffer,
                pointer.baseAddress!,
                vImage_Flags(kvImageNoFlags)
            )
        }

        lock.lock()
        let rgbaTimestampUs = currentTimestampUs
        let frame = LuminaDecodedFrame(
            width: UInt32(rgbaWidth),
            height: UInt32(rgbaHeight),
            timestampUs: rgbaTimestampUs,
            rgba: Data(bytesNoCopy: staging, count: rgbaSize, deallocator: .none)
        )
        latestFrame = frame
        for semaphore in pending.values {
            semaphore.signal()
        }
        lock.unlock()
    }
}