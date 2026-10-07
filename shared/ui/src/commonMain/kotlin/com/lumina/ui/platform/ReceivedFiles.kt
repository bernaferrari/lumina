package com.lumina.ui.platform

/** Directory reveal is desktop-only; phones require an explicit file export flow. */
expect fun canRevealReceivedFiles(): Boolean

/** Opens only the engine's configured receive directory, never a remote-selected file. */
expect suspend fun showReceivedFiles(): Result<Unit>
