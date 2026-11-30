import Foundation

extension LuminaFfiBridge {
    @objc public func rdpDisconnect() {
        ownedRdp?.disconnect()
        ownedRdp = nil
    }

    @objc public func rdpWidthAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().desktop().width)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpHeightAndReturnError(_ error: NSErrorPointer) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().desktop().height)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpDesktopNameAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try requireRdp().desktop().name
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpRequestFrameAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try requireRdp().requestFrame()
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpPollAndReturnError(_ error: NSErrorPointer) -> NSDictionary? {
        do {
            guard let frame = try requireRdp().poll() else { return nil }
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

    @objc public func rdpSendPointerWithX(
        _ x: UInt16,
        y: UInt16,
        buttonMask: UInt8,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try requireRdp().sendPointer(x: x, y: y, buttonMask: buttonMask)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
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
            try requireRdp().sendWheel(x: x, y: y, deltaX: deltaX, deltaY: deltaY)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpSendTextWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try requireRdp().sendText(text: text)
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
            try requireRdp().sendKey(keyCode: keyCode, pressed: pressed)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpListDisplaysAndReturnError(_ error: NSErrorPointer) -> [NSDictionary]? {
        do {
            return try requireRdp().desktop().displays.map { display in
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

    @objc public func rdpSendClipboardTextWithText(_ text: String, error: NSErrorPointer) -> Bool {
        do {
            try requireRdp().sendClipboardText(text: text)
            return true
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
            try requireRdp().sendClipboardImage(data: data, mimeType: mimeType)
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpRequestRemoteClipboardAndReturnError(_ error: NSErrorPointer) -> Bool {
        do {
            try requireRdp().requestRemoteClipboard()
            return true
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func rdpPollClipboardTextAndReturnError(_ error: NSErrorPointer) -> String? {
        do {
            return try requireRdp().pollClipboardText()
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpPollClipboardImageAndReturnError(_ error: NSErrorPointer) -> Data? {
        do {
            guard let bytes = try requireRdp().pollClipboardImage() else { return nil }
            return Data(bytes)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}

@objc public class LuminaRdpAttempt: NSObject {
    private let attempt = RdpConnectAttempt()

    @objc public func cancel() {
        attempt.cancel()
    }

    @objc public func connect(
        host: String,
        port: UInt16,
        username: String,
        password: String,
        domain: String?,
        width: UInt16,
        height: UInt16,
        pinnedFingerprint: String?,
        into bridge: LuminaFfiBridge,
        error: NSErrorPointer
    ) -> Bool {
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
            bridge.ownedRdp = try attempt.connect(config: config)
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }
}
