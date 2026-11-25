import Foundation

extension LuminaFfiBridge {
    @objc public func hostSendAudioWithSamples(_ samples: Data) throws {
        try LuminaFfi.hostSendAudio(samples: samples)
    }

    @objc public func configureHostVideoWithCodec(
        _ codec: String,
        maxWidth: UInt32,
        maxHeight: UInt32,
        bitrateKbps: UInt32,
        maxFps: UInt32
    ) throws {
        try LuminaFfi.configureHostVideo(
            codec: codec,
            maxWidth: maxWidth,
            maxHeight: maxHeight,
            bitrateKbps: bitrateKbps,
            maxFps: maxFps
        )
    }

    @objc public func createHostInvitationWithLifetimeSeconds(
        _ lifetimeSeconds: UInt32,
        permissions: [String]
    ) throws -> String {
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
}
