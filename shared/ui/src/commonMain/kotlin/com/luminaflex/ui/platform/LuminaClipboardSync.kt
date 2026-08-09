package com.luminaflex.ui.platform

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/** Polls the local clipboard and emits when text or image content changes. */
fun observeLocalClipboardChanges(intervalMs: Long = 1_000L): Flow<ClipboardContent> = flow {
    var lastText: String? = null
    var lastImageHash: Int? = null
    while (currentCoroutineContext().isActive) {
        when (val content = readClipboardContent()) {
            is ClipboardContent.Text -> {
                val current = content.value.trim()
                if (current.isNotEmpty() && current != lastText) {
                    lastText = current
                    lastImageHash = null
                    emit(content)
                }
            }
            is ClipboardContent.Image -> {
                val hash = content.bytes.contentHashCode()
                if (hash != lastImageHash) {
                    lastImageHash = hash
                    lastText = null
                    emit(content)
                }
            }
            null -> Unit
        }
        delay(intervalMs)
    }
}
