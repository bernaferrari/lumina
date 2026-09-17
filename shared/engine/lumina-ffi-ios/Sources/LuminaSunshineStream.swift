import AVFoundation
import CoreMedia
import Foundation
import VideoToolbox

/// iOS Sunshine bridge. Blocking calls are deliberate: Kotlin invokes these
/// methods from its IO dispatcher.
@objc public final class LuminaSunshineStream: NSObject {
    private var connection: SunshineConnection?
    private let presenter: LuminaSunshineVideoPresenter
    private let lock = NSLock()
    private var lastIdr = Date.distantPast

    @objc public init(view: LuminaGpuVideoView) {
        presenter = LuminaSunshineVideoPresenter(view: view)
        super.init()
    }

    @objc(openHost:identityJson:codec:width:height:fps:bitrateKbps:error:)
    public func open(host: String, identityJson: String, codec: String, width: UInt32, height: UInt32, fps: UInt32, bitrateKbps: UInt32) throws {
        guard codec == "h264" || codec == "hevc" else { throw NSError(domain: "LuminaSunshine", code: 1, userInfo: [NSLocalizedDescriptionKey: "iOS Sunshine supports H.264 and HEVC"]) }
        presenter.setCodec(codec)
        let opened = try SunshineConnection.open(host: host, identityJson: identityJson, codec: codec, width: width, height: height, fps: fps, bitrateKbps: bitrateKbps)
        lock.lock(); connection = opened; lock.unlock()
    }

    @objc public func pollAndPresent() throws -> NSNumber {
        lock.lock(); let connection = self.connection; lock.unlock()
        guard let connection, let packet = try connection.pollFrame() else { return false }
        let presented = presenter.present(payload: packet.payload, width: packet.width, height: packet.height, timestampUs: packet.timestampUs)
        if !presented && Date().timeIntervalSince(lastIdr) >= 1 { try connection.requestIdr(); lastIdr = Date() }
        return NSNumber(value: presented)
    }
    private func currentConnection() -> SunshineConnection? { lock.lock(); defer { lock.unlock() }; return connection }
    @objc public func sendMouseMoveAbsolute(x: Float, y: Float) throws { try currentConnection()?.sendMouseMoveAbsolute(x: x, y: y) }
    @objc public func sendMouseMoveRelative(dx: Float, dy: Float) throws { try currentConnection()?.sendMouseMoveRelative(dx: dx, dy: dy) }
    @objc public func sendMouseButton(button: UInt8, pressed: Bool) throws { try currentConnection()?.sendMouseButton(button: button, pressed: pressed) }
    @objc public func sendScroll(dx: Float, dy: Float) throws { try currentConnection()?.sendScroll(dx: dx, dy: dy) }
    @objc public func sendKey(keyCode: UInt32, pressed: Bool) throws { try currentConnection()?.sendKey(keyCode: keyCode, pressed: pressed) }
    @objc public func sendText(_ text: String) throws { try currentConnection()?.sendText(text: text) }
    @objc public func stop() { lock.lock(); let connection = self.connection; self.connection = nil; lock.unlock(); connection?.stop(); presenter.reset() }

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

private final class LuminaSunshineVideoPresenter {
    private weak var view: LuminaGpuVideoView?
    private var configuredCodec = "h264"
    private var format: CMVideoFormatDescription?
    private var codec: String?
    private var parameterSets: [Data] = []
    init(view: LuminaGpuVideoView) { self.view = view }
    func setCodec(_ codec: String) { reset(); configuredCodec = codec }
    func reset() {
        format = nil; codec = nil; parameterSets = []
        if let view { DispatchQueue.main.async { view.displayLayer.flushAndRemoveImage() } }
    }

    func present(payload: Data, width: UInt32, height: UInt32, timestampUs: UInt64) -> Bool {
        let nalus = annexB(payload)
        guard !nalus.isEmpty, let view else { return false }
        let kind = configuredCodec
        let sets = nalus.filter { nal in
            let type = kind == "h264" ? (nal[0] & 31) : ((nal[0] >> 1) & 63)
            return kind == "h264" ? (type == 7 || type == 8) : (32...34).contains(type)
        }
        if !sets.isEmpty && sets != parameterSets {
            if let next = makeFormat(nalus: sets, codec: kind, width: width, height: height) {
                format = next; parameterSets = sets; codec = kind
            }
        }
        guard let format else { return false }
        let avcc = lengthPrefix(nalus)
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: avcc.count, flags: 0, blockBufferOut: &block) == noErr, let block else { return false }
        avcc.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: avcc.count) }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: Int64(timestampUs), timescale: 1_000_000), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: [avcc.count], sampleBufferOut: &sample) == noErr, let sample else { return false }
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) {
            let dictionary = unsafeBitCast(CFArrayGetValueAtIndex(attachments, 0), to: CFMutableDictionary.self)
            CFDictionarySetValue(dictionary, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(), Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        }
        // Compressed interframes must stay ordered: never replace pending samples.
        // The shared session invokes this on IO; synchronizing only presentation
        // bounds memory without copying decoded pixels through Kotlin.
        return DispatchQueue.main.sync {
            if view.displayLayer.status == .failed { view.displayLayer.flush() }
            guard view.displayLayer.isReadyForMoreMediaData else { return false }
            view.displayLayer.enqueue(sample)
            return view.displayLayer.status == .rendering
        }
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
    private func lengthPrefix(_ n: [Data]) -> Data { var out = Data(); for x in n { var len = UInt32(x.count).bigEndian; out.append(Data(bytes: &len, count: 4)); out.append(x) }; return out }
    private func makeFormat(nalus: [Data], codec: String, width: UInt32, height: UInt32) -> CMVideoFormatDescription? {
        let parameter = nalus.filter { codec == "h264" ? (($0.first! & 0x1f) == 7 || ($0.first! & 0x1f) == 8) : ((($0.first! >> 1) & 63) == 32 || (($0.first! >> 1) & 63) == 33 || (($0.first! >> 1) & 63) == 34) }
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
