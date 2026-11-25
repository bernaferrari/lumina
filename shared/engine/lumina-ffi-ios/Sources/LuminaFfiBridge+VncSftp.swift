import Foundation

extension LuminaFfiBridge {
    @objc public func vncSftpOpenWithConfig(
        host: String,
        port: UInt16,
        username: String,
        password: String?,
        privateKeyPath: String?,
        hostKeyFingerprint: String?,
        remoteHost: String?,
        remotePort: UInt32,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let config = LuminaVncSshConfig(
                host: host,
                port: port,
                username: username,
                password: password,
                privateKeyPath: privateKeyPath,
                hostKeyFingerprint: hostKeyFingerprint,
                remoteHost: remoteHost,
                remotePort: remotePort > 0 ? UInt16(remotePort) : nil
            )
            try withVnc({ try $0.sftpOpen(config: config) }, legacy: { try LuminaFfi.vncSftpOpen(config: config) })
            return true
        } catch let failure as LuminaFfiError {
            error?.pointee = protocolConfigurationError(failure)
            return false
        } catch let failure {
            error?.pointee = failure as NSError
            return false
        }
    }

    @objc public func vncSftpClose() {
        LuminaFfi.vncSftpClose()
    }

    @objc public func vncSftpIsOpen() -> Bool {
        withVnc({ $0.sftpIsOpen() }, legacy: { LuminaFfi.vncSftpIsOpen() })
    }

    @objc public func vncSftpListWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try withVnc({ try $0.sftpList(path: path) }, legacy: { try LuminaFfi.vncSftpList(path: path) })
            return [
                "currentPath": listing.currentPath,
                "parentPath": listing.parentPath as Any,
                "entries": listing.entries.map { entry in
                    [
                        "name": entry.name,
                        "path": entry.path,
                        "isDirectory": entry.isDir,
                        "sizeBytes": entry.sizeBytes,
                    ] as NSDictionary
                },
            ] as NSDictionary
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncReceiveFileWithRemotePath(
        _ remotePath: String,
        fileName: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            guard let ownedVnc else { throw LuminaFfiError.NotInitialized }
            return downloadReceipt(try ownedVnc.sftpReceive(remotePath: remotePath, fileName: fileName, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc(
                { try $0.sftpDownload(remotePath: remotePath, localPath: localPath) },
                legacy: { try LuminaFfi.vncSftpDownload(remotePath: remotePath, localPath: localPath) }
            ))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpUploadWithLocalPath(
        _ localPath: String,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc(
                { try $0.sftpUpload(localPath: localPath, remotePath: remotePath) },
                legacy: { try LuminaFfi.vncSftpUpload(localPath: localPath, remotePath: remotePath) }
            ))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpUploadBytesWithData(
        _ data: Data,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try withVnc(
                { try $0.sftpUploadBytes(data: data, remotePath: remotePath) },
                legacy: { try LuminaFfi.vncSftpUploadBytes(data: data, remotePath: remotePath) }
            ))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSftpReadBytesWithRemotePath(
        _ remotePath: String,
        maxBytes: UInt64,
        error: NSErrorPointer
    ) -> Data? {
        do {
            return try withVnc(
                { try $0.sftpReadBytes(remotePath: remotePath, maxBytes: maxBytes) },
                legacy: { try LuminaFfi.vncSftpReadBytes(remotePath: remotePath, maxBytes: maxBytes) }
            )
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func vncSshExecWithCommand(
        _ command: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            let result = try withVnc({ try $0.sshExec(command: command) }, legacy: { try LuminaFfi.vncSshExec(command: command) })
            return [
                "exitCode": result.exitCode,
                "output": result.output,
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
