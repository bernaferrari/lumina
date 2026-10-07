package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal actual fun rememberFolderPickerLauncher(onFolderPicked: (String?) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val callback = rememberUpdatedState(onFolderPicked)
    return {
        scope.launch {
            val path = try {
                chooseLocalFolder("Send folder")?.toString()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            callback.value(path)
        }
    }
}
