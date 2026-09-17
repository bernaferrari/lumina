import AVFoundation
import CoreMedia
import Foundation
import VideoToolbox

/// iOS Sunshine bridge. Blocking calls are deliberate: Kotlin invokes these
/// methods from its IO dispatcher.
@objc public final class LuminaSunshineStream: NSObject {
    private var connection: SunshineConnection?
    private let presenter: LuminaSunshineVideoPresenter

    @objc public init(view: LuminaGpuVideoView) {
        presenter = LuminaSunshineVideoPresenter(view: view)
        super.init()
    }

    @objc(openHost:identityJson:codec:width:height:fps:bitrateKbps:)
    public func open(host: String, identityJson: String, codec: String, width: UInt32, height: UInt32, fps: UInt32, bitrateKbps: UInt32) throws {
        guard codec == "h264" || codec == "hevc" else { throw NSError(domain: "LuminaSunshine", code: 1, userInfo: [NSLocalizedDescriptionKey: "iOS Sunshine supports H.264 and HEVC"]) }
        connection = try SunshineConnection.open(host: host, identityJson: identityJson, codec: codec, width: width, height: height, fps: fps, bitrateKbps: bitrateKbps)
    }

    @objc public func pollAndPresent() throws -> Bool {
        guard let connection, let packet = try connection.pollFrame() else { return false }
        return presenter.present(payload: packet.payload, width: packet.width, height: packet.height, timestampUs: packet.timestampUs)
    }
    @objc public func sendMouseMoveAbsolute(x: Float, y: Float) throws { try connection?.sendMouseMoveAbsolute(x: x, y: y) }
    @objc public func sendMouseMoveRelative(dx: Float, dy: Float) throws { try connection?.sendMouseMoveRelative(dx: dx, dy: dy) }
    @objc public func sendMouseButton(button: UInt8, pressed: Bool) throws { try connection?.sendMouseButton(button: button, pressed: pressed) }
    @objc public func sendScroll(dx: Float, dy: Float) throws { try connection?.sendScroll(dx: dx, dy: dy) }
    @objc public func sendKey(keyCode: UInt32, pressed: Bool) throws { try connection?.sendKey(keyCode: keyCode, pressed: pressed) }
    @objc public func sendText(_ text: String) throws { try connection?.sendText(text: text) }
    @objc public func stop() { connection?.stop(); connection = nil; presenter.reset() }

    @objc public static func availableCodecs() -> Set<String> {
        var result = Set<String>()
        if VTIsHardwareDecodeSupported(kCMVideoCodecType_H264) { result.insert("h264") }
        if #available(iOS 11.0, *), VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC) { result.insert("hevc") }
        return result
    }
    @objc public static func generateIdentity(deviceName: String) throws -> String { try sunshineGenerateIdentity(deviceName: deviceName) }
    @objc public static func pair(host: String, pin: String, identityJson: String) throws -> String { try sunshinePair(host: host, pin: pin, identityJson: identityJson) }
}

private final class LuminaSunshineVideoPresenter {
    private weak var view: LuminaGpuVideoView?
    private var format: CMVideoFormatDescription?
    private var codec: String?
    init(view: LuminaGpuVideoView) { self.view = view }
    func reset() { format = nil; codec = nil }

    func present(payload: Data, width: UInt32, height: UInt32, timestampUs: UInt64) -> Bool {
        let nalus = annexB(payload)
        guard !nalus.isEmpty, let view else { return false }
        let kind = nalus.first!.first! & 0x1f == 7 ? "h264" : "hevc"
        if format == nil || codec != kind { format = makeFormat(nalus: nalus, codec: kind, width: width, height: height); codec = kind }
        guard let format else { return false }
        let avcc = lengthPrefix(nalus)
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: kCFAllocatorDefault, memoryBlock: nil, blockLength: avcc.count, blockAllocator: kCFAllocatorDefault, customBlockSource: nil, offsetToData: 0, dataLength: avcc.count, flags: 0, blockBufferOut: &block) == noErr, let block else { return false }
        avcc.withUnsafeBytes { _ = CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block, offsetIntoDestination: 0, dataLength: avcc.count) }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMTime(value: Int64(timestampUs), timescale: 1_000_000), decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        guard CMSampleBufferCreateReady(allocator: kCFAllocatorDefault, dataBuffer: block, formatDescription: format, sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1, sampleSizeArray: [avcc.count], sampleBufferOut: &sample) == noErr, let sample else { return false }
        if view.displayLayer.status == .failed { view.displayLayer.flush() }
        view.displayLayer.enqueue(sample)
        return true
    }

    private func annexB(_ data: Data) -> [Data] {
        let b = [UInt8](data); var starts: [Int] = []; var i = 0
        while i + 3 < b.count { if b[i] == 0 && b[i+1] == 0 && (b[i+2] == 1 || (i+3 < b.count && b[i+2] == 0 && b[i+3] == 1)) { starts.append(i + (b[i+2] == 1 ? 3 : 4)); i += 4 } else { i += 1 } }
        return starts.enumerated().compactMap { n, s in let e = n + 1 < starts.count ? starts[n+1] - (b[starts[n+1]-1] == 1 ? 3 : 4) : b.count; return e > s ? Data(b[s..<e]) : nil }
    }
    private func lengthPrefix(_ n: [Data]) -> Data { var out = Data(); for x in n { var len = UInt32(x.count).bigEndian; out.append(Data(bytes: &len, count: 4)); out.append(x) }; return out }
    private func makeFormat(nalus: [Data], codec: String, width: UInt32, height: UInt32) -> CMVideoFormatDescription? {
        let parameter = nalus.filter { codec == "h264" ? (($0.first! & 0x1f) == 7 || ($0.first! & 0x1f) == 8) : (($0.first! >> 1) == 32 || ($0.first! >> 1) == 33 || ($0.first! >> 1) == 34) }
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
            withUnsafePointers(values, at: index + 1) { rest in body([UnsafePointer<UInt8>(base)] + rest) }
        }
    }
}
