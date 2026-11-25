import Foundation

extension LuminaFfiBridge {
    @objc public func rdpShareListDirectoryWithPath(_ path: String, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try LuminaFfi.rdpShareListDirectory(path: path)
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

    @objc public func rdpShareReadBytesWithRemotePath(
        _ remotePath: String,
        maxBytes: UInt64,
        error: NSErrorPointer
    ) -> Data? {
        do {
            return Data(try LuminaFfi.rdpShareReadBytes(remotePath: remotePath, maxBytes: maxBytes))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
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
            return NSNumber(value: try LuminaFfi.rdpShareWriteBytes(data: data, remotePath: remotePath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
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
            return NSNumber(value: try LuminaFfi.rdpShareUploadLocal(localPath: localPath, remotePath: remotePath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpReceiveFileWithGeneration(
        _ generation: UInt64,
        path: String,
        fileName: String,
        localPath: String,
        error: NSErrorPointer
    ) -> NSDictionary? {
        do {
            return downloadReceipt(try LuminaFfi.rdpReceiveFile(
                generation: generation,
                path: path,
                fileName: fileName,
                localPath: localPath
            ))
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
            return NSNumber(value: try LuminaFfi.rdpShareDownload(remotePath: remotePath, localPath: localPath))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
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
        generation: UInt64,
        error: NSErrorPointer
    ) -> Bool {
        do {
            let config = LuminaVncSshConfig(
                host: host,
                port: UInt16(port),
                username: username,
                password: password,
                privateKeyPath: privateKeyPath,
                hostKeyFingerprint: hostKeyFingerprint,
                remoteHost: remoteHost,
                remotePort: remotePort > 0 ? UInt16(remotePort) : nil
            )
            try LuminaFfi.rdpSftpOpenOwned(generation: generation, config: config)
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
        LuminaFfi.rdpSftpClose()
    }

    @objc public func rdpSftpIsOpenOwned(_ generation: UInt64) -> Bool {
        LuminaFfi.rdpSftpIsOpenOwned(generation: generation)
    }

    @objc public func rdpSftpListWithPath(_ path: String, generation: UInt64, error: NSErrorPointer) -> NSDictionary? {
        do {
            let listing = try LuminaFfi.rdpSftpListOwned(generation: generation, path: path)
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

    @objc public func rdpSftpDownloadWithRemotePath(
        _ remotePath: String,
        localPath: String,
        generation: UInt64,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpSftpDownloadOwned(
                generation: generation,
                remotePath: remotePath,
                localPath: localPath
            ))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc public func rdpSftpUploadWithLocalPath(
        _ localPath: String,
        remotePath: String,
        generation: UInt64,
        error: NSErrorPointer
    ) -> NSNumber? {
        do {
            return NSNumber(value: try LuminaFfi.rdpSftpUploadOwned(
                generation: generation,
                localPath: localPath,
                remotePath: remotePath
            ))
        } catch let failure as LuminaFfiError {
            error?.pointee = failure as NSError
            return nil
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }
}
