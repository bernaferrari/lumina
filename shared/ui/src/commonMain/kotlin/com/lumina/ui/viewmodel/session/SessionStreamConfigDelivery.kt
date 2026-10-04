package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.DeniedProtocolOperation
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal data class SessionStreamConfig(
    val maxWidth: Int,
    val maxHeight: Int,
    val bitrateKbps: Int,
    val maxFps: Int,
    val colorSpace: String,
)

/**
 * Delivers the latest desired picture configuration to one connected session.
 * collectLatest cancels an obsolete wait and joins any already-entered send
 * before starting its replacement. Equal configurations never restart delivery.
 * Transient failures retry with capped backoff until delivered or retired;
 * explicit refusals stop. Retirement is nonblocking and cannot be undone.
 */
internal class SessionStreamConfigDelivery(
    scope: CoroutineScope,
    private val engine: ProtocolEngine,
    private val isCurrentSession: () -> Boolean,
    private val isPaused: () -> Boolean = { false },
) {
    private sealed interface Desired {
        data class Active(val config: SessionStreamConfig?) : Desired
        data object Retired : Desired
    }

    private val generation = engine.sessionGeneration
    private val desired = MutableStateFlow<Desired>(Desired.Active(null))
    private val worker = scope.launch {
        desired.collectLatest { request ->
            val active = request as? Desired.Active ?: return@collectLatest
            val config = active.config ?: return@collectLatest
            deliver(active, config)
        }
    }

    fun request(config: SessionStreamConfig) {
        desired.update { if (it == Desired.Retired) it else Desired.Active(config) }
    }

    fun retire() {
        desired.value = Desired.Retired
        worker.cancel()
    }

    private fun ownsSession(): Boolean = desired.value != Desired.Retired &&
        isCurrentSession() &&
        engine.isConnected &&
        engine.sessionGeneration == generation

    private suspend fun deliver(request: Desired.Active, config: SessionStreamConfig) {
        var retryDelayMs = INITIAL_RETRY_DELAY_MS
        while (ownsSession() && desired.value == request) {
            currentCoroutineContext().ensureActive()
            // Keep a comparison's picture settings fixed, including retries that
            // were pending before its metrics suppression began.
            if (isPaused()) {
                delay(INITIAL_RETRY_DELAY_MS)
                continue
            }
            val result = try {
                engine.sendStreamConfig(config.maxWidth, config.maxHeight, config.bitrateKbps, config.maxFps, config.colorSpace)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Result.failure(error)
            }
            // A platform call may finish after cancellation. Its result cannot
            // re-arm a superseded request or a retired/replaced session.
            currentCoroutineContext().ensureActive()
            if (!ownsSession() || desired.value != request) return
            val error = result.exceptionOrNull() ?: return
            if (error is CancellationException) throw error
            if (!isTransient(error)) return
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_DELAY_MS)
        }
    }

    private fun isTransient(error: Throwable): Boolean {
        if (error is UnsupportedOperationException || error is DeniedProtocolOperation) return false
        return when (RustBridgeErrorMapping.classify(error)) {
            ConnectionFailureKind.Timeout,
            ConnectionFailureKind.Transient,
            ConnectionFailureKind.Refused,
            ConnectionFailureKind.Unreachable,
            ConnectionFailureKind.Relay,
            -> true
            else -> false
        }
    }

    private companion object {
        const val INITIAL_RETRY_DELAY_MS = 500L
        const val MAX_RETRY_DELAY_MS = 8_000L
    }
}
