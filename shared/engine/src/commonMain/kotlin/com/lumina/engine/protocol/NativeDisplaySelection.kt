package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class DisplaySelectionOutcome {
    Changed,
    PicturePending,
}

internal suspend fun selectNativeDisplay(
    presentedFrames: StateFlow<Long?>,
    isCurrent: () -> Boolean,
    request: () -> Long,
): Result<DisplaySelectionOutcome> = try {
    val publishedFrame = withContext(Dispatchers.IO) {
        check(isCurrent()) { "The viewer session ended before the display could switch." }
        request()
    }
    val presented = publishedFrame > 0L &&
        withTimeoutOrNull(2_500) {
            presentedFrames.first { timestamp -> timestamp != null && timestamp >= publishedFrame }
        } != null
    check(isCurrent()) { "The viewer session ended before the display could switch." }
    Result.success(if (presented) DisplaySelectionOutcome.Changed else DisplaySelectionOutcome.PicturePending)
} catch (error: CancellationException) {
    throw error
} catch (error: Exception) {
    Result.failure(error)
}
