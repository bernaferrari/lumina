import Foundation
import Security

@objc public class LuminaFfiBridge: NSObject {
    @objc public static let shared = LuminaFfiBridge()

    let viewerLock = NSRecursiveLock()
    var viewer: NativeViewerSession?
    var viewerCompanionMode = false
    var ownedVnc: NativeVncSession?
    var ownedRdp: NativeRdpSession?
    let decoder = LuminaVideoDecoder()
    let pcmPlayer = LuminaPcmAudioPlayer()
    let micCapture = LuminaMicCapture()
    var micCaptureDelegate: LuminaMicCaptureDelegate?

    @objc public static func newViewerBridge() -> LuminaFfiBridge { LuminaFfiBridge() }

    func requireVnc() throws -> NativeVncSession {
        guard let ownedVnc else { throw LuminaFfiError.NotInitialized }
        return ownedVnc
    }

    func requireRdp() throws -> NativeRdpSession {
        guard let ownedRdp else { throw LuminaFfiError.NotInitialized }
        return ownedRdp
    }

    func requireViewer() throws -> NativeViewerSession {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        guard let viewer else {
            throw NSError(
                domain: "Lumina.NativeViewer",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "The viewer session has ended."]
            )
        }
        return viewer
    }

    func isCurrentViewer(_ owner: NativeViewerSession) -> Bool {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        return viewer === owner
    }

    func retireViewerIfCurrent(_ owner: NativeViewerSession) {
        viewerLock.lock()
        if viewer === owner {
            viewer = nil
            viewerCompanionMode = false
            decoder.releaseDecoder()
        }
        viewerLock.unlock()
    }

    private static func parseCompanionMode(_ capabilitiesJson: String) -> Bool {
        guard let data = capabilitiesJson.data(using: .utf8),
              let object = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let flag = object["companion_mode"] as? Bool else {
            return false
        }
        return flag
    }

    @objc public func nativeGeneration() -> UInt64 {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        return viewer?.generation() ?? 0
    }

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
        let previous = viewer
        viewer = nil
        viewerCompanionMode = false
        decoder.releaseDecoder()
        viewerLock.unlock()

        try? previous?.disconnect()

        let next = try NativeViewerSession.open(
            sessionId: sessionId,
            relayEndpoint: relayEndpoint,
            capabilitiesJson: capabilitiesJson
        )
        let companionMode = Self.parseCompanionMode(capabilitiesJson)
        viewerLock.lock()
        // Codec initialization waits for the authenticated negotiated session.
        viewer = next
        viewerCompanionMode = companionMode
        viewerLock.unlock()
    }

    @objc public func runtimeIdentity() -> String { LuminaFfi.runtimeIdentity() }

    @objc public func connectedEndpoint() -> String? {
        viewerLock.lock()
        defer { viewerLock.unlock() }
        return viewer?.connectedEndpoint()
    }

    // IosFfiInterop reads the NSError domain as the FFI code. Swift's default
    // bridge uses one domain for every variant and loses the negotiation detail.
    func connectNativeViewer(_ connect: () throws -> Void) throws {
        do {
            try connect()
        } catch LuminaFfiError.NegotiationFailed(let message) {
            throw NSError(domain: "NegotiationFailed", code: 1, userInfo: [NSLocalizedDescriptionKey: message])
        } catch LuminaFfiError.AuthFailed {
            throw NSError(domain: "AuthFailed", code: 1, userInfo: [NSLocalizedDescriptionKey: "Authentication failed"])
        }
    }

    @objc public func connectViewer() throws {
        let owner = try requireViewer()
        try connectNativeViewer { try owner.connect() }

        viewerLock.lock()
        let shouldConfigureVideo = viewer === owner && !viewerCompanionMode
        viewerLock.unlock()

        guard shouldConfigureVideo else { return }
        do {
            try decoder.configure(owner: owner)
        } catch {
            // Never leave an open QUIC session with an unread VideoStream behind when
            // mobile decoder setup fails; otherwise the host stalls for 5s and times out.
            retireViewerIfCurrent(owner)
            try? owner.disconnect()
            throw error
        }
    }

    @objc public func disconnectViewer() throws {
        viewerLock.lock()
        let owner = viewer
        viewer = nil
        viewerCompanionMode = false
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

    @objc public func setSessionCredential(_ credential: String?) throws {
        try requireViewer().setCredential(credential: credential)
    }

    @objc public func certFingerprintFromPath(_ certPath: String) throws -> String {
        try LuminaFfi.certFingerprintFromPath(certPath: certPath)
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
            error?.pointee = NSError(
                domain: "Crypto",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Credential authentication failed"]
            )
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}
