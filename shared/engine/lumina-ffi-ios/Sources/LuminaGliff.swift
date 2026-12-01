import Foundation

@objc public final class LuminaGliffConnection: NSObject {
    private let session: NativeGliffSession

    @objc(probeHost:port:error:)
    public static func probe(host: String, port: UInt16) throws -> NSDictionary {
        let key = try gliffProbe(host: host, port: port)
        return ["algorithm": key.algorithm, "fingerprint": key.fingerprint]
    }

    @objc(openHost:port:username:password:algorithm:fingerprint:width:height:softwareCapture:error:)
    public static func open(host: String, port: UInt16, username: String, password: String, algorithm: String, fingerprint: String, width: UInt32, height: UInt32, softwareCapture: Bool) throws -> LuminaGliffConnection {
        LuminaGliffConnection(try NativeGliffSession.open(host: host, port: port, username: username, password: password, algorithm: algorithm, fingerprint: fingerprint, width: width, height: height, softwareCapture: softwareCapture))
    }

    private init(_ session: NativeGliffSession) {
        self.session = session
        super.init()
    }

    @objc(pollWithError:)
    public func poll(_ error: NSErrorPointer) -> LuminaGliffEvent? {
        do {
            return try session.poll().map(LuminaGliffEvent.init)
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc(key:pressed:error:) public func key(code: UInt32, pressed: Bool) throws { try session.key(code: code, pressed: pressed) }
    @objc(pointerX:y:error:) public func pointer(x: Double, y: Double) throws { try session.pointer(x: x, y: y) }
    @objc(button:pressed:error:) public func button(button: UInt32, pressed: Bool) throws { try session.button(button: button, pressed: pressed) }
    @objc(scrollHorizontal:value:error:) public func scroll(horizontal: Bool, value: Double) throws { try session.scroll(horizontal: horizontal, value: value) }
    @objc(acknowledge:decodedAtMs:error:) public func acknowledge(frameId: UInt64, decodedAtMs: UInt64) throws { try session.acknowledge(frameId: frameId, decodedAtMs: decodedAtMs) }
    @objc(requestKeyframeWithError:) public func requestKeyframe() throws { try session.requestKeyframe() }
    @objc(clipboardText:error:) public func clipboardText(text: String) throws { try session.clipboardText(text: text) }
    @objc(clipboardImage:data:error:) public func clipboardImage(mime: String, data: Data) throws { try session.clipboardImage(mime: mime, data: data) }
    @objc public func close() { session.disconnect() }
}

@objcMembers public final class LuminaGliffEvent: NSObject {
    private let event: GliffEvent

    @nonobjc init(_ event: GliffEvent) {
        self.event = event
        super.init()
    }

    public var kind: String { event.kind }
    public var width: UInt32 { event.width }
    public var height: UInt32 { event.height }
    public var viewWidth: UInt32 { event.viewWidth }
    public var viewHeight: UInt32 { event.viewHeight }
    public var scaleMilli: UInt32 { event.scaleMilli }
    public var frameId: UInt64 { event.frameId }
    public var timestampUs: UInt64 { event.timestampUs }
    public var keyframe: Bool { event.keyframe }
    public var data: Data { event.data }
    public var x: Double { event.x }
    public var y: Double { event.y }
    public var hotX: Int32 { event.hotX }
    public var hotY: Int32 { event.hotY }
    public var visible: Bool { event.visible }
    public var message: String { event.message }
}

@objc public final class LuminaGliffVideoDecoder: NSObject {
    private let presenter: LuminaAnnexBVideoPresenter
    private let lock = NSLock()
    private var released = false

    @objc(initWithDecoded:)
    public init(decoded: @escaping (UInt32, UInt32, UInt64) -> Void) {
        presenter = LuminaAnnexBVideoPresenter(onDecoded: decoded)
        super.init()
    }

    @objc(submit:width:height:timestampUs:keyframe:)
    public func submit(_ payload: Data, width: UInt32, height: UInt32, timestampUs: UInt64, keyframe: Bool) -> Bool {
        guard !payload.isEmpty, width > 0, height > 0, width <= 7680, height <= 4320 else { return false }
        lock.lock()
        defer { lock.unlock() }
        guard !released else { return false }
        return presenter.present(payload: payload, width: width, height: height, timestampUs: timestampUs, keyframe: keyframe)
    }

    @objc public func attachView(_ view: LuminaGpuVideoView) {
        lock.lock()
        if !released { presenter.attach(view) }
        lock.unlock()
    }

    @objc public func detachView() {
        lock.lock()
        presenter.detach()
        lock.unlock()
    }

    @objc public func releaseDecoder() {
        lock.lock()
        guard !released else { lock.unlock(); return }
        released = true
        presenter.close()
        lock.unlock()
    }

    deinit { releaseDecoder() }
}
