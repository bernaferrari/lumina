package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.interop.LocalUIViewController
import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okio.Path.Companion.toPath
import platform.Foundation.NSFileManager
import platform.Foundation.NSItemProvider
import platform.Foundation.NSURL
import platform.UIKit.UIDropInteraction
import platform.UIKit.UIDropInteractionDelegateProtocol
import platform.UIKit.UIDropSessionProtocol
import platform.darwin.NSObject
import kotlin.coroutines.resume

@OptIn(ExperimentalForeignApi::class)
@Composable
actual fun rememberSessionFileDropModifier(
    enabled: Boolean,
    onFilesDropped: (List<String>) -> Unit,
): Modifier {
    val controller = LocalUIViewController.current
    val scope = rememberCoroutineScope()
    val onDrop = rememberUpdatedState(onFilesDropped)
    val delegate = remember(scope) { IosDropDelegate(scope) { onDrop.value(it) } }

    DisposableEffect(enabled, controller, delegate) {
        if (!enabled) return@DisposableEffect onDispose {}
        val interaction = UIDropInteraction(delegate = delegate)
        controller.view.addInteraction(interaction)
        onDispose {
            controller.view.removeInteraction(interaction)
        }
    }
    return Modifier
}

@OptIn(ExperimentalForeignApi::class)
private class IosDropDelegate(
    private val scope: CoroutineScope,
    private val onFilesDropped: (List<String>) -> Unit,
) : NSObject(), UIDropInteractionDelegateProtocol {
    override fun dropInteraction(
        interaction: UIDropInteraction,
        canHandleSession: UIDropSessionProtocol,
    ): Boolean =
        canHandleSession.items.any { item ->
            item.itemProvider.hasItemConformingToTypeIdentifier("public.file-url")
        }

    override fun dropInteraction(
        interaction: UIDropInteraction,
        performDrop: UIDropSessionProtocol,
    ) {
        scope.launch {
            val paths = buildList {
                for (item in performDrop.items) {
                    stageIosDropItem(item.itemProvider).onSuccess { add(it) }
                }
            }
            if (paths.isNotEmpty()) {
                onFilesDropped(paths)
            }
        }
    }
}

@OptIn(ExperimentalForeignApi::class)
private suspend fun stageIosDropItem(provider: NSItemProvider): Result<String> =
    suspendCancellableCoroutine { cont ->
        provider.loadItemForTypeIdentifier("public.file-url", null) { item, error ->
            when {
                error != null ->
                    cont.resume(Result.failure(Exception(error.localizedDescription)))
                item !is NSURL ->
                    cont.resume(Result.failure(IllegalStateException("Dropped item wasn't a file URL")))
                else ->
                    cont.resume(stageIosFileUrl(item))
            }
        }
    }

@OptIn(ExperimentalForeignApi::class)
private fun stageIosFileUrl(url: NSURL): Result<String> = runCatching {
    val sourcePath = url.path ?: error("Dropped file has no path")
    val fileName = url.lastPathComponent ?: sourcePath.substringAfterLast('/')
    val stagingDir = resolveUploadStagingDirectory().toPath()
    val safeName = LuminaOkio.sanitizeFileName(fileName)
    val target = stagingDir / "lumina_drop_$safeName"
    LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
    NSFileManager.defaultManager.copyItemAtPath(sourcePath, target.toString(), null)
    target.toString()
}