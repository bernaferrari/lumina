package com.lumina.ui.components.session

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.IntSize
import com.lumina.domain.model.ViewportPreset
import com.lumina.ui.platform.FILE_PICKER_UNAVAILABLE
import com.lumina.ui.platform.FILE_STAGING_FAILED
import com.lumina.ui.platform.KeepSessionScreenAwake
import com.lumina.ui.platform.ObserveSessionWindow
import com.lumina.ui.platform.SessionWindowHost
import com.lumina.ui.platform.TrackInteractionSurface
import com.lumina.ui.platform.acquireUpdateSession
import com.lumina.ui.platform.rememberFilePickerLauncher
import com.lumina.ui.platform.rememberFolderPickerLauncher
import com.lumina.ui.platform.rememberImagePickerLauncher
import com.lumina.ui.res.Res
import com.lumina.ui.res.screens_finish_the_update_in_lumina_before
import com.lumina.ui.security.LocalAppPrivacyLockEnabled
import com.lumina.ui.security.ObserveSessionStreamBackground
import com.lumina.ui.text.resolve
import com.lumina.ui.viewmodel.SessionDisplayState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.SessionFinderController
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Bundled platform file, folder and image pickers wired to [SessionViewModel]. */
internal class SessionPickerLaunchers(
    val pickFile: () -> Unit,
    val pickFileForFinder: () -> Unit,
    val chooseFolderForFinder: () -> Unit,
    val pickImage: () -> Unit,
)

@Composable
internal fun rememberSessionPickerLaunchers(viewModel: SessionViewModel): SessionPickerLaunchers {
    val pickFile = rememberFilePickerLauncher(selection = viewModel::beginToolbarUpload) { owner, path ->
        when {
            path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadToolbarFile(owner, path)
        }
    }
    val pickFileForFinder = rememberFilePickerLauncher(selection = viewModel::beginFileUploadSelection) { selected, path ->
        when {
            path == FILE_PICKER_UNAVAILABLE -> viewModel.notifyFilePickerUnavailable()
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadSelectedFile(selected, path)
        }
    }
    var folderSelection by remember(viewModel) {
        mutableStateOf<SessionFinderController.FolderUploadSelection?>(null)
    }
    val pickFolderForFinder = rememberFolderPickerLauncher { path ->
        val selected = folderSelection
        folderSelection = null
        if (path != null && selected != null) viewModel.uploadSelectedFolder(selected, path)
    }
    val chooseFolderForFinder: () -> Unit = {
        viewModel.beginFolderUploadSelection()?.let { selected ->
            folderSelection = selected
            pickFolderForFinder()
        }
    }
    val pickImage = rememberImagePickerLauncher(selection = viewModel::beginToolbarUpload) { owner, path ->
        when {
            path == FILE_STAGING_FAILED -> viewModel.notifyFileStagingFailed()
            path.isNotBlank() -> viewModel.uploadToolbarFile(owner, path)
        }
    }
    return remember(pickFile, pickFileForFinder, chooseFolderForFinder, pickImage) {
        SessionPickerLaunchers(
            pickFile = pickFile,
            pickFileForFinder = pickFileForFinder,
            chooseFolderForFinder = chooseFolderForFinder,
            pickImage = pickImage,
        )
    }
}

@Composable
internal fun SessionVisibilityEffects(viewModel: SessionViewModel, privacyLocked: Boolean) {
    var appForeground by remember { mutableStateOf(true) }
    ObserveSessionStreamBackground(
        onBackground = {
            appForeground = false
            viewModel.onSessionBackground()
        },
        onForeground = { appForeground = true },
    )
    LaunchedEffect(privacyLocked, appForeground) {
        if (privacyLocked || !appForeground) {
            viewModel.onSessionBackground()
        } else {
            viewModel.onSessionForeground()
        }
    }
}

@Composable
internal fun TrackSessionSurfaces(
    hostId: String,
    input: SessionInputState,
    display: SessionDisplayState,
    transfers: SessionTransferState,
) {
    TrackInteractionSurface(
        surface = "screen.session",
        attrs = mapOf("host_id" to hostId),
    )
    if (input.keyboardSheetVisible) TrackInteractionSurface(surface = "sheet.remote_keyboard")
    if (input.touchBarSheetVisible) TrackInteractionSurface(surface = "sheet.touch_bar")
    if (transfers.finderVisible) TrackInteractionSurface(surface = "sheet.remote_finder")
    if (display.viewportPresetBarVisible) TrackInteractionSurface(surface = "bar.viewport_presets")
}

@Composable
internal fun SessionWindowEffects(
    windowHost: SessionWindowHost,
    viewportPreset: ViewportPreset,
    connected: Boolean,
    pictureSize: IntSize?,
) {
    KeepSessionScreenAwake(connected)
    ObserveSessionWindow(
        connected = connected,
        appLockRequired = LocalAppPrivacyLockEnabled.current,
        pictureSize = pictureSize,
    )
    LaunchedEffect(viewportPreset) { windowHost.applyPreset(viewportPreset) }
    DisposableEffect(Unit) { onDispose { windowHost.resetToDefault() } }
}

/** Hold the update lease for the lifetime of the connection, including reconnects. */
@Composable
internal fun SessionConnectionEffects(
    hostId: String,
    companionMode: Boolean,
    launchCredential: SessionLaunchCredential?,
    onLaunchCredentialConsumed: () -> Unit,
    onDisconnect: () -> Unit,
    viewModel: SessionViewModel,
    snackbarHostState: SnackbarHostState,
) {
    val updateBusyMessage = stringResource(Res.string.screens_finish_the_update_in_lumina_before)
    DisposableEffect(hostId) { onDispose(viewModel::close) }
    LaunchedEffect(hostId) {
        val updateLease = acquireUpdateSession()
        if (updateLease == null) {
            snackbarHostState.showSnackbar(updateBusyMessage)
            onDisconnect()
            return@LaunchedEffect
        }
        try {
            viewModel.connect(hostId = hostId, companionMode = companionMode, launchCredential = launchCredential)
            onLaunchCredentialConsumed()
            awaitCancellation()
        } finally {
            updateLease.close()
        }
    }
}

@Composable
internal fun SessionEventEffects(
    viewModel: SessionViewModel,
    snackbarHostState: SnackbarHostState,
    onDisconnect: () -> Unit,
    exitRequested: Boolean,
    onExitRequestHandled: () -> Unit,
) {
    val snackbarScope = rememberCoroutineScope()
    LaunchedEffect(viewModel) {
        viewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is SessionSideEffect.Disconnected -> onDisconnect()
                is SessionSideEffect.ShowToast -> {
                    snackbarScope.launch {
                        snackbarHostState.currentSnackbarData?.dismiss()
                        snackbarHostState.showSnackbar(effect.message.resolve())
                    }
                }
            }
        }
    }

    LaunchedEffect(exitRequested) {
        if (exitRequested) {
            onExitRequestHandled()
            viewModel.disconnect()
        }
    }
}
