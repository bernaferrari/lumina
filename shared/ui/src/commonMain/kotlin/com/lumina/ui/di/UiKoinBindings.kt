package com.lumina.ui.di

import com.lumina.domain.logging.LuminaLog
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.annotation.Named
import org.koin.core.annotation.Single

/** Last-resort handler so a failed fire-and-forget launch can't kill the process. */
private val mainCoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    LuminaLog.error("UiKoinBindings", "Uncaught coroutine failure on Main scope", throwable)
}

@Single
@Named("main")
fun provideMainCoroutineScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + mainCoroutineExceptionHandler)

/** One process-wide history; factories for individual network sessions share its receipt/Save ownership. */
@Single
fun provideReceivedFilesHistory(@Named("main") scope: CoroutineScope): com.lumina.ui.platform.ReceivedFilesHistory =
    com.lumina.ui.platform.createReceivedFilesHistory(scope)
