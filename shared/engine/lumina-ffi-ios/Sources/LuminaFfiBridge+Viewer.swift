import Foundation

extension LuminaFfiBridge {
    @objc public func startCursorPump(delegate: LuminaCursorDelegate) throws {
        try requireViewer().startCursorPump(callback: BridgeCursorCallback(delegate: delegate))
    }

    @objc public func startDecodedFramePump(delegate: LuminaFrameDelegate) throws {
        let owner = try requireViewer()
        try decoder.ensureConfigured(owner: owner)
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

    func emitDecodedFrame(_ packet: LuminaEncodedPacket, owner: NativeViewerSession, delegate: LuminaFrameDelegate) {
        // Never hold viewerLock across VideoToolbox decode or foreign Kotlin callbacks;
        // doing so blocks concurrent viewer operations and risks lock inversion with lifecycleLock.
        guard isCurrentViewer(owner) else { return }
        let decoded: LuminaDecodedFrame?
        do {
            decoded = try decoder.decodeForOwner(
                owner,
                payload: packet.payload,
                width: packet.width,
                height: packet.height,
                timestampUs: packet.timestampUs,
                keyframe: packet.keyframe
            )
        } catch {
            if isCurrentViewer(owner) {
                try? owner.requestVideoRecovery()
            }
            return
        }
        guard let decoded, isCurrentViewer(owner) else { return }
        let stride = decoded.rgba.isEmpty ? 0 : decoded.width * 4
        delegate.onFrame(
            width: decoded.width,
            height: decoded.height,
            timestampUs: decoded.timestampUs,
            rgba: decoded.rgba,
            stride: stride
        )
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

    @objc public func webrtcConnectViewer(
        signalingUrl: String,
        sessionId: String,
        sessionToken: String?,
        certPath: String,
        stunUrl: String?
    ) throws {
        let owner = try requireViewer()
        try connectNativeViewer {
            try owner.webrtcConnectViewer(
                signalingUrl: signalingUrl,
                sessionId: sessionId,
                sessionToken: sessionToken,
                certPath: certPath,
                stunUrl: stunUrl
            )
        }
        guard isCurrentViewer(owner) else { return }
        do {
            try decoder.configure(owner: owner)
        } catch {
            retireViewerIfCurrent(owner)
            try? owner.webrtcDisconnect()
            try? owner.disconnect()
            throw error
        }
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
        try decoder.ensureConfigured(owner: owner)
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
}
