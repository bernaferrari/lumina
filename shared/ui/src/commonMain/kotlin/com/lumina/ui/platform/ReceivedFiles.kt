package com.lumina.ui.platform

import com.lumina.ui.text.UiText

/** Directory reveal is desktop-only; phones require an explicit file export flow. */
expect fun canRevealReceivedFiles(): Boolean

/** Opens only the engine's configured receive directory, never a remote-selected file. */
expect suspend fun showReceivedFiles(): Result<Unit>

/** Why [showReceivedFiles] failed, as copy for the user. */
class ReceivedFilesRevealFailure(val text: UiText, cause: Throwable? = null) : IllegalStateException(text.toString(), cause)
