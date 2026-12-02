package com.lumina.ui.platform

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive

/** Polls the local clipboard and emits when text or image content changes. */
internal fun observeLocalClipboardChanges(
    intervalMs: Long = 1_000L,
    permitted: () -> Boolean = { true },
    read: (suspend () -> ClipboardContent?)? = null,
): Flow<ClipboardContent> = flow {
    val poll = read ?: createClipboardPollReader()
    var lastText: String? = null
    var lastImage: ClipboardImageIdentity? = null
    while (currentCoroutineContext().isActive) {
        val content = try {
            if (permitted()) poll() else null
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null // a busy clipboard/unsupported image must not kill synchronization
        }
        when (content) {
            is ClipboardContent.Text -> {
                val current = content.value
                if (current.isNotEmpty() && current != lastText) {
                    lastText = current
                    lastImage = null
                    emit(content)
                }
            }
            is ClipboardContent.Image -> {
                if (lastImage?.matches(content.bytes, content.mimeType) != true) {
                    lastImage = ClipboardImageIdentity(content.bytes, content.mimeType)
                    lastText = null
                    emit(content)
                }
            }
            null -> Unit
        }
        delay(intervalMs)
    }
}
