import CoreVideo
import Foundation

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

/// Uses the same negotiated-codec, callback-epoch and PTS path as the desktop decoder.
/// Native ownership retains decoded pixel buffers through the Swift presentation handoff.
@objc public class LuminaVideoDecoder: NSObject {
    let presentTarget = LuminaPresentTarget()
    private let lock = NSLock()
    private var decoder: NativeMobileVideoDecoder?
    private weak var configuredOwner: NativeViewerSession?

    func configure(owner: NativeViewerSession) throws {
        lock.lock()
        defer { lock.unlock() }
        decoder?.release()
        decoder = nil
        configuredOwner = nil
        decoder = try owner.createMobileVideoDecoder()
        configuredOwner = owner
    }

    func ensureConfigured(owner: NativeViewerSession) throws {
        lock.lock()
        let alreadyReady = decoder != nil && configuredOwner === owner
        lock.unlock()
        if !alreadyReady {
            try configure(owner: owner)
        }
    }

    func decodeForOwner(
        _ owner: NativeViewerSession,
        payload: Data,
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool
    ) throws -> LuminaDecodedFrame? {
        lock.lock()
        defer { lock.unlock() }
        guard configuredOwner === owner, let decoder else {
            return nil
        }
        guard let frame = try decoder.decode(
            payload: payload, width: width, height: height, timestampUs: timestampUs, keyframe: keyframe)
        else {
            return nil
        }
        return materializeFrame(frame)
    }

    @objc(decodeWithPayload:width:height:timestampUs:keyframe:)
    public func decode(payload: Data, width: UInt32, height: UInt32, timestampUs: UInt64, keyframe: Bool)
        -> LuminaDecodedFrame?
    {
        lock.lock()
        defer { lock.unlock() }
        guard let decoder,
            let frame = try? decoder.decode(
                payload: payload, width: width, height: height, timestampUs: timestampUs, keyframe: keyframe)
        else {
            return nil
        }
        return materializeFrame(frame)
    }

    private func materializeFrame(_ frame: NativeMobileVideoFrame) -> LuminaDecodedFrame? {
        withExtendedLifetime(frame) {
            let info = frame.info()
            let address = frame.pixelBufferAddress()
            if address != 0, let pointer = UnsafeRawPointer(bitPattern: UInt(address)) {
                let pixelBuffer = Unmanaged<CVPixelBuffer>.fromOpaque(pointer).takeUnretainedValue()
                if presentTarget.enqueue(pixelBuffer: pixelBuffer, timestampUs: Int64(clamping: info.timestampUs)) {
                    return LuminaDecodedFrame(
                        width: info.width, height: info.height, timestampUs: info.timestampUs, rgba: Data())
                }
                guard let rgba = try? frame.rgbaFrame() else { return nil }
                return LuminaDecodedFrame(
                    width: rgba.width, height: rgba.height, timestampUs: rgba.timestampUs, rgba: rgba.data)
            }
            return LuminaDecodedFrame(
                width: info.width, height: info.height, timestampUs: info.timestampUs, rgba: info.data)
        }
    }

    @objc public func releaseDecoder() {
        lock.lock()
        decoder?.release()
        decoder = nil
        configuredOwner = nil
        lock.unlock()
        presentTarget.detach()
    }
}
