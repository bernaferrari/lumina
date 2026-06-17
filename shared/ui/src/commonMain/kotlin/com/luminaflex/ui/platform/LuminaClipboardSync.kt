package com.luminaflex.ui.platform

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/** Polls the local clipboard and emits when the text content changes. */
fun observeLocalClipboardChanges(intervalMs: Long = 1_000L): Flow<String> = flow {
    var lastSeen: String? = null
    while (currentCoroutineContext().isActive) {
        val current = readClipboardText()?.trim()?.takeIf { it.isNotEmpty() }
        if (current != null && current != lastSeen) {
            lastSeen = current
            emit(current)
        }
        delay(intervalMs)
    }
}