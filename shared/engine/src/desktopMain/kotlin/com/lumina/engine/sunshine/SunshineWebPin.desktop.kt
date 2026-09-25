package com.lumina.engine.sunshine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLParameters
import javax.net.ssl.X509TrustManager

internal actual suspend fun sunshinePostPin(
    host: String,
    username: String,
    password: String,
    pin: String,
    deviceName: String,
): Result<Unit> = withContext(Dispatchers.IO) {
    runCatching {
        // Sunshine's web page is self-signed; trust it for this single request only.
        val trustSelfSigned = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustSelfSigned), SecureRandom()) }
        val client = HttpClient.newBuilder()
            .sslContext(ssl)
            .sslParameters(SSLParameters().apply { endpointIdentificationAlgorithm = null })
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
        val authority = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
        val auth = Base64.getEncoder().encodeToString("$username:$password".toByteArray())
        val request = HttpRequest.newBuilder(URI("https://$authority:47990/api/pin"))
            .timeout(Duration.ofSeconds(8))
            .header("Authorization", "Basic $auth")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(sunshinePinBody(pin, deviceName)))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        when {
            response.statusCode() == 401 -> error("Sunshine didn’t accept that username or password.")
            response.statusCode() !in 200..299 -> error("Sunshine answered ${response.statusCode()}.")
            !sunshinePinAccepted(response.body().take(4096)) -> error("Sunshine didn’t accept the PIN. Try again.")
        }
    }.recoverCatching { failure ->
        throw IllegalStateException(
            when (failure) {
                is java.net.ConnectException, is java.net.http.HttpConnectTimeoutException ->
                    "Couldn’t reach Sunshine’s page on $host (port 47990)."
                else -> failure.message ?: "Couldn’t reach Sunshine."
            },
        )
    }
}
