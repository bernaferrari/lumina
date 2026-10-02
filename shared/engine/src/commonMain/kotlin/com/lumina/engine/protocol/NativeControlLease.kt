package com.lumina.engine.protocol

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeSource

/**
 * One connection's control ownership. Viewing does not acquire anything. The first
 * mutation waits for host confirmation, then renewal also covers held keys with
 * no subsequent input. Disconnect closes this owner before retiring the bridge.
 */
internal class NativeControlLease(
    private val isCurrent: () -> Boolean,
    private val request: suspend (DesktopCompanionAction) -> Unit,
    private val onFirstControl: () -> Unit = {},
    private val nowMillis: () -> Long = monotonicClock(),
    private val renewalDelay: suspend () -> Unit = { delay(RENEW_MILLIS) },
) {
    private val mutex = Mutex()
    private val lifecycleLock = QualityLock()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var closed = false
    private var confirmedAt: Long? = null
    private var firstControl = true
    private var failure: Throwable? = null
    private var retryAfter = 0L
    private var renewal: Job? = null

    suspend fun ensure(): Unit = mutex.withLock {
        requireCurrent()
        val now = nowMillis()
        failure?.let { if (now < retryAfter) throw it }
        val confirmed = confirmedAt
        if (confirmed != null && now - confirmed < RENEW_MILLIS) return@withLock
        try {
            if (confirmed == null || now - confirmed >= TTL_MILLIS - RENEW_MILLIS) {
                request(DesktopCompanionAction("control_lease_acquire", TTL_TARGET))
                requireCurrent()
                // Acquire may acknowledge an already-owned lease after a lost response.
                // Renew establishes a full TTL rather than guessing its remaining time.
            }
            request(DesktopCompanionAction("control_lease_renew", TTL_TARGET))
            requireCurrent()
            if (nowMillis() - now >= TTL_MILLIS - RENEW_MILLIS) {
                throw UnavailableProtocolOperation("Control confirmation took too long. Try again.")
            }
            confirmedAt = now
            failure = null
            if (firstControl) {
                onFirstControl()
                firstControl = false
            }
            if (renewal?.isActive != true) {
                renewal = scope.launch {
                    while (true) {
                        renewalDelay()
                        try {
                            ensure()
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            // Stop after a failed renewal. The next user mutation retries,
                            // with the same bounded backoff used by concurrent inputs.
                            break
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            confirmedAt = null
            renewal?.cancel()
            renewal = null
            if (error !is CancellationException) {
                failure = error
                retryAfter = nowMillis() + RETRY_MILLIS
            }
            throw error
        }
    }

    fun close() {
        lifecycleLock.withLock { closed = true }
        scope.cancel()
        // The authenticated host releases this session's lease on transport close.
    }

    private fun requireCurrent() {
        if (lifecycleLock.withLock { closed } || !isCurrent()) {
            throw UnavailableProtocolOperation("The session connection is unavailable.")
        }
    }

    companion object {
        private const val TTL_MILLIS = 30_000L
        private const val RENEW_MILLIS = 10_000L
        private const val RETRY_MILLIS = 1000L
        private const val TTL_TARGET = "{\"ttl_millis\":30000}"

        private fun monotonicClock(): () -> Long {
            val origin = TimeSource.Monotonic.markNow()
            return { origin.elapsedNow().inWholeMilliseconds }
        }
    }
}
