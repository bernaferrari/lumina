import Foundation

@objc public protocol LuminaFrameDelegate {
    func onFrame(width: UInt32, height: UInt32, timestampUs: UInt64, rgba: Data, stride: UInt32)
}

@objc public protocol LuminaMetricsDelegate {
    func onMetrics(latencyMs: Double, fps: Double, bitrateKbps: Double, packetLoss: Double, jitterMs: Double)
}

@objc public protocol LuminaClipboardDelegate {
    func onClipboard(text: String)
}

@objc public protocol LuminaFileTransferDelegate {
    func onProgress(transferId: String, bytesTransferred: UInt64, totalBytes: UInt64)
}

@objc public protocol LuminaCollabDelegate {
    func onCursor(participantId: String, name: String, x: Float, y: Float, active: Bool)
    func onParticipant(participantId: String, name: String, joined: Bool)
}

@objc public protocol LuminaAudioDelegate {
    func onAudioFrame(timestampUs: UInt64, sampleRate: UInt32, channels: UInt8, samples: Data)
}

@objc public class LuminaFfiBridge: NSObject {
    @objc public static let shared = LuminaFfiBridge()
    private let decoder = LuminaAv1Decoder()
    private var frameDelegate: LuminaFrameDelegate?

    @objc public func initializeWithSessionId(
        _ sessionId: String,
        relayEndpoint: String?,
        capabilitiesJson: String
    ) {
        LuminaFfi.initialize(
            sessionId: sessionId,
            relayEndpoint: relayEndpoint,
            capabilitiesJson: capabilitiesJson
        )
    }

    @objc public func connectViewer() throws {
        try LuminaFfi.connect()
    }

    @objc public func disconnectViewer() throws {
        decoder.releaseDecoder()
        try LuminaFfi.disconnect()
    }

    @objc public func startDecodedFramePump(delegate: LuminaFrameDelegate) {
        frameDelegate = delegate
        LuminaFfi.startEncodedFramePump(callback: BridgeDecodedPacketCallback(bridge: self))
    }

    @objc public func startMetricsPump(delegate: LuminaMetricsDelegate) {
        LuminaFfi.startMetricsPump(callback: BridgeMetricsCallback(delegate: delegate))
    }

    @objc public func startControlPump(
        clipboardDelegate: LuminaClipboardDelegate,
        fileDelegate: LuminaFileTransferDelegate,
        collabDelegate: LuminaCollabDelegate,
        audioDelegate: LuminaAudioDelegate
    ) {
        LuminaFfi.startControlPump(
            clipboardCallback: BridgeClipboardCallback(delegate: clipboardDelegate),
            fileCallback: BridgeFileCallback(delegate: fileDelegate),
            collabCallback: BridgeCollabCallback(delegate: collabDelegate),
            audioCallback: BridgeAudioCallback(delegate: audioDelegate)
        )
    }

    @objc public func setIncomingDirectory(path: String) {
        LuminaFfi.setIncomingDirectory(path: path)
    }

    @objc public func sendInputWithSerialized(_ serialized: String) throws {
        try LuminaFfi.sendInput(serialized: serialized)
    }

    @objc public func sendTextInputWithText(_ text: String) throws {
        try LuminaFfi.sendTextInput(text: text)
    }

    @objc public func sendCurtainWithEnabled(_ enabled: Bool) throws {
        try LuminaFfi.sendCurtain(enabled: enabled)
    }

    @objc public func sendClipboardWithText(_ text: String) throws {
        try LuminaFfi.sendClipboard(text: text)
    }

    @objc public func sendCollabCursor(
        participantId: String,
        name: String,
        x: Float,
        y: Float,
        active: Bool
    ) throws {
        try LuminaFfi.sendCollabCursor(
            participantId: participantId,
            name: name,
            x: x,
            y: y,
            active: active
        )
    }

    @objc public func startFileTransferWithPath(_ path: String, direction: String) throws -> String {
        try LuminaFfi.startFileTransfer(path: path, direction: direction)
    }

    @objc public func getDisplayList() -> [NSDictionary] {
        LuminaFfi.getDisplays().map(displayDictionary)
    }

    @objc public func fetchDisplayList() throws -> [NSDictionary] {
        try LuminaFfi.fetchDisplays().map(displayDictionary)
    }

    @objc public func selectDisplayWithIndex(_ index: UInt32) throws {
        try LuminaFfi.selectDisplay(index: index)
    }

    @objc public func startAudioStream() {
        LuminaFfi.startAudio()
    }

    @objc public func stopAudioStream() {
        LuminaFfi.stopAudio()
    }

    @objc public func sendAudioWithSamples(_ samples: Data) throws {
        try LuminaFfi.sendAudio(samples: samples)
    }

    @objc public func startHost(bindAddr: String, certPath: String, fps: UInt32) throws {
        try LuminaFfi.startHost(bindAddr: bindAddr, certPath: certPath, fps: fps)
    }

    @objc public func stopHost() throws {
        try LuminaFfi.stopHost()
    }

    @objc public func hostIsViewerConnected() -> Bool {
        LuminaFfi.hostIsViewerConnected()
    }

    @objc public func hostSendVideoPacket(
        width: UInt32,
        height: UInt32,
        timestampUs: UInt64,
        keyframe: Bool,
        payload: Data
    ) throws {
        try LuminaFfi.hostSendVideoPacket(
            packet: LuminaEncodedPacket(
                width: width,
                height: height,
                timestampUs: timestampUs,
                keyframe: keyframe,
                payload: payload
            )
        )
    }

    fileprivate func emitDecodedFrame(_ packet: LuminaEncodedPacket) {
        guard let decoded = decoder.decode(
            payload: packet.payload,
            width: packet.width,
            height: packet.height,
            timestampUs: packet.timestampUs,
            keyframe: packet.keyframe
        ) else { return }
        frameDelegate?.onFrame(
            width: decoded.width,
            height: decoded.height,
            timestampUs: decoded.timestampUs,
            rgba: decoded.rgba,
            stride: decoded.width * 4
        )
    }

    private func displayDictionary(_ display: LuminaDisplay) -> NSDictionary {
        [
            "index": display.index,
            "width": display.width,
            "height": display.height,
            "name": display.name,
            "primary": display.primary,
        ]
    }
}

private final class BridgeDecodedPacketCallback: EncodedPacketCallback {
    private weak var bridge: LuminaFfiBridge?

    init(bridge: LuminaFfiBridge) {
        self.bridge = bridge
    }

    func onPacket(packet: LuminaEncodedPacket) {
        bridge?.emitDecodedFrame(packet)
    }
}

private final class BridgeMetricsCallback: MetricsCallback {
    private let delegate: LuminaMetricsDelegate

    init(delegate: LuminaMetricsDelegate) {
        self.delegate = delegate
    }

    func onMetrics(metrics: LuminaStreamMetrics) {
        delegate.onMetrics(
            latencyMs: metrics.latencyMs,
            fps: metrics.fps,
            bitrateKbps: metrics.bitrateKbps,
            packetLoss: metrics.packetLoss,
            jitterMs: metrics.jitterMs
        )
    }
}

private final class BridgeClipboardCallback: ClipboardCallback {
    private let delegate: LuminaClipboardDelegate

    init(delegate: LuminaClipboardDelegate) {
        self.delegate = delegate
    }

    func onClipboard(text: String) {
        delegate.onClipboard(text: text)
    }
}

private final class BridgeFileCallback: FileTransferCallback {
    private let delegate: LuminaFileTransferDelegate

    init(delegate: LuminaFileTransferDelegate) {
        self.delegate = delegate
    }

    func onProgress(transferId: String, bytesTransferred: UInt64, totalBytes: UInt64) {
        delegate.onProgress(
            transferId: transferId,
            bytesTransferred: bytesTransferred,
            totalBytes: totalBytes
        )
    }
}

private final class BridgeCollabCallback: CollabCallback {
    private let delegate: LuminaCollabDelegate

    init(delegate: LuminaCollabDelegate) {
        self.delegate = delegate
    }

    func onCursor(participantId: String, name: String, x: Float, y: Float, active: Bool) {
        delegate.onCursor(
            participantId: participantId,
            name: name,
            x: x,
            y: y,
            active: active
        )
    }

    func onParticipant(participantId: String, name: String, joined: Bool) {
        delegate.onParticipant(participantId: participantId, name: name, joined: joined)
    }
}

private final class BridgeAudioCallback: AudioCallback {
    private let delegate: LuminaAudioDelegate

    init(delegate: LuminaAudioDelegate) {
        self.delegate = delegate
    }

    func onAudioFrame(timestampUs: UInt64, sampleRate: UInt32, channels: UInt8, samples: Data) {
        delegate.onAudioFrame(
            timestampUs: timestampUs,
            sampleRate: sampleRate,
            channels: channels,
            samples: samples
        )
    }
}