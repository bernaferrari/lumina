package com.luminaflex.connectivity.pairing

import com.luminaflex.connectivity.util.formatHostPort
import com.luminaflex.connectivity.util.parseHostPort
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.ConnectivityPath
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.domain.security.CredentialVault
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import org.koin.core.annotation.Singleton

data class PairingPreview(
    val name: String,
    val address: String,
    val certificateFingerprint: String,
    val hasCredential: Boolean,
)

@Serializable
private data class PairingPayload(
    val version: Int,
    val name: String,
    val address: String,
    val certificate: String,
    val credential: String? = null,
)

data class ParsedPairing(
    val name: String,
    val host: String,
    val port: Int,
    val certificateDer: ByteArray,
    val credential: String?,
) {
    val hostId: String get() = "cert_${CertificateFingerprint.sha256Hex(certificateDer)}"
    val address: String get() = formatHostPort(host, port)
    val fingerprint: String get() = CertificateFingerprint.sha256Hex(certificateDer)
}

@Singleton
class PairingImportCoordinator(
    private val configRepository: ConfigRepository,
    private val hostRepository: HostRepository,
    private val sessionRepository: SessionRepository,
    private val credentialVault: CredentialVault,
) {
    fun previewPairing(raw: String): Result<PairingPreview> =
        PairingImportParser.parse(raw).map { parsed ->
            PairingPreview(parsed.name, parsed.address, parsed.fingerprint, parsed.credential != null)
        }

    /** Persists only after the caller has shown [PairingPreview] and received approval. */
    suspend fun importPairing(raw: String): Result<RemoteHost> = runCatching {
        val parsed = PairingImportParser.parse(raw).getOrThrow()
        val host = RemoteHost(
            id = parsed.hostId,
            displayName = parsed.name,
            platform = Platform.LINUX,
            online = false,
            capabilities = Capability(),
            address = parsed.host,
            port = parsed.port,
            path = ConnectivityPath.PRECONNECT,
        )
        hostRepository.upsertHost(host)
        configRepository.updateConfig { config ->
            config.copy(
                security = config.security.copy(
                    trustedCertFingerprints = config.security.trustedCertFingerprints + (parsed.hostId to parsed.fingerprint),
                ),
                connectivity = config.connectivity.copy(
                    preconnectHosts = (config.connectivity.preconnectHosts + "${parsed.hostId}@${parsed.address}").distinct(),
                ),
            )
        }
        parsed.credential?.let { credentialVault.saveRelayPassword(parsed.hostId, parsed.name, it) }
        sessionRepository.saveProfile(
            ConnectionProfile(
                id = "pairing_${parsed.hostId}",
                name = parsed.name,
                hostId = parsed.hostId,
                preferredTransport = com.luminaflex.domain.model.TransportType.QUIC,
                directP2P = true,
            ),
        )
        host
    }

}

internal object PairingImportParser {
    @OptIn(ExperimentalEncodingApi::class)
    fun parse(raw: String): Result<ParsedPairing> = runCatching {
        require(raw.length in 1..16_384) { "Pairing link is too large" }
        val value = raw.trim()
        require(value.startsWith("lumina://host?", ignoreCase = true)) { "Unsupported pairing link" }
        val encoded = value.substringAfter('?', missingDelimiterValue = "")
        require(encoded.startsWith("data=") && encoded.none { it == '&' || it == '#' }) { "Invalid pairing query" }
        val data = encoded.removePrefix("data=")
        require(data.isNotEmpty() && data.length <= 12_000 && data.matches(Regex("[A-Za-z0-9_-]+={0,2}"))) { "Invalid pairing payload" }
        val jsonBytes = Base64.UrlSafe.decode(data)
        require(jsonBytes.size <= 9_000) { "Pairing payload is too large" }
        val payload = Json.decodeFromString<PairingPayload>(jsonBytes.decodeToString())
        require(payload.version == 1) { "Unsupported pairing version" }
        val name = payload.name.trim().also { require(it.length in 1..128 && it.none { c -> c.isISOControl() }) }
        val parsed = parseHostPort(payload.address, 4433) ?: error("Invalid pairing address")
        require(parsed.host.length <= 255 && parsed.port in 1..65535) { "Invalid pairing endpoint" }
        require(parsed.host.none { it.isWhitespace() || it in "/\\" }) { "Invalid pairing hostname" }
        val cert = decodeCertificate(payload.certificate)
        require(cert.size in 64..16_384 && cert.first() == 0x30.toByte()) { "Invalid certificate" }
        require(!looksLikePrivateKey(cert) && cert.decodeToString().contains("PRIVATE KEY", ignoreCase = true).not()) { "Private keys are not accepted" }
        val credential = payload.credential?.trim()?.takeIf { it.isNotEmpty() }?.also { require(it.length <= 4096) }
        ParsedPairing(name, parsed.host, parsed.port, cert, credential)
    }.recover { throw IllegalArgumentException("Invalid pairing link") }

    private fun looksLikePrivateKey(der: ByteArray): Boolean =
        der.size >= 6 && der[0] == 0x30.toByte() && der[2] == 0x02.toByte() &&
            der[3] == 0x01.toByte() && der[4] == 0x00.toByte() && der[5] == 0x30.toByte()

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeCertificate(value: String): ByteArray =
        runCatching { Base64.UrlSafe.decode(value) }
            .getOrElse { Base64.Default.decode(value) }
}

internal expect object CertificateFingerprint {
    fun sha256Hex(value: ByteArray): String
}
