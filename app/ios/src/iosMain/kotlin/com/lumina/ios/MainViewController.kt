package com.lumina.ios

import androidx.compose.ui.window.ComposeUIViewController
import com.lumina.ui.LuminaApp
import com.lumina.ui.di.startLuminaKoin

private var koinStarted = false

private fun ensureKoin() {
    if (!koinStarted) {
        startLuminaKoin()
        koinStarted = true
    }
}

@Suppress("ktlint:standard:function-naming")
fun MainViewController() = ComposeUIViewController {
    ensureKoin()
    LuminaApp()
}
