package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.eventlog.InteractionLogger
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_download_this_file_try
import com.lumina.ui.res.msg_couldn_t_download_this_folder_try
import com.lumina.ui.res.msg_couldn_t_upload_this_file_select
import com.lumina.ui.res.msg_couldn_t_upload_this_folder_select
import com.lumina.ui.res.msg_downloading
import com.lumina.ui.res.msg_no_file_selected
import com.lumina.ui.res.msg_the_computer_or_destination_changed_select
import com.lumina.ui.res.msg_the_computer_or_destination_changed_select_2
import com.lumina.ui.res.msg_uploading_folder
import com.lumina.ui.res.msg_uploading_to_remote_folder
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.supportsRemoteFiles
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
    private val foregroundLease: () -> Any? = { ForegroundFinder },
    private val engineProvider: () -> ProtocolEngine?,
) {
    private object ForegroundFinder

    /** The picker cannot redirect its source into a replacement computer/connection/directory. */
    class FolderUploadSelection internal constructor(
        internal val engine: ProtocolEngine,
        internal val hostId: String,
        internal val sessionGeneration: Long,
        internal val foregroundLease: Any,
        internal val finderGeneration: Long,
        internal val destination: String,
    )

    fun beginFolderUploadSelection(): FolderUploadSelection? {
        val foreground = foregroundLease() ?: return null
        val current = uiState.value
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return null
        val listing = current.transfers.finderListing ?: return null
        if (!current.transfers.finderVisible ||
            current.transfers.finderLoading ||
            !current.connection.supportsRemoteFiles(current.transfers) ||
            !current.input.permissions.allowsFileTransfer() ||
            listing.error != null ||
            listing.folderTransfer?.let { it.version == 1 && it.upload } != true ||
            listing.currentPath.isBlank()
        ) {
            return null
        }
        return FolderUploadSelection(
            engine,
            current.connection.hostId,
            engine.sessionGeneration,
            foreground,
            requestGeneration,
            listing.currentPath,
        )
    }

    fun uploadSelectedFolder(selection: FolderUploadSelection, path: String) = host.intent {
        if (foregroundLease() !== selection.foregroundLease ||
            !state.transfers.finderVisible ||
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_the_computer_or_destination_changed_select)))
            return@intent
        }
        val result = sessionRemoteIo.uploadFolder(selection.engine, path, selection.destination, state.input.permissions)
        (result.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (foregroundLease() !== selection.foregroundLease ||
            selection.engine !== engineProvider() ||
            selection.hostId != state.connection.hostId ||
            selection.sessionGeneration != selection.engine.sessionGeneration
        ) {
            return@intent
        }
        result
            .onSuccess { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_uploading_folder))) }
            .onFailure { error ->
                recordFailure("upload_folder", error::class.simpleName ?: "unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        folderTransferErrorMessage(error, uiText(Res.string.msg_couldn_t_upload_this_folder_select)),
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
            .onSuccess { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_downloading, entry.name))) }
            .onFailure { error ->
                recordFailure("download_folder", error::class.simpleName ?: "unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        folderTransferErrorMessage(error, uiText(Res.string.msg_couldn_t_download_this_folder_try)),
                    ),
                )
            }
    }

    private var requestGeneration = 0L

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    fun openRemoteFinder() = host.intent {
        if (!state.connection.supportsRemoteFiles(state.transfers)) return@intent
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
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_downloading, entry.name)))
            }?.onFailure { error ->
                recordFailure("download", error::class.simpleName ?: "unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(fileTransferErrorMessage(error, uiText(Res.string.msg_couldn_t_download_this_file_try))),
                )
            }
    }

    class FileUploadSelection internal constructor(
        internal val engine: ProtocolEngine,
        internal val hostId: String,
        internal val sessionGeneration: Long,
        internal val foregroundLease: Any,
        internal val finderGeneration: Long,
        internal val destination: String,
    )

    /** Capture intent before opening the platform picker, whose staging can outlive navigation or reconnect. */
    fun beginFileUploadSelection(): FileUploadSelection? {
        val foreground = foregroundLease() ?: return null
        val current = uiState.value
        val engine = engineProvider()?.takeIf { it.isConnected } ?: return null
        val listing = current.transfers.finderListing ?: return null
        if (!current.transfers.finderVisible ||
            current.transfers.finderLoading ||
            !current.connection.supportsRemoteFiles(current.transfers) ||
            !current.input.permissions.allowsFileTransfer() ||
            listing.error != null ||
            listing.currentPath.isBlank()
        ) {
            return null
        }
        return FileUploadSelection(
            engine,
            current.connection.hostId,
            engine.sessionGeneration,
            foreground,
            requestGeneration,
            listing.currentPath,
        )
    }

    fun uploadSelectedFile(selection: FileUploadSelection?, localPath: String) = host.intent {
        if (selection == null ||
            foregroundLease() !== selection.foregroundLease ||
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_the_computer_or_destination_changed_select_2)))
            return@intent
        }
        if (localPath.isBlank()) {
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_no_file_selected)))
            return@intent
        }
        val remoteDir = selection.destination
        val fileName = sessionRemoteIo.fileNameOf(localPath)
        val engine = selection.engine
        val hostId = selection.hostId
        val result = sessionRemoteIo.uploadToFinder(engine, localPath, remoteDir, state.input.permissions) {
            val current = uiState.value
            foregroundLease() === selection.foregroundLease &&
                engine === engineProvider() &&
                current.connection.hostId == hostId &&
                selection.finderGeneration == requestGeneration &&
                current.transfers.finderVisible &&
                !current.transfers.finderLoading &&
                current.transfers.finderListing?.currentPath == remoteDir &&
                current.transfers.finderListing.error == null &&
                current.input.permissions.allowsFileTransfer()
        }
        (result?.exceptionOrNull() as? CancellationException)?.let { throw it }
        if (foregroundLease() !== selection.foregroundLease ||
            engine !== engineProvider() ||
            hostId != state.connection.hostId ||
            selection.sessionGeneration != engine.sessionGeneration
        ) {
            return@intent
        }
        result
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_uploading_to_remote_folder, fileName)))
            }?.onFailure { error ->
                recordFailure("upload", error::class.simpleName ?: "unknown")
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        fileTransferErrorMessage(error, uiText(Res.string.msg_couldn_t_upload_this_file_select)),
                    ),
                )
            }
    }

    private suspend fun Syntax<SessionUiState, SessionSideEffect>.loadRemoteFinderPath(path: String) {
        if (!state.connection.supportsRemoteFiles(state.transfers)) return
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
        result.exceptionOrNull()?.let { recordFailure("folder", it::class.simpleName ?: "unknown") }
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
                            error = FinderError.CONNECTION_INTERRUPTED.code,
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
                                            FinderError.FILE_TRANSFER_DISABLED.code, FinderError.NOT_CONNECTED.code -> listing.error
                                            else -> FinderError.COULD_NOT_OPEN.code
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
                                    error = FinderError.COULD_NOT_OPEN.code,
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

    private fun folderTransferErrorMessage(error: Throwable, fallback: UiText): UiText =
        when (val refusal = (error as? TransferRefusedException)?.refusal) {
            TransferRefusal.SELECT_A_FOLDER, TransferRefusal.SELECT_FOLDER_AND_DESTINATION -> transferRefusalText(refusal)
            else -> fileTransferErrorMessage(error, fallback)
        }

    private fun fileTransferErrorMessage(error: Throwable, fallback: UiText): UiText {
        val refusal = (error as? TransferRefusedException)?.refusal ?: return fallback
        return when (refusal) {
            // Refusals come from the local admission and staging guards.
            TransferRefusal.NO_FILE_SELECTED,
            TransferRefusal.FILE_TRANSFER_DISABLED,
            TransferRefusal.NOT_CONNECTED,
            TransferRefusal.CONNECTION_INTERRUPTED,
            -> transferRefusalText(refusal)
            else -> fallback
        }
    }
}
