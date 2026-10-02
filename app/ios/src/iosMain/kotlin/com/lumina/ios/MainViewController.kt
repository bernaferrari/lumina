package com.lumina.ios

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import com.lumina.ui.LuminaApp
import com.lumina.ui.di.startLuminaKoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

private var koinStarted = false
private data class InvitationLink(val uri: String? = null, val revision: Int = 0)
private val invitationLinks = MutableStateFlow(InvitationLink())

fun openInvitation(raw: String) {
    if (raw.startsWith("lumina://connect?", ignoreCase = true)) {
        invitationLinks.update { InvitationLink(raw, it.revision + 1) }
    }
}

private fun ensureKoin() {
    if (!koinStarted) {
        startLuminaKoin()
        koinStarted = true
    }
}

@Suppress("ktlint:standard:function-naming")
fun MainViewController() = ComposeUIViewController {
    ensureKoin()
    val link by invitationLinks.collectAsState()
    LuminaApp(initialDeepLink = link.uri, deepLinkRevision = link.revision)
}
