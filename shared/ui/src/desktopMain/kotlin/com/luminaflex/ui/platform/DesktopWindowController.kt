package com.luminaflex.ui.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.awt.Frame
import java.awt.Window

/** Desktop main window visibility and focus (hide-to-tray). */
object DesktopWindowController {
    var isWindowVisible by mutableStateOf(true)
    private var window: Window? = null

    fun attach(window: Window) {
        this.window = window
    }

    fun detach() {
        window = null
    }

    fun showAndFocus() {
        isWindowVisible = true
        window?.let { w ->
            w.isVisible = true
            (w as? Frame)?.extendedState = Frame.NORMAL
            w.toFront()
            w.requestFocus()
        }
    }

    fun hideToTray() {
        isWindowVisible = false
        window?.isVisible = false
    }
}
