import AVFoundation
import Foundation
import ReplayKit
import UIKit

private final class LuminaIosHostInputCallback: NSObject, HostInputCallback {
    func onInputJson(json: String, admission: NativeHostInputAdmission) {
        guard let data = json.data(using: .utf8),
            let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
            let type = object["type"] as? String
        else {
            return
        }
        switch type {
        case "clipboard":
            if let text = object["text"] as? String, !text.isEmpty {
                DispatchQueue.main.async {
                    guard admission.isCurrent() else { return }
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
    private let encoder = LuminaHostVideoEncoder()
    private let owner = LuminaHostCaptureOwner()
    private weak var delegate: LuminaIosHostDelegate?

    @objc public var isRunning: Bool { owner.isRunning }

    @objc public func setDelegate(_ delegate: LuminaIosHostDelegate?) {
        owner.serial { self.delegate = delegate }
    }

    @objc public func start(
        bindAddr: String, certPath: String, fps: UInt32,
        maxWidth: UInt32, maxHeight: UInt32, bitrateKbps: UInt32
    ) throws {
        if owner.isRunning { return }
        guard recorder.isAvailable else {
            throw NSError(
                domain: "LuminaIosHost", code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Screen recording is not available on this device."])
        }
        _ = try owner.begin { epoch in
            try encoder.configure(
                width: Int32(clamping: maxWidth), height: Int32(clamping: maxHeight),
                fps: Int32(clamping: fps), bitrateKbps: Int32(clamping: bitrateKbps))
            var startedNativeHost = false
            do {
                LuminaFfi.setHostInputCallback(callback: LuminaIosHostInputCallback())
                try LuminaFfi.startHost(bindAddr: bindAddr, certPath: certPath, fps: fps)
                startedNativeHost = true
                try LuminaFfi.configureHostVideo(
                    codec: encoder.codec,
                    maxWidth: maxWidth, maxHeight: maxHeight, bitrateKbps: bitrateKbps, maxFps: fps)
            } catch {
                encoder.releaseEncoder()
                if startedNativeHost { try? LuminaFfi.stopHost() }
                throw error
            }
            recorder.isMicrophoneEnabled = false
            recorder.startCapture(
                handler: { [weak self] sample, type, error in
                    guard let self else { return }
                    if let error {
                        self.owner.perform(epoch: epoch) { self.failedCapture(epoch: epoch, error: error) }
                        return
                    }
                    guard type == .video else { return }
                    self.owner.offer(epoch: epoch, sample: sample) { [weak self] sample in
                        guard let self, LuminaFfi.hostIsViewerConnected() else { return }
                        do {
                            let config = LuminaFfi.hostStreamConfig()
                            try self.encoder.configure(
                                width: Int32(clamping: config.maxWidth), height: Int32(clamping: config.maxHeight),
                                fps: Int32(clamping: config.maxFps), bitrateKbps: Int32(clamping: config.bitrateKbps))
                            if LuminaFfi.hostTakeKeyframeRequest() { self.encoder.requestKeyframe() }
                            guard let packet = try self.encoder.encode(sampleBuffer: sample) else { return }
                            try LuminaFfi.hostSendVideoPacket(
                                packet: LuminaEncodedPacket(
                                    width: packet.width, height: packet.height,
                                    timestampUs: packet.timestampUs, keyframe: packet.keyframe, payload: packet.payload)
                            )
                        } catch { self.report(error, epoch: epoch) }
                    }
                },
                completionHandler: { [weak self] error in
                    guard let self, let error else { return }
                    self.owner.perform(epoch: epoch) { self.failedCapture(epoch: epoch, error: error) }
                })
        }
    }

    @objc public func stop() {
        guard
            let stopping = owner.stop(teardown: {
                encoder.releaseEncoder()
                try? LuminaFfi.stopHost()
            })
        else { return }
        recorder.stopCapture { [weak self] error in
            guard let self else { return }
            self.owner.finishedStopping(epoch: stopping)
            if let error { self.report(error, epoch: stopping) }
        }
    }

    private func failedCapture(epoch: UInt64, error: Error) {
        guard
            let stopping = owner.stop(
                epoch: epoch,
                teardown: {
                    encoder.releaseEncoder()
                    try? LuminaFfi.stopHost()
                })
        else { return }
        if recorder.isRecording {
            recorder.stopCapture { [weak self] _ in self?.owner.finishedStopping(epoch: stopping) }
        } else {
            owner.finishedStopping(epoch: stopping)
        }
        report(error, epoch: stopping)
    }

    private func report(_ error: Error, epoch: UInt64) {
        let target = owner.serial { delegate }
        DispatchQueue.main.async { [weak self] in
            guard self?.owner.isCurrent(epoch: epoch) == true else { return }
            target?.onHostError(error.localizedDescription)
        }
    }
}
