import Foundation

extension LuminaFfiBridge {
    @objc public func rdpShareListDirectoryWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try requireRdp().shareListDirectory(path: path)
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
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareReadBytesWithRemotePath(
        _ remotePath: String,
        maxBytes: UInt64,
        error: NSErrorPointer
    ) -> Data? {
        do {
            return Data(try requireRdp().shareReadBytes(remotePath: remotePath, maxBytes: maxBytes))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareWriteBytesWithData(
        _ data: Data,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().shareWriteBytes(data: data, remotePath: remotePath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareUploadLocalWithLocalPath(
        _ localPath: String,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().shareUploadLocal(localPath: localPath, remotePath: remotePath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpShareDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().shareDownload(remotePath: remotePath, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpReceiveFileWithPath(
        _ path: String,
        fileName: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            return downloadReceipt(try requireRdp().receiveFile(path: path, fileName: fileName, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpOpenWithConfig(
        host: String,
        port: UInt32,
        username: String,
        password: String?,
        privateKeyPath: String?,
        hostKeyFingerprint: String?,
        remoteHost: String?,
        remotePort: UInt32,
        error: NSErrorPointer
    ) -> Bool {
        do {
            try requireRdp().sftpOpen(
                config: LuminaVncSshConfig(
                    host: host,
                    port: UInt16(port),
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

    @objc public func rdpSftpClose() {
        ownedRdp?.sftpClose()
    }

    @objc public func rdpSftpIsOpen() -> Bool {
        ownedRdp?.sftpIsOpen() ?? false
    }

    @objc public func rdpSftpListWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            return sftpListing(try requireRdp().sftpList(path: path))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().sftpDownload(remotePath: remotePath, localPath: localPath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpUploadWithLocalPath(
        _ localPath: String,
        remotePath: String,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try requireRdp().sftpUpload(localPath: localPath, remotePath: remotePath))
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}
