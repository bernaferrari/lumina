package com.lumina.domain.repository

import com.lumina.domain.model.DeviceTrustRecord
import com.lumina.domain.model.DeviceTrustStatus
import com.lumina.domain.security.SecretCipher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/** Storage boundary used by pairing/import code and the connection use case. */
interface DeviceTrustRepository {
    suspend fun list(hostId: String): List<DeviceTrustRecord>

    suspend fun get(hostId: String, deviceId: String): DeviceTrustRecord?

    /** Add a device or update metadata without silently reactivating a revoked device. */
    suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord

    /** Restore an exact previous record during compensating rollback. */
    suspend fun restore(record: DeviceTrustRecord?, credential: String?, hostId: String, deviceId: String)

    suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord

    suspend fun delete(hostId: String, deviceId: String)

    /** Replaces the credential and increments its version; the old one is invalid immediately. */
    suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord

    /** Returns a credential only when exactly one active device is unambiguous. */
    suspend fun credentialForHost(hostId: String): String?

    suspend fun credentialForDevice(hostId: String, deviceId: String): String?
}

class DeviceTrustException(message: String) : IllegalStateException(message)

/** Storage must make replacement visible atomically and expose interrupted writes for recovery. */
interface DeviceTrustStorage {
    suspend fun read(): String?

    /** A temp file left by a crashed write, if one exists. */
    suspend fun readRecovery(): String?

    suspend fun writeAtomic(content: String)
}

@Serializable
private data class StoredDeviceTrustRecord(val record: DeviceTrustRecord, val credentialCiphertext: String)

@Serializable
private data class StoredDeviceTrustState(
    val schema: Int = CURRENT_SCHEMA,
    val revision: Long = 0,
    val records: List<StoredDeviceTrustRecord> = emptyList(),
) {
    companion object {
        const val CURRENT_SCHEMA = 1
    }
}

/**
 * Serialized trust repository with atomic replacement and interrupted-write recovery.
 *
 * Every mutation is written as one encrypted JSON document. The repository only
 * updates its in-memory state after the atomic write succeeds, so a failed write
 * cannot make a later operation observe state that was never durable.
 */
class FileDeviceTrustRepository(
    private val storage: DeviceTrustStorage,
    private val nowEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) : DeviceTrustRepository {
    private val mutex = Mutex()
    private var loaded = false
    private var state = StoredDeviceTrustState()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun list(hostId: String): List<DeviceTrustRecord> = mutex.withLock {
        ensureLoadedLocked()
        state.records.asSequence()
            .filter { it.record.hostId == hostId }
            .map { it.record }
            .sortedBy { it.deviceId }
            .toList()
    }

    override suspend fun get(hostId: String, deviceId: String): DeviceTrustRecord? = mutex.withLock {
        ensureLoadedLocked()
        state.records.firstOrNull { it.record.hostId == hostId && it.record.deviceId == deviceId }?.record
    }

    override suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord = mutex.withLock {
        ensureLoadedLocked()
        validate(record, credential)
        val predicate: (StoredDeviceTrustRecord) -> Boolean = {
            it.record.hostId == record.hostId && it.record.deviceId == record.deviceId
        }
        val existing = state.records.firstOrNull(predicate)
        if (existing?.record?.status == DeviceTrustStatus.REVOKED) {
            throw DeviceTrustException("device trust is revoked; explicit re-trust is required")
        }
        val now = nowEpochMs()
        val sameCredential = existing?.let { decrypt(it) == credential } == true
        val nextRecord = when {
            existing == null -> record.copy(
                credentialVersion = record.credentialVersion.coerceAtLeast(1),
                status = DeviceTrustStatus.ACTIVE,
                createdAtEpochMs = record.createdAtEpochMs.takeIf { it > 0 } ?: now,
                updatedAtEpochMs = now,
                revokedAtEpochMs = null,
            )
            else -> existing.record.copy(
                displayName = record.displayName,
                publicKey = record.publicKey ?: existing.record.publicKey,
                permissions = record.permissions,
                updatedAtEpochMs = now,
                credentialVersion = if (sameCredential) {
                    existing.record.credentialVersion
                } else {
                    existing.record.credentialVersion + 1
                },
            )
        }
        val next = StoredDeviceTrustRecord(nextRecord, SecretCipher.encrypt(credential))
        commitLocked(state.upsert(predicate, next))
        nextRecord
    }

    override suspend fun restore(record: DeviceTrustRecord?, credential: String?, hostId: String, deviceId: String) = mutex.withLock {
        ensureLoadedLocked()
        require(hostId.isNotBlank() && deviceId.isNotBlank())
        val predicate: (StoredDeviceTrustRecord) -> Boolean = {
            it.record.hostId == hostId && it.record.deviceId == deviceId
        }
        val next = state.records.filterNot(predicate).toMutableList()
        if (record != null) {
            require(!credential.isNullOrBlank()) { "rollback credential is missing" }
            validate(record, credential)
            next += StoredDeviceTrustRecord(record, SecretCipher.encrypt(credential))
        }
        commitLocked(
            state.copy(
                records = next.sortedWith(compareBy({ it.record.hostId }, { it.record.deviceId })),
            ),
        )
    }

    override suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord = mutex.withLock {
        ensureLoadedLocked()
        val existing = findLocked(hostId, deviceId)
            ?: throw DeviceTrustException("device trust not found")
        if (existing.record.status == DeviceTrustStatus.REVOKED) return@withLock existing.record
        val now = nowEpochMs()
        val revoked = existing.record.copy(
            status = DeviceTrustStatus.REVOKED,
            updatedAtEpochMs = now,
            revokedAtEpochMs = now,
        )
        commitLocked(state.replace({ it === existing }, existing.copy(record = revoked)))
        revoked
    }

    override suspend fun delete(hostId: String, deviceId: String) = mutex.withLock {
        ensureLoadedLocked()
        commitLocked(
            state.copy(
                records = state.records.filterNot {
                    it.record.hostId == hostId && it.record.deviceId == deviceId
                },
            ),
        )
    }

    override suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord = mutex.withLock {
        ensureLoadedLocked()
        require(credential.isNotBlank()) { "credential must not be blank" }
        val existing = findLocked(hostId, deviceId)
            ?: throw DeviceTrustException("device trust not found")
        if (existing.record.status != DeviceTrustStatus.ACTIVE) {
            throw DeviceTrustException("cannot rotate revoked device trust")
        }
        validate(existing.record, credential)
        val rotated = existing.record.copy(
            credentialVersion = existing.record.credentialVersion + 1,
            updatedAtEpochMs = nowEpochMs(),
        )
        commitLocked(
            state.replace(
                { it === existing },
                existing.copy(record = rotated, credentialCiphertext = SecretCipher.encrypt(credential)),
            ),
        )
        rotated
    }

    override suspend fun credentialForHost(hostId: String): String? = mutex.withLock {
        ensureLoadedLocked()
        val active = state.records.filter {
            it.record.hostId == hostId && it.record.status == DeviceTrustStatus.ACTIVE
        }
        if (active.size != 1) return@withLock null
        decrypt(active.single())
    }

    override suspend fun credentialForDevice(hostId: String, deviceId: String): String? = mutex.withLock {
        ensureLoadedLocked()
        findLocked(hostId, deviceId)
            ?.takeIf { it.record.status == DeviceTrustStatus.ACTIVE }
            ?.let(::decrypt)
    }

    private suspend fun ensureLoadedLocked() {
        if (loaded) return
        val primaryRaw = storage.read()
        val primary = decode(primaryRaw)
        val recovery = decode(storage.readRecovery())
        state = when {
            primary != null -> primary
            recovery != null -> {
                storage.writeAtomic(json.encodeToString(recovery))
                recovery
            }
            primaryRaw == null -> StoredDeviceTrustState()
            else -> throw DeviceTrustException("device trust storage is corrupt")
        }
        require(state.schema == StoredDeviceTrustState.CURRENT_SCHEMA) {
            "unsupported device trust schema"
        }
        validateState(state)
        loaded = true
    }

    private suspend fun commitLocked(next: StoredDeviceTrustState) {
        validateState(next)
        val committed = next.copy(revision = state.revision + 1)
        storage.writeAtomic(json.encodeToString(committed))
        state = committed
    }

    private fun decode(raw: String?): StoredDeviceTrustState? = raw?.let {
        runCatching { json.decodeFromString<StoredDeviceTrustState>(it) }.getOrNull()
    }

    private fun findLocked(hostId: String, deviceId: String): StoredDeviceTrustRecord? =
        state.records.firstOrNull { it.record.hostId == hostId && it.record.deviceId == deviceId }

    private fun decrypt(record: StoredDeviceTrustRecord): String = SecretCipher.decrypt(record.credentialCiphertext)
        ?: throw DeviceTrustException("stored device credential could not be decrypted")

    private fun validate(record: DeviceTrustRecord, credential: String) {
        require(record.hostId.length in 1..MAX_ID_LENGTH)
        require(record.deviceId.length in 1..MAX_ID_LENGTH)
        require(record.displayName.length in 1..MAX_NAME_LENGTH)
        require(credential.length in 1..MAX_CREDENTIAL_LENGTH)
        require(record.permissions.isNotEmpty() && record.permissions.size <= MAX_PERMISSIONS)
        require(record.credentialVersion > 0)
    }

    private fun validateState(value: StoredDeviceTrustState) {
        require(value.records.size <= MAX_RECORDS) { "too many trusted devices" }
        val keys = value.records.map { it.record.hostId to it.record.deviceId }
        require(keys.toSet().size == keys.size) { "duplicate device trust records" }
        value.records.forEach { stored -> validate(stored.record, decrypt(stored)) }
    }

    private fun StoredDeviceTrustState.replace(
        predicate: (StoredDeviceTrustRecord) -> Boolean,
        replacement: StoredDeviceTrustRecord,
    ): StoredDeviceTrustState = copy(
        records = records.map { if (predicate(it)) replacement else it },
    )

    private fun StoredDeviceTrustState.upsert(
        predicate: (StoredDeviceTrustRecord) -> Boolean,
        replacement: StoredDeviceTrustRecord,
    ): StoredDeviceTrustState {
        if (records.any(predicate)) return replace(predicate, replacement)
        return copy(records = records + replacement)
    }

    private companion object {
        const val MAX_RECORDS = 256
        const val MAX_ID_LENGTH = 128
        const val MAX_NAME_LENGTH = 128
        const val MAX_CREDENTIAL_LENGTH = 4_096
        const val MAX_PERMISSIONS = 8
    }
}
