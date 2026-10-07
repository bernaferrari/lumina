package com.lumina.engine.protocol

/** Receiver completion and interruption are distinct from a byte count. */
enum class FileTransferState {
    Pending,
    Transferring,
    WaitingForReceiver,
    Cancelling,
    Completed,
    Cancelled,
    Failed,
    Interrupted,
    ;

    val isTerminal: Boolean
        get() = this == Completed || this == Cancelled || this == Failed || this == Interrupted
}

enum class FileTransferFailure {
    PermissionDenied,
    DestinationUnavailable,
    DestinationExists,
    SourceReadFailed,
    WriteFailed,
    Incomplete,
    PeerUpdateRequired,
    Disconnected,
    TimedOut,
    InvalidResponse,
}

/** Bytes are acknowledged by the receiver. Only [FileTransferState.Completed] is success. */
data class FileTransferProgress(
    val transferId: String,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val state: FileTransferState = FileTransferState.Transferring,
    val error: FileTransferFailure? = null,
    val fileName: String = "",
    val direction: TransferDirection = TransferDirection.UPLOAD,
    val canCancel: Boolean = false,
    /** Opaque, unique local completion capability. IDs and remote names never authorize file export. */
    val receivedFileToken: String? = null,
)
