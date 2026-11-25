import Foundation

extension LuminaFfiBridge {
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
