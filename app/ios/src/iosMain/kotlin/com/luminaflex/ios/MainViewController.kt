package com.luminaflex.ios

import androidx.compose.ui.window.ComposeUIViewController
import com.luminaflex.ui.LuminaApp
import com.luminaflex.ui.di.startLuminaKoin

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
