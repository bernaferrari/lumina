import Foundation

extension LuminaFfiBridge {
    @objc public func setIncomingDirectory(path: String) {
        LuminaFfi.setIncomingDirectory(path: path)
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

    @objc public func requestRemoteFolderDownloadWithPath(
        _ path: String,
        cacheDirectory: String,
        error: NSErrorPointer
    ) -> String? {
        do { return try requireViewer().requestRemoteFolderDownload(path: path, cacheDirectory: cacheDirectory) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }

    @objc public func uploadFolderWithPath(
        _ path: String,
        destination: String,
        error: NSErrorPointer
    ) -> String? {
        do { return try requireViewer().uploadFolder(path: path, destination: destination) }
        catch let failure { error?.pointee = failure as NSError; return nil }
    }
}
