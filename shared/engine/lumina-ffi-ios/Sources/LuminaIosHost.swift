import AVFoundation
import Foundation
import ReplayKit
import UIKit

private final class LuminaIosHostInputCallback: NSObject, HostInputCallback {
    func onInputJson(json: String) {
        guard let data = json.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = object["type"] as? String else {
            return
        }
        switch type {
        case "clipboard":
            if let text = object["text"] as? String, !text.isEmpty {
                DispatchQueue.main.async {
                    UIPasteboard.general.string = text
                }
            }
        default:
            break
        }
    }
}

@objc public protocol LuminaIosHostDelegate: AnyObject {
    func onHostError(_ message: String)
}

@objc public class LuminaIosHost: NSObject {
    @objc public static let shared = LuminaIosHost()

    private let recorder = RPScreenRecorder.shared()
    private let encoder = LuminaAv1Encoder()
    private let queue = DispatchQueue(label: "com.luminaflex.ios-host", qos: .userInitiated)
    private var running = false
    private var startedAtUs: UInt64 = 0
    private weak var delegate: LuminaIosHostDelegate?

    @objc public var isRunning: Bool { running }

    @objc public func setDelegate(_ delegate: LuminaIosHostDelegate?) {
        self.delegate = delegate
    }

    @objc public func start(
        bindAddr: String,
        certPath: String,
        fps: UInt32,
        maxWidth: UInt32,
        maxHeight: UInt32,
        bitrateKbps: UInt32
    ) throws {
        if running { return }
        guard recorder.isAvailable else {
            throw NSError(
                domain: "LuminaIosHost",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Screen recording is not available on this device."]
            )
        }

        LuminaFfi.setHostInputCallback(callback: LuminaIosHostInputCallback())
        try LuminaFfi.startHost(bindAddr: bindAddr, certPath: certPath, fps: fps)
        encoder.configure(
            width: Int32(maxWidth),
            height: Int32(maxHeight),
            fps: Int32(fps),
            bitrateKbps: Int32(bitrateKbps)
        )
        startedAtUs = UInt64(Date().timeIntervalSince1970 * 1_000_000)
        running = true
        recorder.isMicrophoneEnabled = false

        try recorder.startCapture(handler: { [weak self] sampleBuffer, bufferType, error in
            guard let self, self.running else { return }
            if let error {
                self.delegate?.onHostError(error.localizedDescription)
                return
            }
            guard bufferType == .video else { return }
            self.queue.async {
                guard let packet = self.encoder.encode(sampleBuffer: sampleBuffer) else { return }
                do {
                    try LuminaFfi.hostSendVideoPacket(
                        packet: LuminaEncodedPacket(
                            width: packet.width,
                            height: packet.height,
                            timestampUs: packet.timestampUs,
                            keyframe: packet.keyframe,
                            payload: packet.payload
                        )
                    )
                } catch {
                    self.delegate?.onHostError(error.localizedDescription)
                }
            }
        })
    }

    @objc public func stop() {
        guard running else { return }
        running = false
        recorder.stopCapture { [weak self] error in
            if let error {
                self?.delegate?.onHostError(error.localizedDescription)
            }
        }
        encoder.releaseEncoder()
        try? LuminaFfi.stopHost()
    }
}