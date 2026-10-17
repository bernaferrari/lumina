package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.StateFlow
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.syntax.Syntax

/**
 * Remote finder (browse/navigate/download/upload), extracted from
 * [com.lumina.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [OrbitContainerHost]; the view model exposes the slice as its own flow. Engine
 * I/O is delegated to [SessionRemoteIo], which consults the viewer-side
 * permission profile before dispatching.
 */
class SessionFinderController(
    private val host: OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect>,
    private val sessionRemoteIo: SessionRemoteIo,
    private val interactionLogger: InteractionLogger,
    private val engineProvider: () -> ProtocolEngine?,
) {

    /** The picker cannot redirect its source into a replacement computer/connection/directory. */
    class FolderUploadSelection internal constructor(
        internal val engine: ProtocolEngine,
        internal val hostId: String,
        internal val sessionGeneration: Long,
        internal val finderGeneration: Long,
        internal val destination: String,
    )

    fun beginFolderUploadSelection(): FolderUploadSelection? {
        val current = uiState.value
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return null
        val listing = current.transfers.finderListing ?: return null
        if (!current.transfers.finderVisible ||
            current.transfers.finderLoading ||
            !current.input.permissions.allowsFileTransfer() ||
            listing.error != null ||
            listing.folderTransfer?.let { it.version == 1 && it.upload } != true ||
            listing.currentPath.isBlank()
        ) {
            return null
        }
        return FolderUploadSelection(engine, current.connection.hostId, engine.sessionGeneration, requestGeneration, listing.currentPath)
    }

    fun uploadSelectedFolder(selection: FolderUploadSelection, path: String) = host.intent {
        if (!state.transfers.finderVisible ||
            state.transfers.finderLoading ||
            selection.hostId != state.connection.hostId ||
            selection.engine !== engineProvider() ||
            !selection.engine.isConnected ||
            selection.sessionGeneration != selection.engine.sessionGeneration ||
            selection.finderGeneration != requestGeneration ||
            selection.destination != state.transfers.finderListing?.currentPath ||
            state.transfers.finderListing?.error != null ||
            state.transfers.finderListing?.folderTransfer?.let { it.version == 1 && it.upload } != true
        ) {
            postSideEffect(SessionSideEffect.ShowToast("The computer or destination changed. Select the folder again."))
            return@intent
        }
        val result = sessionRemoteIo.uploadFolder(selection.engine, path, selection.destination, state.input.permissions)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (selection.engine !== engineProvider() ||
            selection.hostId != state.connection.hostId ||
            selection.sessionGeneration != selection.engine.sessionGeneration
        ) {
            return@intent
        }
        result
            .onSuccess { postSideEffect(SessionSideEffect.ShowToast("Uploading folder…")) }
            .onFailure { error ->
                recordFailure("upload_folder", error::class.simpleName ?: "Unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        folderTransferErrorMessage(error, "Couldn’t upload this folder. Select it again and try again."),
                    ),
                )
            }
    }

    fun downloadRemoteFinderFolder(entry: RemoteFileEntry) = host.intent {
        if (!state.transfers.finderVisible ||
            state.transfers.finderLoading ||
            state.transfers.finderListing?.error != null ||
            state.transfers.finderListing?.folderTransfer?.let { it.version == 1 && it.download } != true ||
            state.transfers.finderListing?.entries?.none { it.path == entry.path && it.isDirectory } != false
        ) {
            return@intent
        }
        val engine = engineProvider()
        val hostId = state.connection.hostId
        val sessionGeneration = engine?.sessionGeneration
        val result = sessionRemoteIo.downloadFolder(engine, entry, state.input.permissions)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (engine !== engineProvider() ||
            hostId != state.connection.hostId ||
            sessionGeneration != engine?.sessionGeneration
        ) {
            return@intent
        }
        result
            .onSuccess { postSideEffect(SessionSideEffect.ShowToast("Downloading ${entry.name}…")) }
            .onFailure { error ->
                recordFailure("download_folder", error::class.simpleName ?: "Unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(folderTransferErrorMessage(error, "Couldn’t download this folder. Try again.")),
                )
            }
    }

    private var requestGeneration = 0L

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    fun openRemoteFinder() = host.intent {
        interactionLogger.action("screen.session", "finder.open")
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    finderVisible = true,
                ),
            )
        }
        loadRemoteFinderPath("")
    }

    fun closeRemoteFinder() = host.intent {
        requestGeneration++
        interactionLogger.action("sheet.remote_finder", "finder.close")
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    finderVisible = false,
                    finderLoading = false,
                ),
            )
        }
    }

    fun refreshRemoteFinder() = host.intent {
        val path = state.transfers.finderListing?.currentPath.orEmpty()
        loadRemoteFinderPath(path)
    }

    fun openRemoteFinderPath(path: String) = host.intent {
        loadRemoteFinderPath(path)
    }

    fun remoteFinderNavigateUp() = host.intent {
        val parent = state.transfers.finderListing?.parentPath ?: return@intent
        loadRemoteFinderPath(parent)
    }

    fun downloadRemoteFinderFile(entry: RemoteFileEntry) = host.intent {
        if (entry.isDirectory) {
            loadRemoteFinderPath(entry.path)
            return@intent
        }
        val engine = engineProvider()
        val hostId = state.connection.hostId
        val result = sessionRemoteIo.downloadFile(engine, entry, state.input.permissions)
        (result?.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (engine !== engineProvider() || hostId != state.connection.hostId) return@intent
        result
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Downloading ${entry.name}…"))
            }?.onFailure { error ->
                recordFailure("download", error::class.simpleName ?: "Unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(fileTransferErrorMessage(error, "Couldn’t download this file. Try again.")),
                )
            }
    }

    class FileUploadSelection internal constructor(
        internal val engine: ProtocolEngine,
        internal val hostId: String,
        internal val sessionGeneration: Long,
        internal val finderGeneration: Long,
        internal val destination: String,
    )

    /** Capture intent before opening the platform picker, whose staging can outlive navigation or reconnect. */
    fun beginFileUploadSelection(): FileUploadSelection? {
        val current = uiState.value
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return null
        val listing = current.transfers.finderListing ?: return null
        if (!current.transfers.finderVisible ||
            current.transfers.finderLoading ||
            !current.input.permissions.allowsFileTransfer() ||
            listing.error != null ||
            listing.currentPath.isBlank()
        ) {
            return null
        }
        return FileUploadSelection(engine, current.connection.hostId, engine.sessionGeneration, requestGeneration, listing.currentPath)
    }

    fun uploadSelectedFile(selection: FileUploadSelection?, localPath: String) = host.intent {
        if (selection == null ||
            state.transfers.finderLoading ||
            !state.transfers.finderVisible ||
            selection.hostId != state.connection.hostId ||
            selection.engine !== engineProvider() ||
            !selection.engine.isConnected ||
            selection.sessionGeneration != selection.engine.sessionGeneration ||
            selection.finderGeneration != requestGeneration ||
            selection.destination != state.transfers.finderListing?.currentPath ||
            state.transfers.finderListing?.error != null
        ) {
            sessionRemoteIo.discardStagedUpload(localPath)
            postSideEffect(SessionSideEffect.ShowToast("The computer or destination changed. Select the file again."))
            return@intent
        }
        if (localPath.isBlank()) {
            postSideEffect(SessionSideEffect.ShowToast("No file selected"))
            return@intent
        }
        val remoteDir = selection.destination
        val fileName = sessionRemoteIo.fileNameOf(localPath)
        val engine = selection.engine
        val hostId = selection.hostId
        val result = sessionRemoteIo.uploadToFinder(engine, localPath, remoteDir, state.input.permissions)
        (result?.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (engine !== engineProvider() ||
            hostId != state.connection.hostId ||
            selection.sessionGeneration != engine.sessionGeneration
        ) {
            return@intent
        }
        result
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Uploading $fileName to remote folder…"))
            }?.onFailure { error ->
                recordFailure("upload", error::class.simpleName ?: "Unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        fileTransferErrorMessage(error, "Couldn’t upload this file. Select it again and try again."),
                    ),
                )
            }
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.loadRemoteFinderPath(path: String) {
        val generation = ++requestGeneration
        val engine = engineProvider()
        val hostId = state.connection.hostId
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    finderLoading = true,
                ),
            )
        }
        val result = sessionRemoteIo.listDirectory(engine, path, state.input.permissions)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (generation != requestGeneration || hostId != state.connection.hostId || !state.transfers.finderVisible) return
        result.exceptionOrNull()?.let { recordFailure("folder", it::class.simpleName ?: "Unknown") }
        if (result.getOrNull()?.error != null) recordFailure("folder", "FolderUnavailable")
        reduce {
            // Orbit may reevaluate a reducer after another intent publishes state.
            // Recheck the request and owner here so an old reply cannot overwrite it.
            when {
                generation != requestGeneration || hostId != state.connection.hostId || !state.transfers.finderVisible -> state
                engine !== engineProvider() || engine?.isConnected != true -> state.copy(
                    transfers = state.transfers.copy(
                        finderLoading = false,
                        finderListing = RemoteDirectoryListing(
                            currentPath = path,
                            error = "Connection interrupted. Try again after reconnecting.",
                        ),
                    ),
                )
                else -> result.fold(
                    onSuccess = { listing ->
                        state.copy(
                            transfers = state.transfers.copy(
                                finderListing = if (listing.error != null) {
                                    listing.copy(
                                        error = when (listing.error) {
                                            "File transfer is disabled", "Connect to a computer first" -> listing.error
                                            else -> "Couldn’t open this folder. Try again or choose another folder."
                                        },
                                    )
                                } else {
                                    listing
                                },
                                finderLoading = false,
                            ),
                        )
                    },
                    onFailure = { _ ->
                        state.copy(
                            transfers = state.transfers.copy(
                                finderLoading = false,
                                finderListing = RemoteDirectoryListing(
                                    currentPath = path,
                                    error = "Couldn’t open this folder. Try again or choose another folder.",
                                ),
                            ),
                        )
                    },
                )
            }
        }
    }

    private fun recordFailure(operation: String, failure: String) {
        // Remote messages may contain filesystem paths or other private details.
        // Record the failure kind without copying those messages into the audit log.
        interactionLogger.state("sheet.remote_finder", "finder.$operation.failed", mapOf("failure" to failure))
    }

    private fun folderTransferErrorMessage(error: Throwable, fallback: String): String = when (val message = error.message) {
        "Select a folder", "Select a folder and destination" -> message.orEmpty()
        else -> fileTransferErrorMessage(error, fallback)
    }

    private fun fileTransferErrorMessage(error: Throwable, fallback: String): String = when (val message = error.message) {
        // These messages come from the local admission and staging guards.
        "No file selected", "File transfer is disabled", "Session is not connected",
        "Connection interrupted. Reconnect to send the file.",
        -> message.orEmpty()
        else -> fallback
    }
}
