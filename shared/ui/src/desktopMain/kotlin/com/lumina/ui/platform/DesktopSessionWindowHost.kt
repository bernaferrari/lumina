package com.lumina.ui.platform

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowState
import com.lumina.domain.model.ViewportPreset
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetAdapter
import java.awt.dnd.DropTargetDropEvent
import java.io.File

class DesktopSessionWindowHost(
    private val windowState: WindowState,
    private val window: Window,
    defaultWidth: Dp = 1280.dp,
    defaultHeight: Dp = 800.dp,
) : SessionWindowHost {

    private val defaultSize = DpSize(defaultWidth, defaultHeight)
    private val fileListFlavor = DataFlavor(
        "application/x-java-file-list;class=java.util.List",
        "java.util.List",
    )

    override fun applyPreset(preset: ViewportPreset) {
        if (preset.isFull) {
            windowState.size = defaultSize
            return
        }
        val titleBar = 28.dp
        windowState.size = DpSize(
            width = preset.widthDp.dp,
            height = preset.heightDp.dp + titleBar,
        )
    }

    override fun resetToDefault() {
        windowState.size = defaultSize
    }

    override fun fitVideo(width: Int, height: Int, headerHeightDp: Float) {
        if (windowState.placement != WindowPlacement.Floating) return
        val screen = window.graphicsConfiguration ?: return
        val screenInsets = Toolkit.getDefaultToolkit().getScreenInsets(screen)
        val workWidth = screen.bounds.width - screenInsets.left - screenInsets.right
        val workHeight = screen.bounds.height - screenInsets.top - screenInsets.bottom
        val insets = window.insets
        val fitted = fittedVideoWindowSize(
            windowState.size.width.value,
            width,
            height,
            workWidth.toFloat(),
            workHeight.toFloat(),
            (insets.left + insets.right).toFloat(),
            (insets.top + insets.bottom).toFloat() + headerHeightDp,
        ) ?: return
        windowState.size = DpSize(fitted.first.dp, fitted.second.dp)
        val left = screen.bounds.x + screenInsets.left
        val top = screen.bounds.y + screenInsets.top
        windowState.position = WindowPosition.Absolute(
            window.x.coerceIn(left, left + workWidth - fitted.first.toInt()).dp,
            window.y.coerceIn(top, top + workHeight - fitted.second.toInt()).dp,
        )
    }

    override val supportsFullscreen: Boolean get() = true

    override val isFullscreen: Boolean get() = windowState.placement == WindowPlacement.Fullscreen

    override fun toggleFullscreen() {
        windowState.placement = if (isFullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen
    }

    override fun setFileDropHandler(enabled: Boolean, onFilesDropped: ((List<String>) -> Unit)?) {
        if (!enabled || onFilesDropped == null) {
            window.dropTarget = null
            return
        }
        window.dropTarget = DropTarget(
            window,
            object : DropTargetAdapter() {
                override fun drop(event: DropTargetDropEvent) {
                    val transferable = event.transferable
                    if (!transferable.isDataFlavorSupported(fileListFlavor)) return
                    event.acceptDrop(event.dropAction)
                    @Suppress("UNCHECKED_CAST")
                    val files = transferable.getTransferData(fileListFlavor) as? List<File>
                    files?.map { it.absolutePath }
                        ?.filter { it.isNotBlank() }
                        ?.distinct()
                        ?.takeIf { it.isNotEmpty() }
                        ?.let(onFilesDropped)
                    event.dropComplete(true)
                }
            },
        )
    }
}

internal fun fittedVideoWindowSize(
    currentWidth: Float,
    frameWidth: Int,
    frameHeight: Int,
    workWidth: Float,
    workHeight: Float,
    horizontalChrome: Float,
    verticalChrome: Float,
): Pair<Float, Float>? {
    if (frameWidth <= 0 ||
        frameHeight <= 0 ||
        !currentWidth.isFinite() ||
        currentWidth <= 0f ||
        !workWidth.isFinite() ||
        !workHeight.isFinite() ||
        !horizontalChrome.isFinite() ||
        !verticalChrome.isFinite() ||
        horizontalChrome < 0f ||
        verticalChrome < 0f ||
        workWidth <= horizontalChrome ||
        workHeight <= verticalChrome
    ) {
        return null
    }
    val ratio = frameWidth.toFloat() / frameHeight
    val pictureWidth = minOf(currentWidth, workWidth) - horizontalChrome
    if (pictureWidth <= 0f) return null
    val fittedWidth = minOf(pictureWidth, (workHeight - verticalChrome) * ratio)
    return (fittedWidth + horizontalChrome) to (fittedWidth / ratio + verticalChrome)
}
