import Foundation

/// Only local receipt open/forget use this mapping. Other native errors keep
/// their domain and remain failures; an enum type name cannot prove absence.
func luminaLocalReceivedFileNSError(_ failure: Error) -> NSError {
    if let native = failure as? LuminaFfiError, case .FileTransfer = native {
        return NSError(domain: "FileTransfer", code: 1,
            userInfo: [NSLocalizedDescriptionKey: "Received file is no longer available."])
    }
    return failure as NSError
}
