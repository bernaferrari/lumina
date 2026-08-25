package com.luminaflex.ui.di

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.core.annotation.Named
import org.koin.core.annotation.Single

/** Last-resort handler so a failed fire-and-forget launch can't kill the process. */
private val mainCoroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
    println("Uncaught coroutine failure on Main scope: ${throwable.message ?: throwable::class.simpleName}")
}

@Single
@Named("main")
fun provideMainCoroutineScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main + mainCoroutineExceptionHandler)
