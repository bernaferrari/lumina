import Foundation

extension LuminaFfiBridge {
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
            ownedVnc = try NativeVncSession.open(
                config: LuminaVncConnectConfig(
                    endpoint: endpoint,
                    password: password,
                    username: username,
                    authMode: authMode,
                    ssh: ssh,
                    useTls: useTls,
                    pinnedFingerprint: pinnedFingerprint
                )
            )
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
            return try requireVnc().desktop().displays.map { display in
                [
                    "index": display.index,
                    "width": display.width,
                    "height": display.height,
                    "name": display.name,
                    "primary": display.primary,
                ] as NSDictionary
            }
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSelectDisplayWithIndex(_ index: UInt32, error: NSErrorPointer) -> Bool {
        do {
            try requireVnc().selectDisplay(index: index)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncDisconnect() {
        ownedVnc?.disconnect()
        ownedVnc = nil
    }

    @objc public func vncWidthAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try requireVnc().desktop().width)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncHeightAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try requireVnc().desktop().height)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncDesktopNameAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try requireVnc().desktop().name
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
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
            try requireVnc().sendPointer(x: x, y: y, buttons: buttonMask, viewportRevision: viewportRevision)
            return true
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
            try requireVnc().sendKey(symbol: keySym, pressed: pressed, viewportRevision: viewportRevision)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSendClipboardWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try requireVnc().sendClipboard(text: text)
            return true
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
            try requireVnc().sendClipboardImage(data: data, mime: mimeType)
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
            guard let frame = try requireVnc().poll(clipboardCallback: BridgeVncClipboardCallback(delegate: clipboardDelegate)) else {
                return nil
            }
            let picture = frame.picture
            return [
                "width": picture.width,
                "height": picture.height,
                "timestampUs": picture.timestampUs,
                "data": picture.data,
                "stride": picture.stride,
                "viewportRevision": frame.viewportRevision,
            ] as NSDictionary
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncCursorRgbaAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do {
            guard let cursor = try requireVnc().cursorChange() else { return nil }
            return [
                "width": cursor.width,
                "height": cursor.height,
                "hotspotX": cursor.hotspotX,
                "hotspotY": cursor.hotspotY,
                "rgba": cursor.rgba,
            ] as NSDictionary
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}
