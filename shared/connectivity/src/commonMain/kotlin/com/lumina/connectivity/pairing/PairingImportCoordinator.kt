package com.lumina.connectivity.pairing

import com.lumina.connectivity.tailscale.isTailscaleAddress
import com.lumina.connectivity.tailscale.isTailscaleDnsName
import com.lumina.connectivity.util.formatHostPort
import com.lumina.connectivity.util.parseHostPort
import com.lumina.domain.model.BrowserScreenRoute
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DeviceTrustPermission
import com.lumina.domain.model.DeviceTrustRecord
import com.lumina.domain.model.DeviceTrustStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.decodeURLQueryComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

data class PairingPreview(
    val name: String,
    val address: String,
    val certificateFingerprint: String,
    val hasCredential: Boolean,
    val deviceId: String = "legacy",
    val permissions: Set<DeviceTrustPermission> = setOf(DeviceTrustPermission.VIEW),
    val authority: PairingAuthorityKind = PairingAuthorityKind.NATIVE_CERTIFICATE,
    val applicationOrigin: String? = null,
    val relayOrigin: String? = null,
)

@Serializable
private data class PairingPayload(
    val version: Int,
    val platform: String? = null,
    val tailscaleIp: String? = null,
    val name: String,
    val address: String? = null,
    val certificate: String,
    val credential: String,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val permissions: List<String> = listOf("view"),
    val relayDeviceId: String? = null,
    val expiresAtEpochMs: Long? = null,
    val relayUrl: String? = null,
    val relayRoutingPassword: String? = null,
)

data class ParsedPairing(
    val name: String,
    val host: String,
    val port: Int,
    val certificateDer: ByteArray?,
    val credential: String?,
    val deviceId: String,
    val permissions: Set<DeviceTrustPermission> = setOf(DeviceTrustPermission.VIEW),
    val relayDeviceId: String? = null,
    val expiresAtEpochMs: Long? = null,
    val relayUrl: String? = null,
    val relayRoutingPassword: String? = null,
    val directP2P: Boolean = true,
    val browserScreen: BrowserScreenRoute? = null,
    /** Pairing v2: the host certificate's SHA-256, pinned instead of the certificate itself. */
    val pinnedFingerprint: ByteArray? = null,
    val platform: Platform = Platform.LINUX,
    val tailscaleIp: String? = null,
) {
    val hostId: String get() = browserScreen?.let { browserScreenHostId(it, requireNotNull(credential)) }
        ?: "cert_$fingerprint"
    val address: String get() = browserScreen?.applicationOrigin ?: if (directP2P) formatHostPort(host, port) else "Relay connection"
    val fingerprint: String get() = pinnedFingerprint?.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        ?: certificateDer?.let(CertificateFingerprint::sha256Hex).orEmpty()

    /** What the session pins: the full certificate (v1) or its 32-byte fingerprint (v2). */
    val pin: ByteArray get() = certificateDer ?: requireNotNull(pinnedFingerprint)
    override fun toString(): String = "ParsedPairing(hostId=$hostId, credential=<redacted>)"
}

/**
 * The credential boundary used by pairing imports.
 *
 * Keeping this seam in connectivity makes the multi-repository import
 * compensatable in tests and in platform-specific storage implementations.
 */
interface PairingCredentialRepository {
    suspend fun read(hostId: String): String?

    suspend fun write(hostId: String, displayName: String, credential: String)

    suspend fun delete(hostId: String)
}

/**
 * Existing pairing seam consumed by the Add Computer journey.
 *
 * Keeping the journey on this boundary means preview/confirmation stays separate
 * from the compensating persistence transaction owned by [PairingImportCoordinator].
 */
interface AddComputerPairingGateway {
    fun previewPairing(raw: String): Result<PairingPreview>

    suspend fun importPairing(raw: String): Result<RemoteHost>
}

@Singleton(binds = [PairingCredentialRepository::class])
class VaultPairingCredentialRepository(private val credentialVault: CredentialVault) : PairingCredentialRepository {
    override suspend fun read(hostId: String): String? = credentialVault.password(hostId)

    override suspend fun write(hostId: String, displayName: String, credential: String) {
        credentialVault.saveRelayPassword(hostId, displayName, credential)
    }

    override suspend fun delete(hostId: String) {
        credentialVault.remove(hostId)
    }
}

/** Signals that an import failed and at least one compensating operation failed too. */
class PairingImportRecoveryException(val hostId: String, cause: Throwable, val rollbackFailures: List<Throwable>) :
    IllegalStateException(
        "Pairing import for $hostId failed and rollback was incomplete; manual recovery is required",
        cause,
    ) {
    init {
        rollbackFailures.forEach(::addSuppressed)
    }
}

@Singleton
class PairingImportCoordinator(
    private val configRepository: ConfigRepository,
    private val hostRepository: HostRepository,
    private val sessionRepository: SessionRepository,
    private val credentialRepository: PairingCredentialRepository,
    private val deviceTrustRepository: DeviceTrustRepository,
) : AddComputerPairingGateway {
    private val importMutex = Mutex()

    override fun previewPairing(raw: String): Result<PairingPreview> = PairingImportParser.parse(raw).map { parsed ->
        PairingPreview(
            parsed.name,
            parsed.address,
            parsed.fingerprint,
            parsed.credential != null,
            parsed.deviceId,
            parsed.permissions,
            if (parsed.browserScreen == null) PairingAuthorityKind.NATIVE_CERTIFICATE else PairingAuthorityKind.BROWSER_SCREEN,
            parsed.browserScreen?.applicationOrigin,
            parsed.browserScreen?.relayOrigin,
        )
    }

    /**
     * Persists only after the caller has shown [PairingPreview] and received approval.
     *
     * The repositories do not share a database transaction, so this operation uses a
     * serialized snapshot/compensation protocol. Cancellation is deliberately rethrown
     * after compensation instead of being converted into a successful-looking failure.
     */
    override suspend fun importPairing(raw: String): Result<RemoteHost> {
        val parsed = PairingImportParser.parse(raw).getOrElse { return Result.failure(it) }

        return importMutex.withLock {
            val snapshot = try {
                ImportSnapshot(
                    host = hostRepository.getHost(parsed.hostId),
                    credential = credentialRepository.read(parsed.hostId),
                    trust = deviceTrustRepository.get(parsed.hostId, parsed.deviceId),
                    trustCredential = deviceTrustRepository.credentialForDevice(
                        parsed.hostId,
                        parsed.deviceId,
                    ),
                    profile = sessionRepository.getProfiles().firstOrNull { it.id == profileId(parsed.hostId) },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                return@withLock Result.failure(error)
            }

            val host = hostFor(parsed)
            val profile = profileFor(parsed, snapshot.profile)
            val mutations = ImportMutations()

            try {
                if (snapshot.host != host) {
                    mutations.host = true
                    hostRepository.upsertHost(host)
                }
                val currentConfig = configRepository.getConfig()
                if (configFor(currentConfig, parsed) != currentConfig) {
                    configRepository.updateConfig { current ->
                        configFor(current, parsed).also { updated ->
                            if (updated != current) mutations.configBefore = current
                        }
                    }
                }
                parsed.credential?.let { credential ->
                    if (snapshot.credential != credential) {
                        mutations.credential = true
                        credentialRepository.write(parsed.hostId, parsed.name, credential)
                    }
                }
                parsed.credential?.let { credential ->
                    val previousTrust = snapshot.trust
                    val unchanged = previousTrust != null &&
                        previousTrust.status == DeviceTrustStatus.ACTIVE &&
                        previousTrust.displayName == parsed.name &&
                        previousTrust.permissions == parsed.permissions &&
                        snapshot.trustCredential == credential
                    if (!unchanged) {
                        mutations.trust = true
                        deviceTrustRepository.enroll(trustFor(parsed, previousTrust), credential)
                    }
                }
                if (snapshot.profile != profile) {
                    mutations.profile = true
                    sessionRepository.saveProfile(profile)
                }
                Result.success(host)
            } catch (cancelled: CancellationException) {
                val rollbackFailures = compensate(parsed, snapshot, mutations)
                if (rollbackFailures.isNotEmpty()) {
                    cancelled.addSuppressed(
                        PairingImportRecoveryException(parsed.hostId, cancelled, rollbackFailures),
                    )
                }
                throw cancelled
            } catch (error: Throwable) {
                val rollbackFailures = compensate(parsed, snapshot, mutations)
                if (rollbackFailures.isEmpty()) {
                    Result.failure(error)
                } else {
                    Result.failure(PairingImportRecoveryException(parsed.hostId, error, rollbackFailures))
                }
            }
        }
    }

    private fun hostFor(parsed: ParsedPairing): RemoteHost = RemoteHost(
        id = parsed.hostId,
        displayName = parsed.name,
        platform = if (parsed.browserScreen == null) parsed.platform else Platform.WEB,
        online = false,
        address = parsed.host.takeIf { parsed.directP2P },
        port = parsed.port,
        path = if (parsed.directP2P) ConnectivityPath.PRECONNECT else ConnectivityPath.RELAY,
    )

    private fun profileFor(parsed: ParsedPairing, previous: ConnectionProfile?): ConnectionProfile = ConnectionProfile(
        id = profileId(parsed.hostId),
        name = parsed.name,
        hostId = parsed.hostId,
        preferredTransport = if (parsed.browserScreen == null) {
            TransportType.QUIC
        } else {
            TransportType.WEBRTC
        },
        preferredTransportOverride = if (parsed.browserScreen == null) {
            previous?.takeIf { it.hostId == parsed.hostId && it.browserScreen == null }?.preferredTransportOverride
        } else {
            TransportPreference.WEBRTC
        },
        relayDeviceId = parsed.relayDeviceId,
        relayUrl = parsed.relayUrl,
        relayRoutingPassword = parsed.relayRoutingPassword,
        pairingExpiresAtEpochMs = parsed.expiresAtEpochMs,
        directP2P = parsed.directP2P,
        browserScreen = parsed.browserScreen,
    )

    private fun profileId(hostId: String): String = "pairing_$hostId"

    private fun configFor(config: LuminaConfig, parsed: ParsedPairing): LuminaConfig = if (parsed.browserScreen !=
        null
    ) {
        config
    } else {
        config.copy(
            security = config.security.copy(
                trustedCertFingerprints = config.security.trustedCertFingerprints +
                    (parsed.hostId to parsed.fingerprint),
                pairingCertificates = config.security.pairingCertificates +
                    (parsed.hostId to Base64.Default.encode(parsed.pin)),
            ),
            connectivity = config.connectivity.copy(
                preconnectHosts = pairedRoutes(config, parsed),
            ),
        )
    }

    // Keep the latest invitation first and one alternate network for this
    // exact certificate. A relay-only invitation removes all direct routes.
    private fun pairedRoutes(config: LuminaConfig, parsed: ParsedPairing): List<String> {
        val (old, others) = config.connectivity.preconnectHosts.partition { it.substringBefore('@') == parsed.hostId }
        if (!parsed.directP2P) return others
        val primary = "${parsed.hostId}@${parsed.address}"
        val sameIdentity = config.security.trustedCertFingerprints[parsed.hostId] == parsed.fingerprint
        val tailnet = isTailscaleAddress(parsed.host) || isTailscaleDnsName(parsed.host)
        if (!tailnet && parsed.tailscaleIp != null) {
            return others + listOf(primary, "${parsed.hostId}@${formatHostPort(parsed.tailscaleIp, parsed.port)}")
        }
        val alternate = if (sameIdentity) old.firstOrNull { route ->
            val host = parseHostPort(route.substringAfter('@'), config.connectivity.defaultQuicPort)?.host
            host != null && (isTailscaleAddress(host) || isTailscaleDnsName(host)) != tailnet
        } else null
        return others + listOfNotNull(primary, alternate)
    }

    private fun restorePairingConfig(current: LuminaConfig, before: LuminaConfig, applied: LuminaConfig, hostId: String): LuminaConfig {
        fun restoreEntry(values: Map<String, String>, previous: Map<String, String>, written: Map<String, String>): Map<String, String> =
            if (values[hostId] != written[hostId]) {
                values
            } else {
                previous[hostId]?.let { values + (hostId to it) } ?: (values - hostId)
            }

        fun List<String>.forHost() = filter { it.substringBefore('@') == hostId }
        val preconnect = current.connectivity.preconnectHosts
        return current.copy(
            security = current.security.copy(
                trustedCertFingerprints = restoreEntry(
                    current.security.trustedCertFingerprints,
                    before.security.trustedCertFingerprints,
                    applied.security.trustedCertFingerprints,
                ),
                pairingCertificates = restoreEntry(
                    current.security.pairingCertificates,
                    before.security.pairingCertificates,
                    applied.security.pairingCertificates,
                ),
            ),
            connectivity = current.connectivity.copy(
                preconnectHosts = if (preconnect.forHost() == applied.connectivity.preconnectHosts.forHost()) {
                    (preconnect - preconnect.forHost().toSet()) + before.connectivity.preconnectHosts.forHost()
                } else {
                    preconnect
                },
            ),
        )
    }

    private suspend fun compensate(parsed: ParsedPairing, snapshot: ImportSnapshot, mutations: ImportMutations): List<Throwable> =
        withContext(NonCancellable) {
            val failures = mutableListOf<Throwable>()

            suspend fun attempt(block: suspend () -> Unit) {
                try {
                    block()
                } catch (error: Throwable) {
                    failures += error
                }
            }

            // Reverse the write order. Each restore uses the snapshot, not the desired
            // value, so a repeated import is both idempotent and recoverable. A mutation
            // is marked before calling its repository because a failed call may have
            // persisted only part of its change.
            if (mutations.trust) {
                attempt {
                    deviceTrustRepository.restore(
                        snapshot.trust,
                        snapshot.trustCredential,
                        parsed.hostId,
                        parsed.deviceId,
                    )
                }
            }
            if (mutations.profile) {
                attempt {
                    if (snapshot.profile == null) {
                        sessionRepository.deleteProfile(profileId(parsed.hostId))
                    } else {
                        sessionRepository.saveProfile(snapshot.profile)
                    }
                }
            }
            if (mutations.credential) {
                attempt {
                    if (snapshot.credential == null) {
                        credentialRepository.delete(parsed.hostId)
                    } else {
                        credentialRepository.write(
                            parsed.hostId,
                            snapshot.host?.displayName ?: parsed.name,
                            snapshot.credential,
                        )
                    }
                }
            }
            mutations.configBefore?.let { before ->
                attempt {
                    configRepository.updateConfig { current ->
                        restorePairingConfig(current, before, configFor(before, parsed), parsed.hostId)
                    }
                }
            }
            if (mutations.host) {
                attempt {
                    if (snapshot.host == null) {
                        hostRepository.removeHost(parsed.hostId)
                    } else {
                        hostRepository.upsertHost(snapshot.host)
                    }
                }
            }
            failures
        }

    private fun trustFor(parsed: ParsedPairing, previous: DeviceTrustRecord?): DeviceTrustRecord {
        val timestamp = previous?.createdAtEpochMs ?: 0L
        return DeviceTrustRecord(
            hostId = parsed.hostId,
            deviceId = parsed.deviceId,
            displayName = parsed.name,
            permissions = parsed.permissions,
            credentialVersion = previous?.credentialVersion ?: 1,
            createdAtEpochMs = timestamp,
            updatedAtEpochMs = timestamp,
        )
    }

    private data class ImportSnapshot(
        val host: RemoteHost?,
        val credential: String?,
        val trust: DeviceTrustRecord?,
        val trustCredential: String?,
        val profile: ConnectionProfile?,
    )

    private data class ImportMutations(
        var host: Boolean = false,
        var configBefore: LuminaConfig? = null,
        var credential: Boolean = false,
        var trust: Boolean = false,
        var profile: Boolean = false,
    )
}

/**
 * An import failure whose message is safe and useful to show as-is. Every other
 * parse failure is reported as the generic "Invalid pairing link".
 */
private open class PairingImportException(message: String) : IllegalArgumentException(message)

private class PairingInvitationExpiredException : PairingImportException("Invitation expired. Ask the owner for a new invitation.")

/**
 * Same bound as the host's `MAX_SCOPES` (`lumina-host-agent/src/trust_store.rs`):
 * the number of scope entries an enrolled device record may carry.
 */
internal const val MAX_PAIRING_SCOPES = 16

/** Device ids the host refuses to enroll (`DeviceTrustStore::enroll`), so no invitation can carry them. */
private val RESERVED_PAIRING_DEVICE_IDS = setOf("legacy", "anonymous")

internal object PairingImportParser {
    @OptIn(ExperimentalEncodingApi::class)
    fun parse(raw: String, nowEpochMs: Long = Clock.System.now().toEpochMilliseconds()): Result<ParsedPairing> {
        val result = runCatching {
            require(raw.length in 1..16_384) { "Pairing link is too large" }
            val value = raw.trim()
            if (value.startsWith("https://", true) || value.startsWith("http://", true)) {
                val invitation = BrowserScreenInvitationParser.parse(value).getOrThrow()
                return@runCatching ParsedPairing(
                    name = "Browser screen",
                    host = "",
                    port = 4433,
                    certificateDer = null,
                    credential = invitation.credential,
                    deviceId = invitation.route.deviceId,
                    permissions = setOf(DeviceTrustPermission.VIEW),
                    relayDeviceId = invitation.route.deviceId,
                    relayUrl = invitation.route.relayOrigin,
                    directP2P = false,
                    browserScreen = invitation.route,
                )
            }
            if (value.startsWith("lumina://pair?", ignoreCase = true)) return@runCatching parseCompact(value)
            require(value.startsWith("lumina://host?", ignoreCase = true)) { "Unsupported pairing link" }
            val encoded = value.substringAfter('?', missingDelimiterValue = "")
            require(encoded.startsWith("data=") && encoded.none { it == '&' || it == '#' }) { "Invalid pairing query" }
            val data = encoded.removePrefix("data=")
            require(data.isNotEmpty() && data.length <= 12_000 && data.matches(Regex("[A-Za-z0-9_-]+={0,2}"))) { "Invalid pairing payload" }
            val paddedData = data.padEnd((data.length + 3) / 4 * 4, '=')
            val jsonBytes = Base64.UrlSafe.decode(paddedData)
            require(jsonBytes.size <= 9_000) { "Pairing payload is too large" }
            val payload = Json.decodeFromString<PairingPayload>(jsonBytes.decodeToString())
            require(payload.version == 1) { "Unsupported pairing version" }
            val name = payload.name.trim().also { require(it.length in 1..128 && it.none { c -> c.isISOControl() }) }
            val relayDeviceId = payload.relayDeviceId?.also {
                require(com.lumina.connectivity.relay.isRelayDeviceId(it)) { "Invalid relay routing id" }
            }
            val relayUrl = payload.relayUrl?.let { raw ->
                require(raw.length <= 2048)
                val url = Url(raw)
                require(
                    url.protocol == URLProtocol.HTTPS ||
                        (url.protocol == URLProtocol.HTTP && url.host in setOf("localhost", "127.0.0.1", "::1")),
                )
                require(url.user.isNullOrEmpty() && url.password.isNullOrEmpty() && url.fragment.isEmpty() && url.parameters.isEmpty())
                raw.trimEnd('/')
            }
            val relayRoutingPassword = payload.relayRoutingPassword?.also {
                require(relayDeviceId != null && it.length in 1..512 && it.none(Char::isISOControl))
                require(it != payload.credential) { "Endpoint credential must be independent of routing" }
            }
            val parsed = payload.address?.let { parseHostPort(it, 4433) ?: error("Invalid pairing address") }
            require(parsed != null || relayDeviceId != null) { "Pairing endpoint is missing" }
            if (parsed != null) {
                require(parsed.host.length <= 255 && parsed.port in 1..65535) { "Invalid pairing endpoint" }
                require(parsed.host.none { it.isWhitespace() || it in "/\\" }) { "Invalid pairing hostname" }
            }
            payload.expiresAtEpochMs?.let { if (it <= nowEpochMs) throw PairingInvitationExpiredException() }
            val cert = decodeCertificate(payload.certificate)
            require(cert.size in 64..16_384 && cert.first() == 0x30.toByte() && CertificateFingerprint.isX509Der(cert)) {
                "Invalid certificate"
            }
            require(!looksLikePrivateKey(cert) && cert.decodeToString().contains("PRIVATE KEY", ignoreCase = true).not()) {
                "Private keys are not accepted"
            }
            val credential = payload.credential.trim().also { require(it.length in 1..512 && it.none(Char::isISOControl)) }
            val deviceId = pairingDeviceId(payload.deviceId)
            val permissions = pairingPermissions(payload.permissions)
            ParsedPairing(
                name, parsed?.host.orEmpty(), parsed?.port ?: 4433, cert, credential, deviceId, permissions,
                relayDeviceId, payload.expiresAtEpochMs, relayUrl, relayRoutingPassword, directP2P = parsed != null,
                platform = desktopPlatform(payload.platform),
                tailscaleIp = pairingTailscaleIp(payload.tailscaleIp),
            )
        }.fold(
            onSuccess = { Result.success(it) },
            onFailure = {
                Result.failure(if (it is PairingImportException) it else IllegalArgumentException("Invalid pairing link"))
            },
        )
        return result
    }

    // Both addresses use the primary listener's port and certificate.
    private fun pairingTailscaleIp(raw: String?): String? = raw?.also {
        require(it.all { c -> c in '0'..'9' || c == '.' } && isTailscaleAddress(it))
    }

    private fun desktopPlatform(os: String?): Platform = when (os) {
        "macos" -> Platform.MACOS
        "windows" -> Platform.WINDOWS
        else -> Platform.LINUX
    }

    /**
     * Pairing v2, from a QR code: `lumina://pair?n=<name>&a=<host:port>&f=<sha256, base64url>
     * &c=<credential>&d=<device id>&p=<scopes>&o=<os>&t=<optional Tailscale IPv4>`. Small enough to scan easily, and the
     * fingerprint pins the host exactly as strongly as the certificate did.
     */
    @OptIn(ExperimentalEncodingApi::class)
    private fun parseCompact(value: String): ParsedPairing {
        val query = value.substringAfter('?')
        require(query.isNotEmpty() && query.length <= 2_048 && '#' !in query) { "Invalid pairing query" }
        val fields = mutableMapOf<String, String>()
        for (part in query.split('&')) {
            val key = part.substringBefore('=')
            val raw = part.substringAfter('=', missingDelimiterValue = "")
            require(key.length == 1) { "Invalid pairing field" }
            // The host's `--check-pairing` rejects a repeated field; keeping either
            // value would let two readers of one link disagree about what it says.
            if (fields.put(key, raw.decodeURLQueryComponent(plusIsSpace = true)) != null) {
                throw PairingImportException("This pairing link repeats the \"$key\" field. Create a new pairing on the computer.")
            }
        }
        val name = fields["n"]?.trim().orEmpty().also { require(it.length in 1..128 && it.none(Char::isISOControl)) }
        val endpoint = parseHostPort(requireNotNull(fields["a"]) { "Pairing endpoint is missing" }, 4433)
            ?: error("Invalid pairing address")
        require(endpoint.host.length <= 255 && endpoint.port in 1..65535 && endpoint.host.none { it.isWhitespace() || it in "/\\" })
        val encodedFingerprint = requireNotNull(fields["f"]).also { require(it.matches(Regex("[A-Za-z0-9_-]{43}"))) }
        val fingerprint = Base64.UrlSafe.decode(encodedFingerprint.padEnd(44, '='))
        require(fingerprint.size == 32) { "Invalid fingerprint" }
        val credential = requireNotNull(fields["c"]).trim().also { require(it.length in 1..512 && it.none(Char::isISOControl)) }
        val deviceId = pairingDeviceId(fields["d"])
        val permissions = pairingPermissions(fields["p"]?.takeIf { it.isNotBlank() }?.split(',') ?: listOf("view"))
        return ParsedPairing(
            name = name,
            host = endpoint.host,
            port = endpoint.port,
            certificateDer = null,
            credential = credential,
            deviceId = deviceId,
            permissions = permissions,
            pinnedFingerprint = fingerprint,
            platform = desktopPlatform(fields["o"]),
            tailscaleIp = pairingTailscaleIp(fields["t"]),
        )
    }

    /**
     * Every host export names the enrolled device (`d` / `deviceId`), and the host
     * authenticates a credential only together with that id. There is no usable
     * default: the old `legacy` fallback is a reserved id no host enrolls.
     */
    private fun pairingDeviceId(raw: String?): String {
        val deviceId = raw?.trim().orEmpty()
        if (deviceId.isEmpty()) {
            throw PairingImportException("This pairing link has no device identity. Create a new pairing on the computer.")
        }
        if (deviceId in RESERVED_PAIRING_DEVICE_IDS) {
            throw PairingImportException("This pairing link uses a reserved device identity. Create a new pairing on the computer.")
        }
        require(deviceId.length <= 128 && deviceId.none(Char::isISOControl))
        return deviceId
    }

    /**
     * Mirrors how the host treats a device's scope list: at most [MAX_PAIRING_SCOPES]
     * entries, duplicates harmless, and a name the host does not recognise grants
     * nothing (`permissions_for_scopes`, `lumina-host-agent/src/control.rs`) instead
     * of invalidating the record. Unknown names are dropped here, never mapped to a
     * permission, so a newer host's extra scope cannot break the import. Recognised:
     * the host's names, its `files` / `file_access` aliases, and older Kotlin enum
     * spellings.
     */
    private fun pairingPermissions(scopes: List<String>): Set<DeviceTrustPermission> {
        if (scopes.size > MAX_PAIRING_SCOPES) {
            throw PairingImportException("This pairing link lists too many permissions. Create a new pairing on the computer.")
        }
        val permissions = scopes.mapNotNull { scope ->
            when (scope) {
                "files", "file_access" -> DeviceTrustPermission.FILE_TRANSFER
                else -> DeviceTrustPermission.fromScope(scope)
            }
        }.toSet()
        if (permissions.isEmpty()) {
            throw PairingImportException(
                "This pairing link grants no permission this app recognizes. Update the app or create a new pairing.",
            )
        }
        return permissions
    }

    private fun looksLikePrivateKey(der: ByteArray): Boolean = der.size >= 6 &&
        der[0] == 0x30.toByte() &&
        der[2] == 0x02.toByte() &&
        der[3] == 0x01.toByte() &&
        der[4] == 0x00.toByte() &&
        der[5] == 0x30.toByte()

    @OptIn(ExperimentalEncodingApi::class)
    private fun decodeCertificate(value: String): ByteArray = if (value.any { it == '+' || it == '/' }) {
        Base64.Default.decode(value)
    } else {
        Base64.UrlSafe.decode(value)
    }
}

internal expect object CertificateFingerprint {
    fun sha256Hex(value: ByteArray): String
    fun isX509Der(value: ByteArray): Boolean
}
