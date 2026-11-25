import Foundation

/// Objective-C bridge keeps the opaque received descriptor out of Kotlin file-path APIs.
@objc public final class LuminaReceivedFileReader: NSObject {
    private let reader: ReceivedFile

    fileprivate init(_ reader: ReceivedFile) {
        self.reader = reader
        super.init()
    }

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
        return NSError(
            domain: "LuminaReceivedFolderAbsent",
            code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Received folder is no longer available."]
        )
    }
    // Only forget's non-absence failure follows actual table removal/revocation.
    // Open validation failures remain failures without claiming absent access or cleanup.
    if accessRevoked {
        return NSError(
            domain: "LuminaReceivedFolderCleanup",
            code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Folder cleanup could not be confirmed."]
        )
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
            return [
                "savedPath": saved.savedPath,
                "confirmation": saved.confirmation == .confirmed ? "Confirmed" : "PublishedUnconfirmed",
            ] as NSDictionary
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func close() { reader.releaseReader() }
}

/// No viewer, video decoder or remote connection is constructed by local recovery.
@objc public final class LuminaLocalReceivedCatalog: NSObject {
    @objc public static func runtimeIdentity() -> String { LuminaFfi.runtimeIdentity() }

    @objc public static func openWithCatalogRoot(
        _ catalogRoot: String,
        incomingRoot: String,
        deviceKey: NSData,
        error: NSErrorPointer
    ) -> LuminaReceivedCatalogOwner? {
        var key = deviceKey as Data
        defer { key.resetBytes(in: 0..<key.count) }
        do {
            let owner = try openLocalReceivedCatalog(
                catalogRoot: catalogRoot,
                incomingRoot: incomingRoot,
                deviceKey: key
            )
            do { try activateLocalReceivedCatalog(owner: owner); return LuminaReceivedCatalogOwner(owner) }
            catch { try? owner.shutdown(); throw error }
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}

@objc public final class LuminaReceivedCatalogOwner: NSObject {
    private let memory = NSLock()
    // Native IO lifetime serialization only; no authority, task or native publication lock.
    private let shutdownLock = NSLock()
    private var owner: LocalReceivedCatalog?

    fileprivate init(_ owner: LocalReceivedCatalog) {
        self.owner = owner
        super.init()
    }

    private func current() throws -> LocalReceivedCatalog {
        memory.lock(); defer { memory.unlock() }
        guard let owned = owner else {
            throw NSError(
                domain: "LuminaReceivedCatalogClosed",
                code: 1,
                userInfo: [NSLocalizedDescriptionKey: "Received files are closed."]
            )
        }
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
