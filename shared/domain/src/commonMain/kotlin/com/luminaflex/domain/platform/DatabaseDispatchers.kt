package com.luminaflex.domain.platform

import kotlinx.coroutines.CoroutineDispatcher

/** SqlDelight driver dispatcher — JVM uses IO; Native targets use Default. */
internal expect val luminaDbDispatcher: CoroutineDispatcher
