@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_open_save_return_to_lumina
import com.lumina.ui.res.pio_return_to_lumina_try_save_again
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.Foundation.NSHomeDirectory
import platform.Foundation.NSURL
import platform.UIKit.UIApplication
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UIKit.UISceneActivationStateForegroundActive
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.UIKit.UIWindowScene
import platform.darwin.NSObject
import kotlin.coroutines.resume

internal actual fun canExportReceivedFile(): Boolean = true
internal actual fun receivedExportDirectory(): String = "${NSHomeDirectory()}/Library/Caches/Lumina/received-exports"

// UIKit delegates are weak; this single active lease retains both picker and delegate until completion.
private class ExportPresentation(val picker: UIDocumentPickerViewController, val delegate: UIDocumentPickerDelegateProtocol)
private var activePresentation: ExportPresentation? = null

// One owned main-thread scope for picker completions, instead of an orphan scope per callback.
private val exportScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

internal actual suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome> =
    receivedFileExportPresentation(uiText(Res.string.pio_couldn_t_open_save_return_to_lumina)) {
        validateReceivedExport(file)
        withContext(Dispatchers.Main) {
            requireReceivedExportPresentationAvailable(activePresentation == null)
            val presenter = currentPresenter() ?: throw ReceivedFileExportFailure(uiText(Res.string.pio_return_to_lumina_try_save_again))
            val picker =
                UIDocumentPickerViewController(
                    forExportingURLs = listOf(NSURL.fileURLWithPath(file.path.toString())),
                    asCopy = true,
                )
            beginReceivedExportReading(file)
            // Recheck after the suspending lease acquisition before reserving the strong delegate holder.
            if (activePresentation != null) {
                finishReceivedExportReading(file)
                requireReceivedExportPresentationAvailable(false)
            }
            suspendCancellableCoroutine { continuation ->
                lateinit var presentation: ExportPresentation
                var finished = false
                fun finish(outcome: ReceivedFileExportOutcome) {
                    if (finished) return
                    finished = true
                    if (activePresentation === presentation) activePresentation = null
                    exportScope.launch {
                        finishReceivedExportReading(file)
                        if (continuation.isActive) continuation.resume(Result.success(outcome))
                    }
                }
                val delegate = object : NSObject(), UIDocumentPickerDelegateProtocol {
                    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
                        finish(
                            if (didPickDocumentsAtURLs.isEmpty()) ReceivedFileExportOutcome.Cancelled else ReceivedFileExportOutcome.Saved,
                        )
                    }
                    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) {
                        finish(ReceivedFileExportOutcome.Cancelled)
                    }
                }
                presentation = ExportPresentation(picker, delegate)
                activePresentation = presentation
                picker.delegate = delegate
                continuation.invokeOnCancellation {
                    // This dismisses only our exact picker, never a replacement presentation.
                    exportScope.launch {
                        if (activePresentation === presentation) {
                            activePresentation = null
                            finished = true
                            picker.dismissViewControllerAnimated(true, completion = {
                                exportScope.launch { finishReceivedExportReading(file) }
                            })
                        }
                    }
                }
                try {
                    if (continuation.isActive) presenter.presentViewController(picker, animated = true, completion = null)
                } catch (failure: Exception) {
                    finished = true
                    if (activePresentation === presentation) activePresentation = null
                    exportScope.launch {
                        finishReceivedExportReading(file)
                        if (continuation.isActive) {
                            continuation.resume(
                                Result.failure(
                                    ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_open_save_return_to_lumina), failure),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

private fun currentPresenter(): UIViewController? {
    val scene = UIApplication.sharedApplication.connectedScenes.filterIsInstance<UIWindowScene>()
        .firstOrNull { it.activationState == UISceneActivationStateForegroundActive } ?: return null
    var presenter = scene.windows.filterIsInstance<UIWindow>().firstOrNull { it.isKeyWindow() }?.rootViewController ?: return null
    while (true) {
        val next = presenter.presentedViewController ?: break
        presenter = next
    }
    return presenter.takeIf { it.view.window != null && !it.isBeingDismissed() }
}
