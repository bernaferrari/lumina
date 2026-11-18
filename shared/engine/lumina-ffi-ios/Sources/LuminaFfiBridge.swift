import Foundation
import Security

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

@objc public class LuminaFfiBridge: NSObject {
    @objc public static let shared = LuminaFfiBridge()
    private let viewerLock = NSRecursiveLock()
    private var viewer: NativeViewerSession?
    private var ownedVnc: NativeVncSession?
    private let decoder = LuminaVideoDecoder()

    @objc public static func newViewerBridge() -> LuminaFfiBridge { LuminaFfiBridge() }

    private func withVnc<T>(
        _ operation: (NativeVncSession) throws -> T,
        legacy: () throws -> T
    ) rethrows -> T {
        if let ownedVnc { return try operation(ownedVnc) }
        return try legacy()
    }

    private func requireViewer() throws -> NativeViewerSession {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        guard let viewer else {
            throw NSError(domain: "Lumina.NativeViewer", code: 1,
                          userInfo: [NSLocalizedDescriptionKey: "The viewer session has ended."])
        }
        return viewer
    }

    @objc public func nativeGeneration() -> UInt64 {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        return viewer?.generation() ?? 0
    }
    private let pcmPlayer = LuminaPcmAudioPlayer()
    private let micCapture = LuminaMicCapture()
    private var micCaptureDelegate: LuminaMicCaptureDelegate?

    /// Returns the stable 256-bit credential key for this installation, creating
    /// it in the device-only Keychain on first use.
    @objc public func deviceSecretKeyAndReturnError(_ error: NSErrorPointer) -> NSData? {
        let service = "com.lumina.credential-key"
        let account = "device-key-v1"
        let lookup: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var existing: CFTypeRef?
        let lookupStatus = SecItemCopyMatching(lookup as CFDictionary, &existing)
        if lookupStatus == errSecSuccess, let data = existing as? Data, data.count == 32 {
            return data as NSData
        }
        guard lookupStatus == errSecItemNotFound || lookupStatus == errSecSuccess else {
            error?.pointee = NSError(
                domain: NSOSStatusErrorDomain,
                code: Int(lookupStatus),
                userInfo: [NSLocalizedDescriptionKey: "Unable to read the credential key from Keychain."]
            )
            return nil
        }

        var key = Data(count: 32)
        let randomStatus = key.withUnsafeMutableBytes { bytes in
            SecRandomCopyBytes(kSecRandomDefault, bytes.count, bytes.baseAddress!)
        }
        guard randomStatus == errSecSuccess else {
            error?.pointee = NSError(
                domain: NSOSStatusErrorDomain,
                code: Int(randomStatus),
                userInfo: [NSLocalizedDescriptionKey: "Unable to generate a credential key."]
            )
            return nil
        }

        let insert: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
            kSecValueData as String: key,
        ]
        let insertStatus = SecItemAdd(insert as CFDictionary, nil)
        guard insertStatus == errSecSuccess else {
            error?.pointee = NSError(
                domain: NSOSStatusErrorDomain,
                code: Int(insertStatus),
                userInfo: [NSLocalizedDescriptionKey: "Unable to store the credential key in Keychain."]
            )
            return nil
        }
        return key as NSData
    }

    @objc public func initializeWithSessionId(
        _ sessionId: String,
        relayEndpoint: String?,
        capabilitiesJson: String
    ) throws {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        let previous = viewer
        viewer = nil
        decoder.releaseDecoder()
        defer { try? previous?.disconnect() }
        let next = try NativeViewerSession.open(
            sessionId: sessionId,
            relayEndpoint: relayEndpoint,
            capabilitiesJson: capabilitiesJson
        )
        // Codec initialization waits for the authenticated negotiated session.
        viewer = next
    }

    @objc public func runtimeIdentity() -> String { LuminaFfi.runtimeIdentity() }

    @objc public func connectedEndpoint() -> String? {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        return viewer?.connectedEndpoint()
    }

    @objc public func connectViewer() throws {
        let owner = try requireViewer()
        try owner.connect()
        viewerLock.lock()
        defer { viewerLock.unlock() }
        if viewer === owner {
            try decoder.configure(owner: owner)
        }
    }

    @objc public func disconnectViewer() throws {
        viewerLock.lock()
        let owner = viewer
        viewer = nil
        decoder.releaseDecoder()
        viewerLock.unlock()
        try owner?.disconnect()
    }

    @objc public func attachGpuPresentView(_ view: LuminaGpuVideoView) {
        decoder.presentTarget.attach(view)
    }

    @objc public func detachGpuPresentView() {
        decoder.presentTarget.detach()
    }

    @objc public func startCursorPump(delegate: LuminaCursorDelegate) throws {
        try requireViewer().startCursorPump(callback: BridgeCursorCallback(delegate: delegate))
    }

    @objc public func startDecodedFramePump(delegate: LuminaFrameDelegate) throws {
        let owner = try requireViewer()
        try owner.startEncodedFramePump(callback: BridgeDecodedPacketCallback(bridge: self, owner: owner, delegate: delegate))
    }

    @objc public func startMetricsPump(delegate: LuminaMetricsDelegate) throws {
        try requireViewer().startMetricsPump(callback: BridgeMetricsCallback(delegate: delegate))
    }

    @objc public func startControlPump(
        clipboardDelegate: LuminaClipboardDelegate,
        fileDelegate: LuminaFileTransferDelegate,
        collabDelegate: LuminaCollabDelegate,
        audioDelegate: LuminaAudioDelegate,
        chatDelegate: LuminaChatDelegate
    ) throws {
        try requireViewer().startControlPump(
            clipboardCallback: BridgeClipboardCallback(delegate: clipboardDelegate),
            fileCallback: BridgeFileCallback(delegate: fileDelegate),
            collabCallback: BridgeCollabCallback(delegate: collabDelegate),
            audioCallback: BridgeAudioCallback(delegate: audioDelegate),
            chatCallback: BridgeChatCallback(delegate: chatDelegate)
        )
    }

    @objc public func setIncomingDirectory(path: String) {
        LuminaFfi.setIncomingDirectory(path: path)
    }

    @objc public func sendInputWithSerialized(_ serialized: String) throws {
        try requireViewer().sendInput(serialized: serialized)
    }

    @objc public func sendTextInputWithText(_ text: String) throws {
        try requireViewer().sendTextInput(text: text)
    }


    @objc public func sendStreamConfigWithMaxWidth(
        _ maxWidth: UInt32,
        maxHeight: UInt32,
        bitrateKbps: UInt32,
        maxFps: UInt32,
        colorSpace: String,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try requireViewer().sendStreamConfig(
                maxWidth: maxWidth,
                maxHeight: maxHeight,
                bitrateKbps: bitrateKbps,
                maxFps: maxFps,
                colorSpace: colorSpace
            )
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func sendClipboardWithText(_ text: String) throws {
        try requireViewer().sendClipboard(text: text)
    }

    @objc public func sendClipboardPayloadWithText(
        _ text: String?,
        mimeType: String?,
        imageData: Data?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try requireViewer().sendClipboardPayload(
                text: text,
                mimeType: mimeType,
                imageData: imageData
            )
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func sendCollabCursor(
        participantId: String,
        name: String,
        x: Float,
        y: Float,
        active: Bool
    ) throws {
        try requireViewer().sendCollabCursor(
            participantId: participantId,
            name: name,
            x: x,
            y: y,
            active: active
        )
    }

    @objc public func startFileTransferWithPath(_ path: String, direction: String) throws -> String {
        try requireViewer().startFileTransfer(path: path, direction: direction, remotePath: nil)
    }

    @objc public func startFileTransferToWithPath(
        _ path: String,
        direction: String,
        remotePath: String?,
        error: NSErrorPointer
    ) -> String? {
        do {
            return try requireViewer().startFileTransfer(
                path: path,
                direction: direction,
                remotePath: remotePath
            )
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func fileTransfersAndReturnError(_ error: NSErrorPointer) -> [NSDictionary]? {
        do { return try requireViewer().fileTransfers().map(fileTransferDictionary) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }

    @objc public func cancelFileTransferWithId(_ transferId: String, error: NSErrorPointer) -> Bool {
        do { try requireViewer().cancelFileTransfer(transferId: transferId); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }

    @objc public func companionRequestWithActionJson(_ actionJson: String, error: NSErrorPointer) -> String? {
        do { return try requireViewer().desktopCompanionRequest(actionJson: actionJson) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }

    @objc public func fetchRemoteDirectoryWithPath(
        _ path: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            let listing = try requireViewer().fetchRemoteDirectory(path: path)
            return remoteDirectoryDictionary(listing)
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func requestRemoteFileDownloadWithPath(
        _ path: String,
        error: NSErrorPointer
    ) -> String? {
        do {
            return try requireViewer().requestRemoteFileDownload(path: path)
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func requestRemoteFolderDownloadWithPath(_ path: String, cacheDirectory: String, error: NSErrorPointer) -> String? {
        do { return try requireViewer().requestRemoteFolderDownload(path: path, cacheDirectory: cacheDirectory) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }

    @objc public func uploadFolderWithPath(_ path: String, destination: String, error: NSErrorPointer) -> String? {
        do { return try requireViewer().uploadFolder(path: path, destination: destination) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }

    @objc public func getDisplayList() throws -> [NSDictionary] {
        try requireViewer().displays().map(displayDictionary)
    }

    @objc public func fetchDisplayList() throws -> [NSDictionary] {
        try requireViewer().fetchDisplays().map(displayDictionary)
    }

    @objc public func selectDisplayWithIndex(_ index: UInt32) throws {
        try requireViewer().selectDisplay(index: index)
    }

    @objc public func selectDisplayConfirmedWithIndex(_ index: UInt32, name: String) throws -> NSNumber {
        NSNumber(value: try requireViewer().selectDisplayConfirmed(index: index, displayName: name))
    }

    @objc public func startRemoteAudioPlayback(sampleRate: UInt32, channels: UInt8) {
        pcmPlayer.start(sampleRate: sampleRate, channels: channels)
    }

    @objc public func playRemoteAudio(samples: Data, sampleRate: UInt32, channels: UInt8) {
        pcmPlayer.play(samples: samples, sampleRate: sampleRate, channels: channels)
    }

    @objc public func stopRemoteAudioPlayback() {
        pcmPlayer.stop()
    }

    @objc public func remoteAudioPlaybackDiagnostics() -> NSDictionary { pcmPlayer.diagnostics() }

    @objc public func startAudioStream() throws {
        try requireViewer().startAudio()
    }

    @objc public func stopAudioStream() throws {
        try requireViewer().stopAudio()
    }

    @objc public func sendAudioWithSamples(_ samples: Data) throws {
        try requireViewer().sendAudio(samples: samples)
    }

    @objc public func startLocalMicCapture(
        sampleRate: UInt32,
        channels: UInt8,
        delegate: LuminaMicCaptureDelegate
    ) {
        micCaptureDelegate = delegate
        micCapture.start(sampleRate: sampleRate, channels: channels) { [weak self] samples in
            self?.micCaptureDelegate?.onMicPcm(samples: samples)
        }
    }

    @objc public func stopLocalMicCapture() {
        micCapture.stop()
        micCaptureDelegate = nil
    }

    @objc public func hostSendAudioWithSamples(_ samples: Data) throws {
        try LuminaFfi.hostSendAudio(samples: samples)
    }

    @objc public func configureHostVideoWithCodec(_ codec: String, maxWidth: UInt32, maxHeight: UInt32, bitrateKbps: UInt32, maxFps: UInt32) throws {
        try LuminaFfi.configureHostVideo(codec: codec, maxWidth: maxWidth, maxHeight: maxHeight, bitrateKbps: bitrateKbps, maxFps: maxFps)
    }

    @objc public func createHostInvitationWithLifetimeSeconds(_ lifetimeSeconds: UInt32, permissions: [String]) throws -> String {
        try LuminaFfi.createHostInvitation(lifetimeSeconds: lifetimeSeconds, permissions: permissions)
    }

    @objc public func hostRelayAuthorizationWithSessionToken(_ sessionToken: String) throws -> String {
        try LuminaFfi.hostRelayAuthorization(sessionToken: sessionToken)
    }

    @objc public func revokeHostInvitation() throws {
        try LuminaFfi.revokeHostInvitation()
    }

    @objc public func startHost(bindAddr: String, certPath: String, fps: UInt32) throws {
        try LuminaFfi.startHost(bindAddr: bindAddr, certPath: certPath, fps: fps)
    }

    @objc public func stopHost() throws {
        try LuminaFfi.stopHost()
    }

    @objc public func hostTakeKeyframeRequest() -> Bool { LuminaFfi.hostTakeKeyframeRequest() }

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


    @objc public func hostStreamConfigDictionary() -> NSDictionary {
        let config = LuminaFfi.hostStreamConfig()
        return [
            "maxWidth": config.maxWidth,
            "maxHeight": config.maxHeight,
            "bitrateKbps": config.bitrateKbps,
            "maxFps": config.maxFps,
        ] as NSDictionary
    }

    @objc public func certFingerprintFromPath(_ certPath: String) throws -> String {
        try LuminaFfi.certFingerprintFromPath(certPath: certPath)
    }

    @objc public func webrtcConnectViewer(
        signalingUrl: String,
        sessionId: String,
        sessionToken: String?,
        certPath: String,
        stunUrl: String?
    ) throws {
        let owner = try requireViewer()
        try owner.webrtcConnectViewer(
            signalingUrl: signalingUrl,
            sessionId: sessionId,
            sessionToken: sessionToken,
            certPath: certPath,
            stunUrl: stunUrl
        )
        viewerLock.lock()
        defer { viewerLock.unlock() }
        if viewer === owner { try decoder.configure(owner: owner) }
    }

    @objc public func webrtcConnectHost(
        signalingUrl: String,
        sessionId: String,
        sessionToken: String?,
        stunUrl: String?
    ) throws {
        try requireViewer().webrtcConnectHost(
            signalingUrl: signalingUrl,
            sessionId: sessionId,
            sessionToken: sessionToken,
            stunUrl: stunUrl
        )
    }

    @objc public func webrtcDisconnectViewer() throws {
        try requireViewer().webrtcDisconnect()
    }

    @objc public func webrtcIsConnected() -> Bool { (try? requireViewer().webrtcIsConnected()) ?? false }

    @objc public func webrtcSendInputWithSerialized(_ serialized: String) throws {
        try requireViewer().sendInput(serialized: serialized)
    }

    @objc public func startWebrtcFramePump(
        frameDelegate: LuminaFrameDelegate,
        metricsDelegate: LuminaMetricsDelegate
    ) throws {
        let owner = try requireViewer()
        try owner.webrtcStartEncodedFramePump(
            callback: BridgeDecodedPacketCallback(bridge: self, owner: owner, delegate: frameDelegate),
            metricsCallback: BridgeMetricsCallback(delegate: metricsDelegate)
        )
    }

    @objc public func startWebrtcControlPump(
        clipboardDelegate: LuminaClipboardDelegate,
        fileDelegate: LuminaFileTransferDelegate,
        collabDelegate: LuminaCollabDelegate,
        audioDelegate: LuminaAudioDelegate,
        chatDelegate: LuminaChatDelegate
    ) throws {
        try requireViewer().webrtcStartControlPump(
            clipboardCallback: BridgeClipboardCallback(delegate: clipboardDelegate),
            fileCallback: BridgeFileCallback(delegate: fileDelegate),
            collabCallback: BridgeCollabCallback(delegate: collabDelegate),
            audioCallback: BridgeAudioCallback(delegate: audioDelegate),
            chatCallback: BridgeChatCallback(delegate: chatDelegate)
        )
    }

    @objc public func setSessionCredential(_ credential: String?) throws {
        try requireViewer().setCredential(credential: credential)
    }

    @objc public func startIosHostWithBindAddr(
        _ bindAddr: String,
        certPath: String,
        fps: UInt32,
        maxWidth: UInt32,
        maxHeight: UInt32,
        bitrateKbps: UInt32,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaIosHost.shared.start(
                bindAddr: bindAddr,
                certPath: certPath,
                fps: fps,
                maxWidth: maxWidth,
                maxHeight: maxHeight,
                bitrateKbps: bitrateKbps
            )
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func stopIosHost() {
        LuminaIosHost.shared.stop()
    }

    @objc public func iosHostIsRunning() -> Bool {
        LuminaIosHost.shared.isRunning
    }

    @objc public func vncSftpOpenWithConfig(
        host: String,
        port: UInt16,
        username: String,
        password: String?,
        privateKeyPath: String?,
        hostKeyFingerprint: String?,
        remoteHost: String?,
        remotePort: UInt32,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let config = LuminaVncSshConfig(
                host: host,
                port: port,
                username: username,
                password: password,
                privateKeyPath: privateKeyPath,
                hostKeyFingerprint: hostKeyFingerprint,
                remoteHost: remoteHost,
                remotePort: remotePort > 0 ? UInt16(remotePort) : nil
            )
            try withVnc({ try $0.sftpOpen(config: config) }, legacy: { try LuminaFfi.vncSftpOpen(config: config) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSftpClose() {
        LuminaFfi.vncSftpClose()
    }

    @objc public func vncSftpIsOpen() -> Bool {
        withVnc({ $0.sftpIsOpen() }, legacy: { LuminaFfi.vncSftpIsOpen() })
    }

    @objc public func vncSftpListWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try withVnc({ try $0.sftpList(path: path) }, legacy: { try LuminaFfi.vncSftpList(path: path) })
            return [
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
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncReceiveFileWithRemotePath(
        _ remotePath: String,
        fileName: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            guard let ownedVnc else { throw LuminaFfiError.NotInitialized }
            return downloadReceipt(try ownedVnc.sftpReceive(remotePath: remotePath, fileName: fileName, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc({ try $0.sftpDownload(remotePath: remotePath, localPath: localPath) }, legacy: { try LuminaFfi.vncSftpDownload(remotePath: remotePath, localPath: localPath) }))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpUploadWithLocalPath(
        _ localPath: String,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc({ try $0.sftpUpload(localPath: localPath, remotePath: remotePath) }, legacy: { try LuminaFfi.vncSftpUpload(localPath: localPath, remotePath: remotePath) }))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func mdnsDiscoverHostsWithTimeoutMs(
        _ timeoutMs: UInt64,
        error: NSErrorPointer
    ) -> [NSDictionary]? {
        do {
            return try LuminaFfi.mdnsDiscoverHosts(timeoutMs: timeoutMs).map { host in
                [
                    "id": host.id,
                    "name": host.name,
                    "address": host.address,
                    "port": host.port,
                    "platform": host.platform,
                ] as NSDictionary
            }
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncDiscoverHostsWithTimeoutMs(
        _ timeoutMs: UInt64,
        error: NSErrorPointer
    ) -> [NSDictionary]? {
        do {
            return try LuminaFfi.vncDiscoverHosts(timeoutMs: timeoutMs).map { host in
                [
                    "id": host.id,
                    "name": host.name,
                    "address": host.address,
                    "port": host.port,
                    "platform": host.platform,
                ] as NSDictionary
            }
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func mdnsAdvertiseWithHostId(
        _ hostId: String,
        name: String,
        port: UInt16,
        platform: String,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.mdnsAdvertise(hostId: hostId, name: name, port: port, platform: platform)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func mdnsStopAdvertisingAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.mdnsStopAdvertising()
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncConnectWithEndpoint(
        _ endpoint: String,
        password: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.vncConnect(endpoint: endpoint, password: password)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncConnectWithConfig(
        endpoint: String,
        password: String?,
        username: String?,
        authMode: String,
        sshHost: String?,
        sshPort: UInt32,
        sshUsername: String?,
        sshPassword: String?,
        sshPrivateKeyPath: String?,
        sshHostKeyFingerprint: String?,
        sshRemoteHost: String?,
        sshRemotePort: UInt32,
        useTls: Bool,
        pinnedFingerprint: String?,
        owned: Bool,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let ssh: LuminaVncSshConfig? = {
                guard let sshHost, let sshUsername else { return nil }
                return LuminaVncSshConfig(
                    host: sshHost,
                    port: UInt16(sshPort > 0 ? sshPort : 22),
                    username: sshUsername,
                    password: sshPassword,
                    privateKeyPath: sshPrivateKeyPath,
                    hostKeyFingerprint: sshHostKeyFingerprint,
                    remoteHost: sshRemoteHost,
                    remotePort: sshRemotePort > 0 ? UInt16(sshRemotePort) : nil
                )
            }()
            let config = LuminaVncConnectConfig(
                endpoint: endpoint,
                password: password,
                username: username,
                authMode: authMode,
                ssh: ssh,
                useTls: useTls,
                pinnedFingerprint: pinnedFingerprint
            )
            if owned {
                ownedVnc = try NativeVncSession.open(config: config)
            } else {
                try LuminaFfi.vncConnectConfig(config: config)
            }
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncListDisplaysAndReturnError(_ error: NSErrorPointer) -> [NSDictionary]? {
        do {
            return try withVnc({ try $0.desktop().displays }, legacy: { try LuminaFfi.vncListDisplays() }).map { display in
                [
                    "index": display.index,
                    "width": display.width,
                    "height": display.height,
                    "name": display.name,
                    "primary": display.primary,
                ] as NSDictionary
            }
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSelectDisplayWithIndex(_ index: UInt32, error: NSErrorPointer) -> Bool {
        do {
            try withVnc({ try $0.selectDisplay(index: index) }, legacy: { try LuminaFfi.vncSelectDisplay(index: index) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSessionTokenAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpSessionToken().generation)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpDisconnectForSessionWithGeneration(_ generation: UInt64, error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpDisconnectForSession(token: LuminaRdpSessionToken(generation: generation))
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSessionTokenAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.vncSessionToken().generation)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncDisconnectForSessionWithGeneration(_ generation: UInt64, error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.vncDisconnectForSession(token: LuminaVncSessionToken(generation: generation))
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncDisconnect() {
        if let ownedVnc {
            ownedVnc.disconnect()
        } else {
            LuminaFfi.vncDisconnect()
        }
    }

    @objc public func vncWidthAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc({ try $0.desktop().width }, legacy: { try LuminaFfi.vncWidth() }))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncHeightAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc({ try $0.desktop().height }, legacy: { try LuminaFfi.vncHeight() }))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncDesktopNameAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try withVnc({ try $0.desktop().name }, legacy: { try LuminaFfi.vncDesktopName() })
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncRequestFrameAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.vncRequestFrame()
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSendPointerWithX(
        _ x: UInt16,
        y: UInt16,
        buttonMask: UInt8,
        viewportRevision: UInt64,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try withVnc({ try $0.sendPointer(x: x, y: y, buttons: buttonMask, viewportRevision: viewportRevision) }, legacy: { try LuminaFfi.vncSendPointer(x: x, y: y, buttonMask: buttonMask) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSendKeyWithKeySym(
        _ keySym: UInt32,
        pressed: Bool,
        viewportRevision: UInt64,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try withVnc({ try $0.sendKey(symbol: keySym, pressed: pressed, viewportRevision: viewportRevision) }, legacy: { try LuminaFfi.vncSendKey(keySym: keySym, pressed: pressed) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSendClipboardWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try withVnc({ try $0.sendClipboard(text: text) }, legacy: { try LuminaFfi.vncSendClipboard(text: text) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncPollWithClipboardDelegate(
        clipboardDelegate: LuminaVncClipboardDelegate,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            let callback = BridgeVncClipboardCallback(delegate: clipboardDelegate)
            let picture: LuminaVideoFrame
            let viewportRevision: UInt64
            if let ownedVnc {
                guard let frame = try ownedVnc.poll(clipboardCallback: callback) else { return nil }
                picture = frame.picture
                viewportRevision = frame.viewportRevision
            } else {
                guard let frame = try LuminaFfi.vncPoll(clipboardCallback: callback) else { return nil }
                picture = frame
                viewportRevision = 0
            }
            return [
                "width": picture.width,
                "height": picture.height,
                "timestampUs": picture.timestampUs,
                "data": picture.data,
                "stride": picture.stride,
                "viewportRevision": viewportRevision,
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncCursorRgbaAndReturnError(
        _ error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            guard let cursor = try withVnc({ try $0.cursorChange() }, legacy: { try LuminaFfi.vncTakeCursorChange() }) else {
                return nil
            }
            return [
                "width": cursor.width,
                "height": cursor.height,
                "hotspotX": cursor.hotspotX,
                "hotspotY": cursor.hotspotY,
                "rgba": cursor.rgba,
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpUploadBytesWithData(
        _ data: Data,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc({ try $0.sftpUploadBytes(data: data, remotePath: remotePath) }, legacy: { try LuminaFfi.vncSftpUploadBytes(data: data, remotePath: remotePath) }))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpReadBytesWithRemotePath(
        _ remotePath: String,
        maxBytes: UInt64,
        error: NSErrorPointer
    ) -> Data? {
        do {
            return try withVnc({ try $0.sftpReadBytes(remotePath: remotePath, maxBytes: maxBytes) }, legacy: { try LuminaFfi.vncSftpReadBytes(remotePath: remotePath, maxBytes: maxBytes) })
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSshExecWithCommand(
        _ command: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            let result = try withVnc({ try $0.sshExec(command: command) }, legacy: { try LuminaFfi.vncSshExec(command: command) })
            return [
                "exitCode": result.exitCode,
                "output": result.output,
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpConnectWithConfig(
        host: String,
        port: UInt16,
        username: String,
        password: String,
        domain: String?,
        width: UInt16,
        height: UInt16,
        pinnedFingerprint: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let config = LuminaRdpConnectConfig(
                host: host,
                port: port,
                username: username,
                password: password,
                domain: domain,
                width: width,
                height: height,
                pinnedFingerprint: pinnedFingerprint
            )
            try LuminaFfi.rdpConnectConfig(config: config)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpDisconnect() {
        LuminaFfi.rdpDisconnect()
    }

    @objc public func rdpWidthAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpWidth())
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpHeightAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpHeight())
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpDesktopNameAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try LuminaFfi.rdpDesktopName()
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpRequestFrameAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpRequestFrame()
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpPollAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do {
            guard let frame = try LuminaFfi.rdpPoll() else {
                return nil
            }
            return [
                "width": frame.width,
                "height": frame.height,
                "timestampUs": frame.timestampUs,
                "data": frame.data,
                "stride": frame.stride,
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSendPointerWithX(
        _ x: UInt16,
        y: UInt16,
        buttonMask: UInt8,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.rdpSendPointer(x: x, y: y, buttonMask: buttonMask)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSendTextWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpSendText(text: text)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSendKeyWithKeyCode(
        _ keyCode: UInt32,
        pressed: Bool,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.rdpSendKey(keyCode: keyCode, pressed: pressed)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpListDisplaysAndReturnError(_ error: NSErrorPointer) -> [NSDictionary]? {
        do {
            return try LuminaFfi.rdpListDisplays().map { display in
                [
                    "index": display.index,
                    "width": display.width,
                    "height": display.height,
                    "name": display.name,
                    "primary": display.primary,
                ] as NSDictionary
            }
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSelectDisplayWithIndex(_ index: UInt32, error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpSelectDisplay(index: index)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSendClipboardTextWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpSendClipboardText(text: text)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSendClipboardImageWithData(
        _ data: Data,
        mimeType: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.rdpSendClipboardImage(data: data, mimeType: mimeType)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpRequestRemoteClipboardAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try LuminaFfi.rdpRequestRemoteClipboard()
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpPollClipboardTextAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try LuminaFfi.rdpPollClipboardText()
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpPollClipboardImageAndReturnError(_ error: NSErrorPointer) -> Data? {
        do {
            guard let bytes = try LuminaFfi.rdpPollClipboardImage() else { return nil }
            return Data(bytes)
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpPollAudioPcmAndReturnError(_ error: NSErrorPointer) -> NSArray? {
        do {
            return try LuminaFfi.rdpPollAudioPcm() as NSArray
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSendWheelWithX(
        _ x: UInt16,
        y: UInt16,
        deltaX: Int32,
        deltaY: Int32,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try LuminaFfi.rdpSendWheel(x: x, y: y, deltaX: deltaX, deltaY: deltaY)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpShareListDirectoryWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try LuminaFfi.rdpShareListDirectory(path: path)
            return [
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
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareReadBytesWithRemotePath(
        _ remotePath: String,
        maxBytes: UInt64,
        error: NSErrorPointer
    ) -> Data? {
        do {
            return Data(try LuminaFfi.rdpShareReadBytes(remotePath: remotePath, maxBytes: maxBytes))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareWriteBytesWithData(
        _ data: Data,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpShareWriteBytes(data: data, remotePath: remotePath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareUploadLocalWithLocalPath(
        _ localPath: String,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpShareUploadLocal(localPath: localPath, remotePath: remotePath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpReceiveFileWithGeneration(
        _ generation: UInt64,
        path: String,
        fileName: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            return downloadReceipt(try LuminaFfi.rdpReceiveFile(generation: generation, path: path, fileName: fileName, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    private func downloadReceipt(_ receipt: LuminaDownloadReceipt) -> NSDictionary {
        var result: [String: Any] = ["bytes": receipt.bytes]
        if let token = receipt.completionToken { result["completionToken"] = token }
        return result as NSDictionary
    }

    @objc public func rdpShareDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpShareDownload(remotePath: remotePath, localPath: localPath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpOpenWithConfig(
        host: String,
        port: UInt32,
        username: String,
        password: String?,
        privateKeyPath: String?,
        hostKeyFingerprint: String?,
        remoteHost: String?,
        remotePort: UInt32,
        generation: UInt64,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let config = LuminaVncSshConfig(
                host: host,
                port: UInt16(port),
                username: username,
                password: password,
                privateKeyPath: privateKeyPath,
                hostKeyFingerprint: hostKeyFingerprint,
                remoteHost: remoteHost,
                remotePort: remotePort > 0 ? UInt16(remotePort) : nil
            )
            try LuminaFfi.rdpSftpOpenOwned(generation: generation, config: config)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSftpClose() {
        LuminaFfi.rdpSftpClose()
    }

    @objc public func rdpSftpIsOpenOwned(_ generation: UInt64) -> Bool {
        LuminaFfi.rdpSftpIsOpenOwned(generation: generation)
    }

    @objc public func rdpSftpListWithPath(_ path: String, generation: UInt64, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try LuminaFfi.rdpSftpListOwned(generation: generation, path: path)
            return [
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
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        generation: UInt64,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpSftpDownloadOwned(generation: generation, remotePath: remotePath, localPath: localPath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpUploadWithLocalPath(
        _ localPath: String,
        remotePath: String,
        generation: UInt64,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpSftpUploadOwned(generation: generation, localPath: localPath, remotePath: remotePath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSendClipboardImageWithData(
        _ data: Data,
        mimeType: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try withVnc({ try $0.sendClipboardImage(data: data, mime: mimeType) }, legacy: { try LuminaFfi.vncSendClipboardImage(data: data, mimeType: mimeType) })
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func sendWhiteboardWithPathsJson(_ pathsJson: String, error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().sendWhiteboard(pathsJson: pathsJson)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func sendChatWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().sendChat(text: text)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func captureScreenshotAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do {
            let frame = try requireViewer().captureScreenshot()
            return [
                "width": frame.width,
                "height": frame.height,
                "timestampUs": frame.timestampUs,
                "data": frame.data,
                "stride": frame.stride,
            ] as NSDictionary
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func secretSealKey(_ key: Data, plaintext: Data, error: NSErrorPointer) -> Data? {
        do {
            return try LuminaFfi.secretSeal(key: key, plaintext: plaintext)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func secretOpenKey(_ key: Data, ciphertext: Data, error: NSErrorPointer) -> Data? {
        do {
            return try LuminaFfi.secretOpen(key: key, ciphertext: ciphertext)
        } catch LuminaFfiError.Crypto {
            error?.pointee = NSError(domain: "Crypto", code: 1,
                                     userInfo: [NSLocalizedDescriptionKey: "Credential authentication failed"])
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func requestSwitchSidesAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().requestSwitchSides()
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func sendSessionTransferWithTransferId(
        _ transferId: String,
        fromDevice: String,
        toDevice: String,
        message: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try requireViewer().sendSessionTransfer(
                transferId: transferId,
                fromDevice: fromDevice,
                toDevice: toDevice,
                message: message
            )
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func startVpnTunnelWithConfigJson(_ configJson: String, error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().startVpnTunnel(configJson: configJson)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func stopVpnTunnelAndReturnError(_ error: NSErrorPointer) -> Bool {
        do { try requireViewer().stopVpnTunnel(); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }

    @objc public func setReverseScrollWithEnabled(_ enabled: Bool, error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().setReverseScroll(enabled: enabled)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func tcpTunnelOpenWithLocalPort(_ localPort: UInt16, error: NSErrorPointer) -> String? {
        do {
            return try requireViewer().tcpTunnelOpen(localPort: localPort)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func tcpTunnelCloseWithTunnelId(_ tunnelId: String, error: NSErrorPointer) -> Bool {
        do { try requireViewer().tcpTunnelClose(tunnelId: tunnelId); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }

    @objc public func tcpTunnelListAndReturnError(_ error: NSErrorPointer) -> [String] {
        do { return try requireViewer().tcpTunnelList() }
        catch let failure { error?.pointee = failure as NSError; return [] }
    }

    @objc public func sendPowerActionWithAction(_ action: String, error: NSErrorPointer) -> Bool {
        do {
            try requireViewer().sendPowerAction(action: action)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    fileprivate func emitDecodedFrame(_ packet: LuminaEncodedPacket, owner: NativeViewerSession, delegate: LuminaFrameDelegate) {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        guard viewer === owner else { return }
        guard let decoded = decoder.decode(
            payload: packet.payload,
            width: packet.width,
            height: packet.height,
            timestampUs: packet.timestampUs,
            keyframe: packet.keyframe
        ) else { return }
        delegate.onFrame(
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

    private func remoteDirectoryDictionary(_ listing: LuminaRemoteDirListing) -> NSDictionary {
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
            value["folderTransfer"] = ["version": NSNumber(value: capability.version), "download": capability.download, "upload": capability.upload] as NSDictionary
        }
        return value as NSDictionary
    }
}

private final class BridgeFrameCallback: FrameCallback {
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

private final class BridgeDecodedPacketCallback: EncodedPacketCallback {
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

    func onClipboardImage(mimeType: String, data: Data) {
        delegate.onClipboardImage(mimeType: mimeType, data: data)
    }
}

private final class BridgeFileCallback: FileTransferCallback {
    private let delegate: LuminaFileTransferDelegate

    init(delegate: LuminaFileTransferDelegate) {
        self.delegate = delegate
    }

    func onTransfersChanged(transfers: [LuminaFileTransfer]) {
        delegate.onTransfersChanged(transfers: transfers.map(fileTransferDictionary))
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

private final class BridgeVncClipboardCallback: LuminaVncClipboardCallback {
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

private final class BridgeChatCallback: ChatCallback {
    private let delegate: LuminaChatDelegate

    init(delegate: LuminaChatDelegate) {
        self.delegate = delegate
    }

    func onChat(text: String, fromHost: Bool, timestampUs: UInt64) {
        delegate.onChat(text: text, fromHost: fromHost, timestampUs: timestampUs)
    }
}

private final class BridgeCursorCallback: CursorCallback {
    private let delegate: LuminaCursorDelegate
    init(delegate: LuminaCursorDelegate) { self.delegate = delegate }
    func onRemoteCursor(cursor: LuminaRemoteCursor) {
        delegate.onRemoteCursor(displayIndex: cursor.displayIndex, visible: cursor.visible, x: cursor.x, y: cursor.y,
            width: cursor.width, height: cursor.height, hotspotX: cursor.hotspotX, hotspotY: cursor.hotspotY, rgba: cursor.rgba, reset: cursor.reset)
    }
}

private func fileTransferDictionary(_ transfer: LuminaFileTransfer) -> NSDictionary {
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
        "canCancel": transfer.canCancel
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

/// Objective-C bridge keeps the opaque received descriptor out of Kotlin file-path APIs.
@objc public final class LuminaReceivedFileReader: NSObject {
    private let reader: ReceivedFile
    fileprivate init(_ reader: ReceivedFile) { self.reader = reader; super.init() }
    @objc public func name() -> String { reader.name() }
    @objc public func size() -> NSNumber { NSNumber(value: reader.size()) }
    @objc public func readChunkWithMaxBytes(_ maxBytes: UInt32, error: NSErrorPointer) -> NSData? {
        do { return Data(try reader.readChunk(maxBytes: maxBytes)) as NSData }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }
    @objc public func validateAndReturnError(_ error: NSErrorPointer) -> Bool {
        do { try reader.validate(); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }
    @objc public func close() { reader.releaseReader() }
}

/// Local received data has no viewer or transport dependency.
@objc public final class LuminaLocalReceivedFiles: NSObject {
    @objc public static func openWithToken(_ token: String, error: NSErrorPointer) -> LuminaReceivedFileReader? {
        do { return LuminaReceivedFileReader(try openLocalReceivedFile(completionToken: token)) }
        catch let failure { error?.pointee = luminaLocalReceivedFileNSError(failure); return nil }
    }
    @objc public static func forgetWithToken(_ token: String, error: NSErrorPointer) -> Bool {
        do { try forgetLocalReceivedFile(completionToken: token); return true }
        catch let failure { error?.pointee = luminaLocalReceivedFileNSError(failure); return false }
    }
}

@objc public final class LuminaLocalReceivedFolders: NSObject {
    @objc public static func openWithToken(_ token: String, error: NSErrorPointer) -> LuminaReceivedFolderReader? {
        do { return LuminaReceivedFolderReader(try openLocalReceivedFolder(completionToken: token)) }
        catch let failure { error?.pointee = folderReceiptError(failure); return nil }
    }
    @objc public static func forgetWithToken(_ token: String, error: NSErrorPointer) -> Bool {
        do { try forgetLocalReceivedFolder(completionToken: token); return true }
        catch let failure { error?.pointee = folderReceiptError(failure, accessRevoked: true); return false }
    }
}

private func folderReceiptError(_ failure: Error, accessRevoked: Bool = false) -> NSError {
    if let native = failure as? LuminaFfiError, case .FileTransfer = native {
        return NSError(domain: "LuminaReceivedFolderAbsent", code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Received folder is no longer available."])
    }
    // Only forget's non-absence failure follows actual table removal/revocation.
    // Open validation failures remain failures without claiming absent access or cleanup.
    if accessRevoked {
        return NSError(domain: "LuminaReceivedFolderCleanup", code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Folder cleanup could not be confirmed."])
    }
    return failure as NSError
}

@objc public final class LuminaReceivedFolderReader: NSObject {
    private let reader: ReceivedFolder
    fileprivate init(_ reader: ReceivedFolder) { self.reader = reader }
    @objc public func name() -> String { reader.name() }
    @objc public func size() -> NSNumber { NSNumber(value: reader.totalBytes()) }
    @objc public func validateAndReturnError(_ error: NSErrorPointer) -> Bool {
        do { try reader.validate(); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }
    @objc public func saveToWithParentPath(_ parentPath: String, folderName: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let saved = try reader.saveTo(parentPath: parentPath, folderName: folderName)
            return ["savedPath": saved.savedPath, "confirmation": saved.confirmation == .confirmed ? "Confirmed" : "PublishedUnconfirmed"] as NSDictionary
        } catch let failure { error?.pointee = failure as NSError; return nil }
    }
    @objc public func close() { reader.releaseReader() }
}

/// The delegate receives display metadata and app-owned finishing status only.
@objc public protocol LuminaReceivedCatalogDelegate {
    func onReceivedFiles(snapshot: NSDictionary)
}

private func receivedCatalogDictionary(_ snapshot: LuminaReceivedCatalogSnapshot) -> NSDictionary {
    [
        "revision": NSNumber(value: snapshot.revision),
        "pendingCount": NSNumber(value: snapshot.pendingCount),
        "retryableCount": NSNumber(value: snapshot.retryableCount),
        "files": snapshot.files.map { row in
            ["completionToken": row.completionToken, "catalogId": row.catalogId, "name": row.name, "size": NSNumber(value: row.size)] as NSDictionary
        },
    ] as NSDictionary
}

private final class BridgeReceivedCatalogCallback: ReceivedCatalogCallback {
    private let delegate: LuminaReceivedCatalogDelegate
    init(_ delegate: LuminaReceivedCatalogDelegate) { self.delegate = delegate }
    func onReceivedFiles(snapshot: LuminaReceivedCatalogSnapshot) { delegate.onReceivedFiles(snapshot: receivedCatalogDictionary(snapshot)) }
}

/// No viewer, video decoder or remote connection is constructed by local recovery.
@objc public final class LuminaLocalReceivedCatalog: NSObject {
    @objc public static func runtimeIdentity() -> String { LuminaFfi.runtimeIdentity() }
    @objc public static func openWithCatalogRoot(_ catalogRoot: String, incomingRoot: String, deviceKey: NSData, error: NSErrorPointer) -> LuminaReceivedCatalogOwner? {
        var key = deviceKey as Data
        defer { key.resetBytes(in: 0..<key.count) }
        do {
            let owner = try openLocalReceivedCatalog(catalogRoot: catalogRoot, incomingRoot: incomingRoot, deviceKey: key)
            do { try activateLocalReceivedCatalog(owner: owner); return LuminaReceivedCatalogOwner(owner) }
            catch { try? owner.shutdown(); throw error }
        } catch let failure { error?.pointee = failure as NSError; return nil }
    }
}

@objc public final class LuminaReceivedCatalogOwner: NSObject {
    private let memory = NSLock()
    // Native IO lifetime serialization only; no authority, task or native publication lock.
    private let shutdownLock = NSLock()
    private var owner: LocalReceivedCatalog?
    fileprivate init(_ owner: LocalReceivedCatalog) { self.owner = owner; super.init() }
    private func current() throws -> LocalReceivedCatalog {
        memory.lock(); defer { memory.unlock() }
        guard let owned = owner else { throw NSError(domain: "LuminaReceivedCatalogClosed", code: 1, userInfo: [NSLocalizedDescriptionKey: "Received files are closed."]) }
        return owned
    }
    @objc public func setDelegateWithDelegate(_ delegate: LuminaReceivedCatalogDelegate, error: NSErrorPointer) -> Bool {
        do { try current().setCallback(callback: BridgeReceivedCatalogCallback(delegate)); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }
    @objc public func snapshotAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do { return receivedCatalogDictionary(try current().snapshot()) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }
    @objc public func retryPendingAndReturnError(_ error: NSErrorPointer) -> Bool {
        do { try current().retryPending(); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }
    @objc public func shutdownAndReturnError(_ error: NSErrorPointer) -> Bool {
        shutdownLock.lock(); defer { shutdownLock.unlock() }
        memory.lock(); let owned = owner; owner = nil; memory.unlock()
        guard let owned else { return true }
        do { try owned.shutdown(); return true }
        catch let failure { error?.pointee = failure as NSError; return false }
    }
}

/// "Ask to connect": puts the question on a computer's screen, then waits for the answer.
@objc public final class LuminaComputerAccess: NSObject {
    private let request: ComputerAccessRequest
    /// Six digits ("123 456") to compare with the computer's screen; empty when the
    /// computer refused before asking anyone. The certificate pin arrives with the answer.
    @objc public let securityCode: String

    private init(_ request: ComputerAccessRequest) {
        self.request = request
        self.securityCode = request.securityCode()
        super.init()
    }

    /// Blocks while connecting (a few seconds at most). Call off the main thread.
    @objc public static func askWithAddress(_ address: String, deviceName: String, error: NSErrorPointer) -> LuminaComputerAccess? {
        do { return LuminaComputerAccess(try ComputerAccessRequest.ask(address: address, deviceName: deviceName)) }
        catch let failure { error?.pointee = computerAccessError(failure); return nil }
    }

    /// Blocks until the person answers (about a minute at most). Call off the main thread.
    @objc public func waitAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do {
            let answer = try request.wait()
            let fields: [String: Any] = [
                "granted": answer.granted,
                "message": answer.message ?? "",
                "hostName": answer.hostName,
                "address": answer.address,
                "fingerprintHex": answer.fingerprintHex,
                "credential": answer.credential ?? "",
                "deviceId": answer.deviceId ?? "",
                "scopes": answer.scopes,
            ]
            return fields as NSDictionary
        } catch let failure {
            error?.pointee = computerAccessError(failure)
            return nil
        }
    }

    /// Withdraws the question; the computer's prompt goes away.
    @objc public func cancel() { request.cancel() }
}

private func computerAccessError(_ failure: Error) -> NSError {
    var message = "Couldn't reach that computer. Check that it's on and sharing."
    if let failure = failure as? LuminaFfiError {
        switch failure {
        case .Timeout(let text), .InvalidInput(let text): message = text
        default: break
        }
    }
    return NSError(domain: "LuminaComputerAccess", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
}


private func protocolConfigurationError(_ failure: LuminaFfiError) -> NSError {
    if case .InvalidInput(let message) = failure {
        return NSError(domain: "InvalidInput", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
    }
    return failure as NSError
}


@objc public class LuminaRdpAttempt: NSObject {
    private let attempt = RdpConnectAttempt()

    @objc public func cancel() {
        attempt.cancel()
    }

    @objc public func connect(
        host: String, port: UInt16, username: String, password: String,
        domain: String?, width: UInt16, height: UInt16, pinnedFingerprint: String?,
        error: NSErrorPointer
    ) -> NSNumber? {
        let config = LuminaRdpConnectConfig(host: host, port: port, username: username, password: password,
            domain: domain, width: width, height: height, pinnedFingerprint: pinnedFingerprint)
        do {
            return NSNumber(value: try attempt.connect(config: config))
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}
