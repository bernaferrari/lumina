import AVFoundation
import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

@objc public final class LuminaSunshineScreenshot: NSObject {
    @objc public let width: UInt32
    @objc public let height: UInt32
    @objc public let timestampUs: UInt64
    @objc public let rgba: NSData
    @objc public let stride: UInt32

    @objc public init(width: UInt32, height: UInt32, timestampUs: UInt64, rgba: NSData, stride: UInt32) {
        self.width = width
        self.height = height
        self.timestampUs = timestampUs
        self.rgba = rgba
        self.stride = stride
        super.init()
    }
}

/// iOS Sunshine bridge. Blocking calls are deliberate: Kotlin invokes these
/// methods from its IO dispatcher.
@objc public final class LuminaSunshineStream: NSObject {
    private var connection: SunshineConnection?
    private let presenter: LuminaAnnexBVideoPresenter
    private let audioPlayer = LuminaPcmAudioPlayer()
    private let lock = NSLock()
    private var lastIdr = Date.distantPast

    @objc public init(view: LuminaGpuVideoView) {
        presenter = LuminaAnnexBVideoPresenter(view: view)
        super.init()
    }

    deinit { stop() }

    @objc(openHost:identityJson:codec:width:height:fps:bitrateKbps:error:)
    public func open(host: String, identityJson: String, codec: String, width: UInt32, height: UInt32, fps: UInt32, bitrateKbps: UInt32) throws {
        guard codec == "h264" || codec == "hevc" else { throw NSError(domain: "LuminaSunshine", code: 1, userInfo: [NSLocalizedDescriptionKey: "iOS Sunshine supports H.264 and HEVC"]) }
        presenter.setCodec(codec)
        let opened = try SunshineConnection.open(host: host, identityJson: identityJson, codec: codec, width: width, height: height, fps: fps, bitrateKbps: bitrateKbps)
        lock.lock()
        let previous = connection
        connection = opened
        lock.unlock()
        previous?.stop()
    }

    @objc public func pollAndPresent() throws -> NSNumber {
        lock.lock(); let connection = self.connection; lock.unlock()
        guard let connection else { return false }
        // Keep the native audio queue bounded by draining a small batch on the
        // same IO poll that advances video. LuminaPcmAudioPlayer drops excess
        // queued PCM rather than allowing latency to grow without limit.
        for _ in 0..<16 {
            guard let audio = try connection.pollAudio() else { break }
            audioPlayer.play(
                samples: audio.pcmS16le,
                sampleRate: audio.sampleRate,
                channels: audio.channels,
            )
        }
        let packet: LuminaEncodedPacket?
        do {
            packet = try connection.pollFrame()
        } catch SunshineError.VideoStalled {
            throw NSError(
                domain: "LuminaSunshine.VideoStalled",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Sunshine video stopped arriving"],
            )
        }
        guard let packet else { return NSNumber(value: presenter.drainDecodedFrames()) }
        let presented = presenter.present(payload: packet.payload, width: packet.width, height: packet.height, timestampUs: packet.timestampUs, keyframe: packet.keyframe)
        if !presented && Date().timeIntervalSince(lastIdr) >= 1 { try connection.requestIdr(); lastIdr = Date() }
        return NSNumber(value: presenter.drainDecodedFrames())
    }
    @objc public func audioHealth() -> NSDictionary {
        var result = (audioPlayer.diagnostics() as? [String: Any]) ?? [:]
        lock.lock(); let connection = self.connection; lock.unlock()
        if let stats = try? connection?.mediaQueueStats() {
            result["transportDrops"] = stats.audioDroppedPackets
            result["opusPackets"] = stats.audioOpusPackets
            result["fecPackets"] = stats.audioFecPackets
            result["recoveredPackets"] = stats.audioRecoveredPackets
            result["malformedPackets"] = stats.audioMalformedPackets
        }
        return result as NSDictionary
    }
    @objc(captureScreenshotAndReturnError:)
    public func captureScreenshot(_ error: NSErrorPointer) -> LuminaSunshineScreenshot? {
        do {
            return try presenter.snapshot()
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
    private func currentConnection() -> SunshineConnection? { lock.lock(); defer { lock.unlock() }; return connection }
    private func requireConnection() throws -> SunshineConnection {
        guard let connection = currentConnection() else {
            throw NSError(domain: "LuminaSunshine", code: 2, userInfo: [NSLocalizedDescriptionKey: "Sunshine stream is not connected."])
        }
        return connection
    }
    @objc public func sendMouseMoveAbsolute(x: Float, y: Float) throws { try requireConnection().sendMouseMoveAbsolute(x: x, y: y) }
    @objc public func sendMouseMoveRelative(dx: Float, dy: Float) throws { try requireConnection().sendMouseMoveRelative(dx: dx, dy: dy) }
    @objc public func sendMouseButton(button: UInt8, pressed: Bool) throws { try requireConnection().sendMouseButton(button: button, pressed: pressed) }
    @objc public func sendScroll(dx: Float, dy: Float) throws { try requireConnection().sendScroll(dx: dx, dy: dy) }
    @objc public func sendKey(keyCode: UInt32, pressed: Bool) throws { try requireConnection().sendKey(keyCode: keyCode, pressed: pressed) }
    @objc public func sendText(_ text: String) throws { try requireConnection().sendText(text: text) }
    @objc public func stop() {
        lock.lock(); let connection = self.connection; self.connection = nil; lock.unlock()
        connection?.stop()
        audioPlayer.stop()
        presenter.reset()
    }

    @objc public static func availableCodecs() -> Set<String> {
        var result = Set<String>()
        #if targetEnvironment(simulator)
        // The simulator can use Apple's software H.264 decoder.
        result.insert("h264")
        #endif
        if VTIsHardwareDecodeSupported(kCMVideoCodecType_H264) { result.insert("h264") }
        if #available(iOS 11.0, *), VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC) { result.insert("hevc") }
        return result
    }
    @objc public static func generateIdentity(deviceName: String) throws -> String { try sunshineGenerateIdentity(deviceName: deviceName) }
    @objc public static func pair(host: String, pin: String, identityJson: String) throws -> String { try sunshinePair(host: host, pin: pin, identityJson: identityJson) }
}

final class LuminaAnnexBVideoPresenter {
    private let target = LuminaPresentTarget()
    private let onDecoded: ((UInt32, UInt32, UInt64) -> Void)?
    private var configuredCodec = "h264"
    private var format: CMVideoFormatDescription?
    private var codec: String?
    private var parameterSets: [Data] = []
    private var decoder: VTDecompressionSession?
    private var latestPixelBuffer: CVPixelBuffer?
    private var latestTimestampUs: UInt64 = 0
    private var hasDecodedOutput = false
    private var unreportedFrames: UInt64 = 0
    private let pixelBufferLock = NSLock()

    private let maxSnapshotPixels = 33_177_600
    private let maxSnapshotBytes = 128 * 1024 * 1024
    private let maxSnapshotWidth = 7_680
    private let maxSnapshotHeight = 4_320

    init(view: LuminaGpuVideoView? = nil, onDecoded: ((UInt32, UInt32, UInt64) -> Void)? = nil) {
        self.onDecoded = onDecoded
        if let view { target.attach(view) }
    }
    deinit { close() }

    func attach(_ view: LuminaGpuVideoView) {
        pixelBufferLock.lock()
        target.attach(view)
        if let latestPixelBuffer {
            _ = target.enqueue(pixelBuffer: latestPixelBuffer, timestampUs: Int64(clamping: latestTimestampUs))
        }
        pixelBufferLock.unlock()
    }

    func detach() {
        pixelBufferLock.lock()
        target.detach()
        pixelBufferLock.unlock()
    }

    private func invalidateDecoder() {
        guard let decoder else { return }
        VTDecompressionSessionWaitForAsynchronousFrames(decoder)
        VTDecompressionSessionInvalidate(decoder)
        self.decoder = nil
    }

    func close() {
        invalidateDecoder()
        format = nil; codec = nil; parameterSets = []
        pixelBufferLock.lock()
        decodeFailed = false
        latestPixelBuffer = nil
        latestTimestampUs = 0
        hasDecodedOutput = false
        unreportedFrames = 0
        pixelBufferLock.unlock()
        target.detach()
    }
    func setCodec(_ codec: String) { reset(); configuredCodec = codec }
    func reset() {
        invalidateDecoder()
        format = nil; codec = nil; parameterSets = []
        awaitingKeyframe = true
        pixelBufferLock.lock()
        decodeFailed = false
        latestPixelBuffer = nil
        latestTimestampUs = 0
        hasDecodedOutput = false
        unreportedFrames = 0
        pixelBufferLock.unlock()
        target.resetFrames()
    }

    func snapshot() throws -> LuminaSunshineScreenshot {
        pixelBufferLock.lock()
        guard let pixelBuffer = latestPixelBuffer else {
            pixelBufferLock.unlock()
            throw captureError("No decoded Sunshine frame is available for capture.")
        }
        let timestampUs = latestTimestampUs
        pixelBufferLock.unlock()

        let width = CVPixelBufferGetWidth(pixelBuffer)
        let height = CVPixelBufferGetHeight(pixelBuffer)
        guard width > 0, height > 0 else {
            throw captureError("The decoded Sunshine frame has invalid dimensions.")
        }
        let maxBytesPerRow = maxSnapshotBytes / max(1, height)
        guard width <= maxSnapshotWidth,
              height <= maxSnapshotHeight,
              width <= maxSnapshotPixels / height,
              width <= maxBytesPerRow / 4,
              width <= Int.max / 4,
              width * height <= maxSnapshotPixels else {
            throw captureError("The decoded Sunshine frame exceeds the screenshot limit.")
        }

        let pixelFormat = CVPixelBufferGetPixelFormatType(pixelBuffer)
        guard pixelFormat == kCVPixelFormatType_32BGRA else {
            throw captureError("The decoded Sunshine frame uses an unsupported pixel format.")
        }
        guard CVPixelBufferLockBaseAddress(pixelBuffer, .readOnly) == kCVReturnSuccess else {
            throw captureError("The decoded Sunshine frame could not be locked.")
        }
        defer { CVPixelBufferUnlockBaseAddress(pixelBuffer, .readOnly) }
        guard let baseAddress = CVPixelBufferGetBaseAddress(pixelBuffer) else {
            throw captureError("The decoded Sunshine frame has no pixel buffer.")
        }

        let bytesPerRow = CVPixelBufferGetBytesPerRow(pixelBuffer)
        let stride = width * 4
        guard bytesPerRow >= stride,
              bytesPerRow <= maxBytesPerRow else {
            throw captureError("The decoded Sunshine frame has an invalid row stride.")
        }

        var rgba = Data(count: stride * height)
        rgba.withUnsafeMutableBytes { destination in
            guard let destinationBase = destination.baseAddress else { return }
            let source = baseAddress.assumingMemoryBound(to: UInt8.self)
            let target = destinationBase.assumingMemoryBound(to: UInt8.self)
            for row in 0..<height {
                let sourceRow = source.advanced(by: row * bytesPerRow)
                let targetRow = target.advanced(by: row * stride)
                for column in 0..<width {
                    let sourcePixel = sourceRow.advanced(by: column * 4)
                    let targetPixel = targetRow.advanced(by: column * 4)
                    targetPixel[0] = sourcePixel[2]
                    targetPixel[1] = sourcePixel[1]
                    targetPixel[2] = sourcePixel[0]
                    targetPixel[3] = sourcePixel[3]
                }
            }
        }
        return LuminaSunshineScreenshot(
            width: UInt32(width),
            height: UInt32(height),
            timestampUs: timestampUs,
            rgba: rgba as NSData,
            stride: UInt32(stride),
        )
    }

    private var awaitingKeyframe = true
    private var decodeFailed = false // guarded by pixelBufferLock; callbacks run off the poll owner

    func drainDecodedFrames() -> UInt64 {
        pixelBufferLock.lock(); defer { pixelBufferLock.unlock() }
        let count = unreportedFrames
        unreportedFrames = 0
        return count
    }

    func present(payload: Data, width: UInt32, height: UInt32, timestampUs: UInt64, keyframe: Bool) -> Bool {
        pixelBufferLock.lock()
        let failed = decodeFailed
        decodeFailed = false
        pixelBufferLock.unlock()
        if failed {
            awaitingKeyframe = true
            if let format { configureDecoder(format: format, width: width, height: height) }
        }
        if awaitingKeyframe && !keyframe { return false }
        let nalus = annexB(payload)
        guard !nalus.isEmpty else { return false }
        let kind = configuredCodec
        let sets = nalus.filter { nal in
            let type = kind == "h264" ? (nal[0] & 31) : ((nal[0] >> 1) & 63)
            return kind == "h264" ? (type == 7 || type == 8) : (32...34).contains(type)
        }
        if !sets.isEmpty && sets != parameterSets {
            if let next = makeFormat(nalus: sets, codec: kind, width: width, height: height) {
                format = next; parameterSets = sets; codec = kind
                configureDecoder(format: next, width: width, height: height)
            }
        }
        guard let format else { return false }
        let avcc = lengthPrefix(nalus)
        guard !avcc.isEmpty else { return false }
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: avcc.count, flags: 0, blockBufferOut: &block) == noErr, let block else { return false }
        let copied = avcc.withUnsafeBytes { raw -> Bool in
            guard let baseAddress = raw.baseAddress else { return false }
            return CMBlockBufferReplaceDataBytes(with: baseAddress, blockBuffer: block, offsetIntoDestination: 0, dataLength: avcc.count) == noErr
        }
        guard copied else { return false }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: Int64(clamping: timestampUs), timescale: 1_000_000), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: [avcc.count], sampleBufferOut: &sample) == noErr, let sample else { return false }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) {
            let dictionary = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dictionary, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        // Decode each access unit once. Presentation pressure may discard a
        // decoded image without discarding references required by later frames.
        if keyframe { awaitingKeyframe = false }
        guard decode(sample: sample) else {
            awaitingKeyframe = true
            configureDecoder(format: format, width: width, height: height)
            return false
        }
        return true
    }

    private func configureDecoder(format: CMVideoFormatDescription, width: UInt32, height: UInt32) {
        if let decoder {
            VTDecompressionSessionWaitForAsynchronousFrames(decoder)
            VTDecompressionSessionInvalidate(decoder)
        }
        decoder = nil
        var callback = VTDecompressionOutputCallbackRecord(
            decompressionOutputCallback: { refCon, _, status, _, imageBuffer, presentationTimeStamp, _ in
                guard let refCon else { return }
                let presenter = Unmanaged<LuminaAnnexBVideoPresenter>.fromOpaque(refCon).takeUnretainedValue()
                guard status == noErr, let imageBuffer else {
                    presenter.pixelBufferLock.lock()
                    presenter.decodeFailed = true
                    presenter.pixelBufferLock.unlock()
                    return
                }
                presenter.storeDecodedPixelBuffer(
                    imageBuffer,
                    timestampUs: presenter.timestampUs(from: presentationTimeStamp),
                )
            },
            decompressionOutputRefCon: UnsafeMutableRawPointer(Unmanaged.passUnretained(self).toOpaque()),
        )
        let attributes: [CFString: Any] = [
            kCVPixelBufferPixelFormatTypeKey: kCVPixelFormatType_32BGRA,
            kCVPixelBufferWidthKey: Int(width),
            kCVPixelBufferHeightKey: Int(height),
            kCVPixelBufferIOSurfacePropertiesKey: [:] as CFDictionary,
        ]
        var nextDecoder: VTDecompressionSession?
        let status = VTDecompressionSessionCreate(
            allocator: kCFAllocatorDefault,
            formatDescription: format,
            decoderSpecification: nil,
            imageBufferAttributes: attributes as CFDictionary,
            outputCallback: &callback,
            decompressionSessionOut: &nextDecoder,
        )
        if status == noErr { decoder = nextDecoder }
    }

    private func decode(sample: CMSampleBuffer) -> Bool {
        guard let decoder else { return false }
        return VTDecompressionSessionDecodeFrame(
            decoder,
            sampleBuffer: sample,
            flags: [],
            frameRefcon: nil,
            infoFlagsOut: nil,
        ) == noErr
    }

    private func storeDecodedPixelBuffer(_ pixelBuffer: CVImageBuffer, timestampUs: UInt64) {
        guard CVPixelBufferGetPixelFormatType(pixelBuffer) == kCVPixelFormatType_32BGRA else { return }
        pixelBufferLock.lock()
        var monotonicTimestampUs = timestampUs
        if hasDecodedOutput && monotonicTimestampUs <= latestTimestampUs {
            monotonicTimestampUs = latestTimestampUs &+ 1
        }
        hasDecodedOutput = true
        latestPixelBuffer = pixelBuffer
        latestTimestampUs = monotonicTimestampUs
        unreportedFrames &+= 1
        _ = target.enqueue(pixelBuffer: pixelBuffer, timestampUs: Int64(clamping: monotonicTimestampUs))
        pixelBufferLock.unlock()
        onDecoded?(UInt32(CVPixelBufferGetWidth(pixelBuffer)), UInt32(CVPixelBufferGetHeight(pixelBuffer)), monotonicTimestampUs)
    }

    private func timestampUs(from time: CMTime) -> UInt64 {
        guard time.isValid, time.timescale > 0 else { return 0 }
        let scaled = CMTimeConvertScale(time, timescale: 1_000_000, method: .roundHalfAwayFromZero)
        return scaled.value >= 0 ? UInt64(scaled.value) : 0
    }

    private func captureError(_ message: String) -> NSError {
        NSError(domain: "LuminaSunshine.Screenshot", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }

    private func annexB(_ data: Data) -> [Data] {
        let bytes = [UInt8](data)
        var starts: [(delimiter: Int, payload: Int)] = []
        var index = 0
        while index + 2 < bytes.count {
            if bytes[index] == 0 && bytes[index + 1] == 0 {
                if bytes[index + 2] == 1 { starts.append((index, index + 3)); index += 3; continue }
                if index + 3 < bytes.count && bytes[index + 2] == 0 && bytes[index + 3] == 1 {
                    starts.append((index, index + 4)); index += 4; continue
                }
            }
            index += 1
        }
        return starts.enumerated().compactMap { position, start in
            let end = position + 1 < starts.count ? starts[position + 1].delimiter : bytes.count
            return end > start.payload ? Data(bytes[start.payload..<end]) : nil
        }
    }
    private func lengthPrefix(_ nalus: [Data]) -> Data {
        var out = Data()
        for nalu in nalus {
            guard nalu.count <= maxSnapshotBytes, let length = UInt32(exactly: nalu.count) else { return Data() }
            var wireLength = length.bigEndian
            out.append(Data(bytes: &wireLength, count: 4))
            out.append(nalu)
        }
        return out
    }
    private func makeFormat(nalus: [Data], codec: String, width: UInt32, height: UInt32) -> CMVideoFormatDescription? {
        let parameter = nalus.filter { nalu in
            guard let first = nalu.first else { return false }
            if codec == "h264" {
                return (first & 0x1f) == 7 || (first & 0x1f) == 8
            }
            let type = (first >> 1) & 63
            return type == 32 || type == 33 || type == 34
        }
        guard parameter.count >= 2 else { return nil }
        var out: CMFormatDescription?
        let sizes = parameter.map(\.count)
        withUnsafePointers(parameter, at: 0) { pointers in
                if codec == "h264" {
                    _ = CMVideoFormatDescriptionCreateFromH264ParameterSets(allocator: kCFAllocatorDefault, parameterSetCount: pointers.count, parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: 4, formatDescriptionOut: &out)
                } else if #available(iOS 11.0, *) {
                    _ = CMVideoFormatDescriptionCreateFromHEVCParameterSets(allocator: kCFAllocatorDefault, parameterSetCount: pointers.count, parameterSetPointers: pointers, parameterSetSizes: sizes, nalUnitHeaderLength: 4, extensions: nil, formatDescriptionOut: &out)
                }
        }
        return out
    }

    private func withUnsafePointers(_ values: [Data], at index: Int, _ body: ([UnsafePointer<UInt8>]) -> Void) {
        if index == values.count { body([]); return }
        values[index].withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { body([]); return }
            withUnsafePointers(values, at: index + 1) { rest in body([base.assumingMemoryBound(to: UInt8.self)] + rest) }
        }
    }
}
