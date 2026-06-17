import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

@objc public class LuminaDecodedFrame: NSObject {
    @objc public let width: UInt32
    @objc public let height: UInt32
    @objc public let timestampUs: UInt64
    @objc public let rgba: Data

    @objc public init(width: UInt32, height: UInt32, timestampUs: UInt64, rgba: Data) {
        self.width = width
        self.height = height
        self.timestampUs = timestampUs
        self.rgba = rgba
    }
}

@objc public class LuminaAv1Decoder: NSObject {
    private var session: VTDecompressionSession?
    private var width: Int32 = 0
    private var height: Int32 = 0
    private var pending: [UInt64: DispatchSemaphore] = [:]
    private var latestFrame: LuminaDecodedFrame?
    private let lock = NSLock()

    @objc(decodeWithPayload:width:height:timestampUs:keyframe:)
    public func decode(
        payload: Data,
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool
    ) -> LuminaDecodedFrame? {
        ensureSession(width: Int32(width), height: Int32(height))
        guard let session else { return nil }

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
        pending[timestampUs] = semaphore
        lock.unlock()

        let flags: VTDecodeFrameFlags = keyframe ? [] : ._EnableAsynchronousDecompression
        VTDecompressionSessionDecodeFrame(
            session,
            sampleBuffer: sampleBuffer,
            flags: flags,
            frameRefcon: nil,
            infoFlagsOut: nil
        )

        _ = semaphore.wait(timeout: .now() + .milliseconds(50))

        lock.lock()
        let frame = latestFrame
        pending.removeValue(forKey: timestampUs)
        lock.unlock()
        return frame
    }

    @objc public func releaseDecoder() {
        if let session {
            VTDecompressionSessionInvalidate(session)
        }
        session = nil
        width = 0
        height = 0
    }

    private func ensureSession(width: Int32, height: Int32) {
        if session != nil && self.width == width && self.height == height { return }
        releaseDecoder()
        self.width = width
        self.height = height

        var formatDescription: CMFormatDescription?
        CMVideoFormatDescriptionCreate(
            allocator: kCFAllocatorDefault,
            codecType: kCMVideoCodecType_AV1,
            width: width,
            height: height,
            extensions: nil,
            formatDescriptionOut: &formatDescription
        )

        guard let formatDescription else { return }

        var callback = VTDecompressionOutputCallbackRecord(
            decompressionOutputCallback: { refCon, _, status, _, imageBuffer, _, _ in
                guard status == noErr, let imageBuffer, let refCon else { return }
                let decoder = Unmanaged<LuminaAv1Decoder>.fromOpaque(refCon).takeUnretainedValue()
                decoder.handleDecodedFrame(imageBuffer)
            },
            decompressionOutputRefCon: UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque())
        )

        VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: formatDescription,
            decoderSpecification: nil,
            imageBufferAttributes: [
                kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey: width,
                kCVPixelBufferHeightKey: height,
            ] as CFDictionary,
            outputCallback: &callback,
            decompressionSessionOut: &session
        )
    }

    private func handleDecodedFrame(_ imageBuffer: CVImageBuffer) {
        CVPixelBufferLockBaseAddress(imageBuffer, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(imageBuffer, .readOnly) }

        guard let base = CVPixelBufferGetBaseAddress(imageBuffer) else { return }
        let frameWidth = CVPixelBufferGetWidth(imageBuffer)
        let frameHeight = CVPixelBufferGetHeight(imageBuffer)
        let bytesPerRow = CVPixelBufferGetBytesPerRow(imageBuffer)
        let rgbaSize = frameWidth * frameHeight * 4
        var rgba = Data(count: rgbaSize)

        rgba.withUnsafeMutableBytes { destRaw in
            guard let dest = destRaw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return }
            let src = base.assumingMemoryBound(to: UInt8.self)
            for row in 0..<frameHeight {
                for col in 0..<frameWidth {
                    let srcOffset = row * bytesPerRow + col * 4
                    let destOffset = (row * frameWidth + col) * 4
                    let b = src[srcOffset]
                    let g = src[srcOffset + 1]
                    let r = src[srcOffset + 2]
                    let a = src[srcOffset + 3]
                    dest[destOffset] = r
                    dest[destOffset + 1] = g
                    dest[destOffset + 2] = b
                    dest[destOffset + 3] = a
                }
            }
        }

        let frame = LuminaDecodedFrame(
            width: UInt32(frameWidth),
            height: UInt32(frameHeight),
            timestampUs: 0,
            rgba: rgba
        )

        lock.lock()
        latestFrame = frame
        for semaphore in pending.values {
            semaphore.signal()
        }
        lock.unlock()
    }
}