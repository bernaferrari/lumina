package com.luminaflex.ui.viewmodel.session

import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteFileEntry
import com.luminaflex.eventlog.InteractionLogger
import com.luminaflex.ui.viewmodel.SessionSideEffect
import com.luminaflex.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.orbitmvi.orbit.ContainerHost

/**
 * Remote finder (browse/navigate/download/upload), extracted from
 * [com.luminaflex.ui.viewmodel.SessionViewModel]. The VM remains the single
 * Orbit source of truth for [SessionUiState]; this controller mutates it
 * through the shared [ContainerHost] and exposes its slice as [state]. Engine
 * I/O is delegated to [SessionRemoteIo], which consults the viewer-side
 * permission profile before dispatching.
 */
class SessionFinderController(
    private val host: ContainerHost<SessionUiState, SessionSideEffect>,
    scope: CoroutineScope,
    private val sessionRemoteIo: SessionRemoteIo,
    private val interactionLogger: InteractionLogger,
    private val engineProvider: () -> ProtocolEngine?,
) {
    /** The remote-finder slice of [SessionUiState]. */
    data class Slice(val finderVisible: Boolean, val finderLoading: Boolean, val finderListing: RemoteDirectoryListing?)

    private val uiState: StateFlow<SessionUiState> = host.container.stateFlow

    val state: StateFlow<Slice> =
        uiState
            .map { it.toSlice() }
            .stateIn(scope, SharingStarted.Eagerly, uiState.value.toSlice())

    private fun SessionUiState.toSlice() = Slice(
        finderVisible = finderVisible,
        finderLoading = finderLoading,
        finderListing = finderListing,
    )

    fun openRemoteFinder() = host.intent {
        interactionLogger.action("screen.session", "finder.open")
        reduce { state.copy(finderVisible = true) }
        loadRemoteFinderPath("")
    }

    fun closeRemoteFinder() = host.intent {
        interactionLogger.action("sheet.remote_finder", "finder.close")
        reduce {
            state.copy(
                finderVisible = false,
                finderLoading = false,
            )
        }
    }

    fun refreshRemoteFinder() = host.intent {
        val path = state.finderListing?.currentPath.orEmpty()
        loadRemoteFinderPath(path)
    }

    fun openRemoteFinderPath(path: String) = host.intent {
        loadRemoteFinderPath(path)
    }

    fun remoteFinderNavigateUp() = host.intent {
        val parent = state.finderListing?.parentPath ?: return@intent
        loadRemoteFinderPath(parent)
    }

    fun downloadRemoteFinderFile(entry: RemoteFileEntry) = host.intent {
        if (entry.isDirectory) {
            loadRemoteFinderPath(entry.path)
            return@intent
        }
        sessionRemoteIo
            .downloadFile(engineProvider(), entry, state.permissions)
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Downloading ${entry.name}…"))
            }?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(error.message ?: "Couldn't download file"),
                )
            }
    }

    fun uploadToRemoteFinderDirectory(localPath: String) = host.intent {
        if (localPath.isBlank()) {
            postSideEffect(SessionSideEffect.ShowToast("No file selected"))
            return@intent
        }
        val remoteDir = state.finderListing?.currentPath?.takeIf { it.isNotBlank() }
        val fileName = sessionRemoteIo.fileNameOf(localPath)
        sessionRemoteIo
            .uploadToFinder(engineProvider(), localPath, remoteDir, state.permissions)
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Uploading $fileName to remote folder…"))
            }?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn't upload file"))
            }
    }

    private fun loadRemoteFinderPath(path: String) = host.intent {
        reduce { state.copy(finderLoading = true) }
        sessionRemoteIo
            .listDirectory(engineProvider(), path, state.permissions)
            .onSuccess { listing ->
                reduce {
                    state.copy(
                        finderListing = listing,
                        finderLoading = false,
                    )
                }
            }.onFailure { error ->
                reduce {
                    state.copy(
                        finderLoading = false,
                        finderListing =
                        RemoteDirectoryListing(
                            currentPath = path,
                            error = error.message ?: "Couldn't read remote folder",
                        ),
                    )
                }
            }
    }
}
