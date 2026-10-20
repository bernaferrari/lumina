package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_send_folder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

@Composable
internal actual fun rememberFolderPickerLauncher(onFolderPicked: (String?) -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    val callback = rememberUpdatedState(onFolderPicked)
    val title = rememberUpdatedState(stringResource(Res.string.pio_send_folder))
    return {
        scope.launch {
            val path = try {
                chooseLocalFolder(title.value)?.toString()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            callback.value(path)
        }
    }
}
