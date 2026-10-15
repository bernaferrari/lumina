package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.launch

/** FileKit + Okio staging for sending files/photos to the remote host. */
@Composable
fun rememberFilePickerLauncher(onFilePicked: (String) -> Unit): () -> Unit =
    rememberFilePickerLauncher(selection = { Unit }) { _, path -> onFilePicked(path) }

/** A selected source stays bound to the intent captured before its dialog opened. */
@Composable
fun <T : Any> rememberFilePickerLauncher(selection: () -> T?, onFilePicked: (T, String) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val select by rememberUpdatedState(selection)
    val deliver by rememberUpdatedState(onFilePicked)
    var pending by remember { mutableStateOf<T?>(null) }
    val picker = rememberFilePickerLauncher(
        type = luminaFilePickerType(),
        dialogSettings = FileKitDialogSettings.createDefault(),
    ) { file ->
        // Capture before staging suspends. Another picker may finish while this
        // source is being copied, without replacing this source's destination.
        val selected = pending
        pending = null
        if (file != null && selected != null) {
            scope.launch {
                stagePlatformFileForTransfer(file).fold(
                    onSuccess = { deliver(selected, it) },
                    onFailure = { deliver(selected, FILE_STAGING_FAILED) },
                )
            }
        }
    }
    return remember(picker) {
        launch@{
            if (pending != null) return@launch
            val selected = select() ?: return@launch
            pending = selected
            picker.launch()
        }
    }
}

/** Gallery/image picker that feeds the same staged upload pipeline as file transfer. */
@Composable
fun rememberImagePickerLauncher(onImagePicked: (String) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val picker =
        rememberFilePickerLauncher(
            type = io.github.vinceglb.filekit.dialogs.FileKitType.Image,
            dialogSettings = FileKitDialogSettings.createDefault(),
        ) { file ->
            if (file == null) return@rememberFilePickerLauncher
            scope.launch {
                stagePlatformFileForTransfer(file).fold(
                    onSuccess = onImagePicked,
                    onFailure = { onImagePicked(FILE_STAGING_FAILED) },
                )
            }
        }
    return remember(picker) { { picker.launch() } }
}
