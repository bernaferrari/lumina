package com.lumina.connectivity.relay

import com.lumina.domain.connectivity.ConnectionRetryHint
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.io.IOException
import kotlinx.serialization.json.Json

/**
 * The relay rejected our credentials (401/403-level responses): the stored
 * device password/token is wrong or revoked, and retrying needs fresh ones.
 */
class RelayAuthException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause),
    ConnectionRetryHint {
    override val retryable: Boolean = false
}

/**
 * The relay itself failed the request (5xx, or another 4xx it refuses to serve);
 * the failure is relay-side, so retrying with different credentials cannot help.
 */
class RelayServerException(message: String, cause: Throwable? = null, val statusCode: Int? = null) :
    IllegalStateException(message, cause),
    ConnectionRetryHint {
    override val retryable: Boolean = statusCode == 408 || statusCode == 429 || statusCode in 500..599
}

/**
 * The relay could not be reached at all (transport, DNS, or timeout): the
 * network path to it is broken.
 */
class RelayConnectivityException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause),
    ConnectionRetryHint {
    override val retryable: Boolean = true
}

/**
 * Shared HTTP client for relay REST calls.
 *
 * Production defaults: connect 5s, request 20s, socket 20s. Without timeouts a
 * half-open TCP connection can hang bootstrap/connect forever.
 *
 * `expectSuccess = true` makes Ktor throw its typed
 * [ClientRequestException]/[io.ktor.client.plugins.ServerResponseException] for
 * non-2xx responses instead of handing the error body to the deserializer, so
 * [relayServiceCall] can map every failure once, at the boundary, into the
 * typed relay failure classes above. [engine] is `null` in production; desktop
 * tests inject a Ktor mock engine to drive the mapping deterministically.
 */
internal fun relayHttpClient(engine: HttpClientEngine? = null): HttpClient = if (engine == null) {
    HttpClient { relayDefaults() }
} else {
    HttpClient(engine) { relayDefaults() }
}

private fun HttpClientConfig<*>.relayDefaults() {
    expectSuccess = true
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true })
    }
    install(HttpTimeout) {
        connectTimeoutMillis = 5_000
        requestTimeoutMillis = 20_000
        socketTimeoutMillis = 20_000
    }
}

/**
 * Runs one relay REST call and maps any failure onto the typed relay failure
 * classes ([RelayAuthException], [RelayServerException],
 * [RelayConnectivityException]) so callers — connect, presence, watcher,
 * bootstrap — can branch on the failure class instead of raw Ktor exceptions.
 * [CancellationException] and already-mapped failures pass through untouched.
 */
internal suspend fun <T> relayServiceCall(operation: String, block: suspend () -> T): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: RelayAuthException) {
    throw failure
} catch (failure: RelayServerException) {
    throw failure
} catch (failure: RelayConnectivityException) {
    throw failure
} catch (failure: Throwable) {
    throw failure.toRelayServiceException(operation)
}

/**
 * Maps a raw Ktor/transport failure from a relay call onto the typed failure
 * classes. Unknown exceptions (for example a deserialization fault on a
 * successful response) pass through unchanged — the mapping never invents a
 * cause the caller did not actually have.
 */
internal fun Throwable.toRelayServiceException(operation: String): Exception = when (this) {
    is ClientRequestException -> when (response.status.value) {
        401, 403 -> RelayAuthException("Relay rejected the credentials for $operation (HTTP ${response.status.value}).", this)
        else -> RelayServerException("Relay refused $operation (HTTP ${response.status.value}).", this, response.status.value)
    }
    is ResponseException -> RelayServerException("Relay failed $operation (HTTP ${response.status.value}).", this, response.status.value)
    is HttpRequestTimeoutException -> RelayConnectivityException("Relay timed out during $operation.", this)
    is IOException -> RelayConnectivityException("Relay unreachable during $operation.", this)
    else -> this as? Exception ?: IllegalStateException("Relay $operation failed.", this)
}
