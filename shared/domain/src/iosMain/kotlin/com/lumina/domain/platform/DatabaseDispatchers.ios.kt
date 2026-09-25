package com.lumina.domain.platform

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val luminaDbDispatcher: CoroutineDispatcher = Dispatchers.Default
