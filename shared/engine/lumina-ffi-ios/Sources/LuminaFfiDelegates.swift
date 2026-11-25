import Foundation

@objc public protocol LuminaCursorDelegate {
    func onRemoteCursor(displayIndex: UInt32, visible: Bool, x: Float, y: Float, width: UInt32, height: UInt32, hotspotX: UInt32, hotspotY: UInt32, rgba: Data, reset: Bool)
}

@objc public protocol LuminaFrameDelegate {
    func onFrame(width: UInt32, height: UInt32, timestampUs: UInt64, rgba: Data, stride: UInt32)
}

@objc public protocol LuminaMetricsDelegate {
    func onMetrics(latencyMs: Double, fps: Double, bitrateKbps: Double, packetLoss: Double, jitterMs: Double)
}

@objc public protocol LuminaClipboardDelegate {
    func onClipboard(text: String)
    func onClipboardImage(mimeType: String, data: Data)
}

@objc public protocol LuminaFileTransferDelegate {
    func onTransfersChanged(transfers: [NSDictionary])
}

@objc public protocol LuminaCollabDelegate {
    func onCursor(participantId: String, name: String, x: Float, y: Float, active: Bool)
    func onParticipant(participantId: String, name: String, joined: Bool)
}

@objc public protocol LuminaAudioDelegate {
    func onAudioFrame(timestampUs: UInt64, sampleRate: UInt32, channels: UInt8, samples: Data)
}

@objc public protocol LuminaChatDelegate {
    func onChat(text: String, fromHost: Bool, timestampUs: UInt64)
}

@objc public protocol LuminaMicCaptureDelegate {
    func onMicPcm(samples: Data)
}

@objc public protocol LuminaVncClipboardDelegate {
    func onClipboard(text: String)
    func onClipboardImage(mimeType: String, data: Data)
}

/// The delegate receives display metadata and app-owned finishing status only.
@objc public protocol LuminaReceivedCatalogDelegate {
    func onReceivedFiles(snapshot: NSDictionary)
}

final class BridgeFrameCallback: FrameCallback, @unchecked Sendable {
    private let delegate: LuminaFrameDelegate

    init(delegate: LuminaFrameDelegate) {
        self.delegate = delegate
    }

    func onFrame(frame: LuminaVideoFrame) {
        delegate.onFrame(
            width: frame.width,
            height: frame.height,
            timestampUs: frame.timestampUs,
            rgba: frame.data,
            stride: frame.stride
        )
    }
}

final class BridgeDecodedPacketCallback: EncodedPacketCallback, @unchecked Sendable {
    private weak var bridge: LuminaFfiBridge?
    private weak var owner: NativeViewerSession?
    private let delegate: LuminaFrameDelegate

    init(bridge: LuminaFfiBridge, owner: NativeViewerSession, delegate: LuminaFrameDelegate) {
        self.bridge = bridge
        self.owner = owner
        self.delegate = delegate
    }

    func onPacket(packet: LuminaEncodedPacket) {
        if let owner { bridge?.emitDecodedFrame(packet, owner: owner, delegate: delegate) }
    }
}

final class BridgeMetricsCallback: MetricsCallback, @unchecked Sendable {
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

final class BridgeClipboardCallback: ClipboardCallback, @unchecked Sendable {
    private let delegate: LuminaClipboardDelegate

    init(delegate: LuminaClipboardDelegate) {
        self.delegate = delegate
    }

    func onClipboard(text: String) {
        delegate.onClipboard(text: text)
    }

    func onClipboardImage(mimeType: String, data: Data) {
        delegate.onClipboardImage(mimeType: mimeType, data: data)
    }
}

final class BridgeFileCallback: FileTransferCallback, @unchecked Sendable {
    private let delegate: LuminaFileTransferDelegate

    init(delegate: LuminaFileTransferDelegate) {
        self.delegate = delegate
    }

    func onTransfersChanged(transfers: [LuminaFileTransfer]) {
        delegate.onTransfersChanged(transfers: transfers.map(fileTransferDictionary))
    }
}

final class BridgeCollabCallback: CollabCallback, @unchecked Sendable {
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

final class BridgeVncClipboardCallback: LuminaVncClipboardCallback, @unchecked Sendable {
    private let delegate: LuminaVncClipboardDelegate

    init(delegate: LuminaVncClipboardDelegate) {
        self.delegate = delegate
    }

    func onClipboard(text: String) {
        delegate.onClipboard(text: text)
    }

    func onClipboardImage(mimeType: String, data: Data) {
        delegate.onClipboardImage(mimeType: mimeType, data: data)
    }
}

final class BridgeAudioCallback: AudioCallback, @unchecked Sendable {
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

final class BridgeChatCallback: ChatCallback, @unchecked Sendable {
    private let delegate: LuminaChatDelegate

    init(delegate: LuminaChatDelegate) {
        self.delegate = delegate
    }

    func onChat(text: String, fromHost: Bool, timestampUs: UInt64) {
        delegate.onChat(text: text, fromHost: fromHost, timestampUs: timestampUs)
    }
}

final class BridgeCursorCallback: CursorCallback, @unchecked Sendable {
    private let delegate: LuminaCursorDelegate

    init(delegate: LuminaCursorDelegate) {
        self.delegate = delegate
    }

    func onRemoteCursor(cursor: LuminaRemoteCursor) {
        delegate.onRemoteCursor(
            displayIndex: cursor.displayIndex,
            visible: cursor.visible,
            x: cursor.x,
            y: cursor.y,
            width: cursor.width,
            height: cursor.height,
            hotspotX: cursor.hotspotX,
            hotspotY: cursor.hotspotY,
            rgba: cursor.rgba,
            reset: cursor.reset
        )
    }
}

final class BridgeReceivedCatalogCallback: ReceivedCatalogCallback, @unchecked Sendable {
    private let delegate: LuminaReceivedCatalogDelegate

    init(_ delegate: LuminaReceivedCatalogDelegate) {
        self.delegate = delegate
    }

    func onReceivedFiles(snapshot: LuminaReceivedCatalogSnapshot) {
        delegate.onReceivedFiles(snapshot: receivedCatalogDictionary(snapshot))
    }
}

func displayDictionary(_ display: LuminaDisplay) -> NSDictionary {
    [
        "index": display.index,
        "width": display.width,
        "height": display.height,
        "name": display.name,
        "primary": display.primary,
    ]
}

func remoteDirectoryDictionary(_ listing: LuminaRemoteDirListing) -> NSDictionary {
    var value: [String: Any] = [
        "currentPath": listing.currentPath,
        "parentPath": listing.parentPath as Any,
        "entries": listing.entries.map { entry in
            [
                "name": entry.name,
                "path": entry.path,
                "isDirectory": entry.isDir,
                "sizeBytes": entry.sizeBytes,
            ] as NSDictionary
        },
        "shortcuts": listing.shortcuts.map { shortcut in
            [
                "id": shortcut.id,
                "label": shortcut.label,
                "path": shortcut.path,
            ] as NSDictionary
        },
        "error": listing.error as Any,
        "truncated": NSNumber(value: listing.truncated),
    ]
    if let capability = listing.folderTransfer {
        value["folderTransfer"] = [
            "version": NSNumber(value: capability.version),
            "download": capability.download,
            "upload": capability.upload,
        ] as NSDictionary
    }
    return value as NSDictionary
}

func downloadReceipt(_ receipt: LuminaDownloadReceipt) -> NSDictionary {
    var result: [String: Any] = ["bytes": receipt.bytes]
    if let token = receipt.completionToken { result["completionToken"] = token }
    return result as NSDictionary
}

func fileTransferDictionary(_ transfer: LuminaFileTransfer) -> NSDictionary {
    let state: String
    switch transfer.state {
    case .pending: state = "Pending"
    case .transferring: state = "Transferring"
    case .waitingForReceiver: state = "WaitingForReceiver"
    case .savingReceivedFile: state = "SavingReceivedFile"
    case .cancelling: state = "Cancelling"
    case .completed: state = "Completed"
    case .cancelled: state = "Cancelled"
    case .failed: state = "Failed"
    case .interrupted: state = "Interrupted"
    }
    var value: [String: Any] = [
        "transferId": transfer.transferId,
        "bytesTransferred": NSNumber(value: transfer.bytesTransferred),
        "totalBytes": NSNumber(value: transfer.totalBytes),
        "state": state,
        "fileName": transfer.fileName,
        "direction": transfer.direction == .upload ? "UPLOAD" : "DOWNLOAD",
        "canCancel": transfer.canCancel,
    ]
    value["itemKind"] = transfer.itemKind == .folder ? "Folder" : "File"
    if let token = transfer.receivedFileToken { value["receivedFileToken"] = token }
    if let token = transfer.receivedFolderToken { value["receivedFolderToken"] = token }
    if let confirmation = transfer.folderConfirmation {
        value["folderConfirmation"] = confirmation == .confirmed ? "Confirmed" : "PublishedUnconfirmed"
    }
    if let failure = transfer.error {
        switch failure {
        case .permissionDenied: value["error"] = "PermissionDenied"
        case .destinationUnavailable: value["error"] = "DestinationUnavailable"
        case .destinationExists: value["error"] = "DestinationExists"
        case .sourceReadFailed: value["error"] = "SourceReadFailed"
        case .writeFailed: value["error"] = "WriteFailed"
        case .incomplete: value["error"] = "Incomplete"
        case .peerUpdateRequired: value["error"] = "PeerUpdateRequired"
        case .disconnected: value["error"] = "Disconnected"
        case .timedOut: value["error"] = "TimedOut"
        case .invalidResponse: value["error"] = "InvalidResponse"
        }
    }
    return value as NSDictionary
}

func receivedCatalogDictionary(_ snapshot: LuminaReceivedCatalogSnapshot) -> NSDictionary {
    [
        "revision": NSNumber(value: snapshot.revision),
        "pendingCount": NSNumber(value: snapshot.pendingCount),
        "retryableCount": NSNumber(value: snapshot.retryableCount),
        "files": snapshot.files.map { row in
            [
                "completionToken": row.completionToken,
                "catalogId": row.catalogId,
                "name": row.name,
                "size": NSNumber(value: row.size),
            ] as NSDictionary
        },
    ] as NSDictionary
}

func protocolConfigurationError(_ failure: LuminaFfiError) -> NSError {
    if case .InvalidInput(let message) = failure {
        return NSError(domain: "InvalidInput", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
    return failure as NSError
}
