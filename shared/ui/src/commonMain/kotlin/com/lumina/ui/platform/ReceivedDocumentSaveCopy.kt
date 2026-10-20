package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_save_was_interrupted
import com.lumina.ui.text.uiText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.concurrent.Volatile

/** The copy receives sole close ownership of both resources at entry. */
internal interface ReceivedDocumentInput {
    fun read(buffer: ByteArray): Int
    fun close()
}

internal interface ReceivedDocumentOutput {
    fun write(buffer: ByteArray, offset: Int, count: Int)
    fun flush()
    fun close()
}

/** One real write/EOF/validation/close operation, with the original 64 KiB batching. */
internal class ReceivedDocumentSaveCopy(private val onCopiedAndClosed: suspend () -> Unit = {}) {
    @Volatile
    private var copiedAndClosed = false

    suspend fun copy(
        source: ReceivedDocumentInput,
        destination: ReceivedDocumentOutput,
        size: Long,
        validateSource: suspend () -> Unit,
        onProgress: suspend (Long) -> Unit,
    ) {
        withOwnedDocumentResource(source::close) {
            withOwnedDocumentResource(destination::close) {
                // Validation is inside both ownership guards, including setup failures.
                require(size >= 0) { "Received file size is invalid." }
                val buffer = ByteArray(65_536)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    check(count.toLong() <= size - copied) { "Received file changed." }
                    destination.write(buffer, 0, count)
                    copied += count
                    if (copied < size) onProgress(copied)
                }
                check(copied == size) { "Received file is incomplete." }
                destination.flush()
                validateSource()
            }
            // Exact bytes, source validation and successful output close are known.
            // Record inline before input close, progress or dispatcher return fails.
            copiedAndClosed = true
            onCopiedAndClosed()
        }
        onProgress(size)
    }

    /** A destination locator never proves that uncertain bytes may be removed. */
    fun interruptionOutcome(failure: Exception): Result<ReceivedFileExportOutcome> = if (copiedAndClosed) {
        Result.success(ReceivedFileExportOutcome.Saved)
    } else {
        Result.failure(
            ReceivedFileExportFailure(
                uiText(Res.string.pio_save_was_interrupted),
                failure,
            ),
        )
    }
}

/** Like use(), each handed-off resource closes exactly once; cleanup keeps the cause. */
private inline fun <T> withOwnedDocumentResource(close: () -> Unit, block: () -> T): T {
    var failure: Throwable? = null
    try {
        return block()
    } catch (caught: Throwable) {
        failure = caught
        throw caught
    } finally {
        if (failure == null) {
            close()
        } else {
            try {
                close()
            } catch (closeFailure: Throwable) {
                if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            }
        }
    }
}
