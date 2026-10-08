package com.lumina.ui.platform

/**
 * Desktop renders the phone layout when asked, so phone screens can be developed with
 * hot reload (`-Dlumina.touchPreview=true`) and rendered faithfully in tests.
 */
internal var desktopTouchPreview: Boolean = System.getProperty("lumina.touchPreview") == "true"

actual val prefersOnScreenKeyboard: Boolean
    get() = desktopTouchPreview
