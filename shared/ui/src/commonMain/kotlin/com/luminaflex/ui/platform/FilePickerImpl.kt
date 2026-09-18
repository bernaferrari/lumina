package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import io.github.vinceglb.filekit.dialogs.FileKitDialogSettings
import io.github.vinceglb.filekit.dialogs.compose.rememberFilePickerLauncher
import kotlinx.coroutines.launch

/** FileKit + Okio staging for sending files/photos to the remote host. */
@Composable
fun rememberFilePickerLauncher(onFilePicked: (String) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val picker =
        rememberFilePickerLauncher(
            type = luminaFilePickerType(),
            dialogSettings = FileKitDialogSettings.createDefault(),
        ) { file ->
            if (file == null) return@rememberFilePickerLauncher
            scope.launch {
                stagePlatformFileForTransfer(file).fold(
                    onSuccess = onFilePicked,
                    onFailure = { onFilePicked(FILE_STAGING_FAILED) },
                )
            }
        }
    return remember(picker) { { picker.launch() } }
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
