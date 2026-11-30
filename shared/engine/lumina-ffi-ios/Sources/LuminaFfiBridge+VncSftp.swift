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
            try requireVnc().sftpOpen(
                config: LuminaVncSshConfig(
                    host: host,
                    port: port,
                    username: username,
                    password: password,
                    privateKeyPath: privateKeyPath,
                    hostKeyFingerprint: hostKeyFingerprint,
                    remoteHost: remoteHost,
                    remotePort: remotePort > 0 ? UInt16(remotePort) : nil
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

    @objc public func vncSftpClose() {
        ownedVnc?.sftpClose()
    }

    @objc public func vncSftpIsOpen() -> Bool {
        ownedVnc?.sftpIsOpen() ?? false
    }

    @objc public func vncSftpListWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            return sftpListing(try requireVnc().sftpList(path: path))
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
            return downloadReceipt(try requireVnc().sftpReceive(remotePath: remotePath, fileName: fileName, localPath: localPath))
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
            return NSNumber(value: try requireVnc().sftpDownload(remotePath: remotePath, localPath: localPath))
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
            return NSNumber(value: try requireVnc().sftpUpload(localPath: localPath, remotePath: remotePath))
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
            return NSNumber(value: try requireVnc().sftpUploadBytes(data: data, remotePath: remotePath))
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
            return try requireVnc().sftpReadBytes(remotePath: remotePath, maxBytes: maxBytes)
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
            let result = try requireVnc().sshExec(command: command)
            return ["exitCode": result.exitCode, "output": result.output] as NSDictionary
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    func sftpListing(_ listing: LuminaSftpListing) -> NSDictionary {
        [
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
    }
}
