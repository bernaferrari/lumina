package com.lumina.engine.sunshine

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/**
 * Read-only Sunshine discovery. It does not pair, authenticate, mutate host state, or stream.
 */
class SunshineProbe(client: HttpClient? = null) {
    private val ownsClient = client == null
    private val client = client ?: sunshineHttpClient()
    suspend fun probe(endpoint: SunshineEndpoint): Result<SunshineServerInfo> {
        if (!isSafeSunshineHost(endpoint.host)) {
            return Result.failure(SunshineProbeError.InvalidEndpoint("unsafe Sunshine host").asException())
        }
        return try {
            withTimeout(REQUEST_TIMEOUT_MS) {
                client.prepareGet(endpoint.httpUrl()) {
                    header("X-GS-Version", "7.1")
                }.execute { response ->
                    if (response.status != HttpStatusCode.OK) {
                        return@execute Result.failure(
                            SunshineProbeError.HttpFailure("Sunshine returned ${response.status.value}").asException(),
                        )
                    }
                    response.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { length ->
                        if (length > MAX_SERVERINFO_BYTES) {
                            return@execute Result.failure(
                                SunshineProbeError.InvalidResponse("serverinfo response is too large").asException(),
                            )
                        }
                    }
                    val body = readBounded(response.bodyAsChannel())
                    parseSunshineServerInfo(body).fold(
                        onSuccess = { Result.success(it) },
                        onFailure = { Result.failure(SunshineProbeError.InvalidResponse(it.message ?: "invalid XML").asException()) },
                    )
                }
            }
        } catch (error: TimeoutCancellationException) {
            Result.failure(SunshineProbeError.HttpFailure("Sunshine request timed out").asException())
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Result.failure(SunshineProbeError.HttpFailure(error.message ?: "Sunshine request failed").asException())
        }
    }

    fun close() {
        if (ownsClient) client.close()
    }

    private fun SunshineProbeError.asException() = SunshineProbeException(this)

    companion object {
        const val REQUEST_TIMEOUT_MS = 2_000L
    }
}

class SunshineProbeException(val error: SunshineProbeError) : Exception(error.userMessage())

private fun SunshineProbeError.userMessage(): String = when (this) {
    is SunshineProbeError.InvalidEndpoint -> message
    is SunshineProbeError.HttpFailure -> message
    is SunshineProbeError.InvalidResponse -> message
}

private suspend fun readBounded(channel: io.ktor.utils.io.ByteReadChannel): String {
    val bytes = ByteArray(MAX_SERVERINFO_BYTES)
    val buffer = ByteArray(8 * 1024)
    var total = 0
    while (!channel.isClosedForRead) {
        val count = channel.readAvailable(buffer, 0, buffer.size)
        if (count < 0) break
        if (total + count > MAX_SERVERINFO_BYTES) throw IllegalArgumentException("serverinfo response is too large")
        buffer.copyInto(bytes, total, 0, count)
        total += count
    }
    return bytes.decodeToString(0, total)
}
