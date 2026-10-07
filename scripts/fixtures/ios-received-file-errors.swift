import Foundation

@main
struct LocalReceivedFileErrorCheck {
    enum AnotherError: Error { case FileTransfer }
    static func main() {
        let absent = luminaLocalReceivedFileNSError(LuminaFfiError.FileTransfer)
        precondition(absent.domain == "FileTransfer" && absent.code == 1)
        let unavailable: [LuminaFfiError] = [
            .NotInitialized, .AlreadyConnected, .ConnectionFailed,
            .NegotiationFailed("unavailable"), .Transport, .PeerUpdateRequired,
            .AuthFailed, .Crypto, .InvalidInput("retained receipt unavailable"),
            .Timeout("retained transaction unavailable"),
        ]
        for failure in unavailable {
            let original = failure as NSError
            let bridged = luminaLocalReceivedFileNSError(failure)
            precondition(bridged.domain == original.domain && bridged.code == original.code)
            precondition(bridged.domain != "FileTransfer", "A non-absence enum case became absence")
            precondition(bridged.localizedDescription == original.localizedDescription)
        }
        let persistence = NSError(domain: "Persistence", code: 17,
            userInfo: [NSLocalizedDescriptionKey: "Removal durability could not be confirmed"])
        let generic = NSError(domain: "LuminaFfiError", code: 23,
            userInfo: [NSLocalizedDescriptionKey: "FileTransfer"])
        for failure in [persistence, generic] {
            let bridged = luminaLocalReceivedFileNSError(failure)
            precondition(bridged === failure, "A foreign failure lost its original typed domain")
            precondition(bridged.domain != "FileTransfer")
        }
        precondition(luminaLocalReceivedFileNSError(AnotherError.FileTransfer).domain != "FileTransfer",
            "Only the actual generated enum type and exact native case identify absence")
        print("Swift local receipt error classification: exact typed absence; unavailable and persistence retained")
    }
}
