import Foundation

extension LuminaFfiBridge {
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
            try withVnc(
                { try $0.sendPointer(x: x, y: y, buttons: buttonMask, viewportRevision: viewportRevision) },
                legacy: { try LuminaFfi.vncSendPointer(x: x, y: y, buttonMask: buttonMask) }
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

    @objc public func vncSendKeyWithKeySym(
        _ keySym: UInt32,
        pressed: Bool,
        viewportRevision: UInt64,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try withVnc(
                { try $0.sendKey(symbol: keySym, pressed: pressed, viewportRevision: viewportRevision) },
                legacy: { try LuminaFfi.vncSendKey(keySym: keySym, pressed: pressed) }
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

    @objc public func vncSendClipboardImageWithData(
        _ data: Data,
        mimeType: String?,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try withVnc(
                { try $0.sendClipboardImage(data: data, mime: mimeType) },
                legacy: { try LuminaFfi.vncSendClipboardImage(data: data, mimeType: mimeType) }
            )
            return true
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

    @objc public func vncCursorRgbaAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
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
}
