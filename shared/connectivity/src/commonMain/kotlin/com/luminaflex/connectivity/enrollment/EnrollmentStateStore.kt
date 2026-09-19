package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** Atomic storage boundary for the versioned enrollment recovery document. */
interface EnrollmentStateStorage {
    suspend fun read(): String?

    /** A recovery document left by an interrupted atomic replacement, if present. */
    suspend fun readRecovery(): String?

    /** Replaces the primary document as one atomic operation. */
    suspend fun writeAtomic(content: String)
}

open class EnrollmentStatePersistenceException(message: String) : IllegalStateException(message)

class EnrollmentStateCorruptionException(message: String) : EnrollmentStatePersistenceException(message)

/**
 * The only serializer used for persisted enrollment state.
 *
 * Unknown fields are rejected so a future schema cannot silently discard state. The lifecycle
 * remains responsible for validating the decoded graph and its schema version.
 */
class EnrollmentStateSnapshotCodec(
    private val json: Json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    },
) {
    fun encode(snapshot: EnrollmentStateSnapshot): String = json.encodeToString(snapshot)

    fun decode(raw: String): EnrollmentStateSnapshot? {
        if (raw.isBlank() || raw.length > MAX_SERIALIZED_LENGTH) return null
        return runCatching {
            json.decodeFromString<EnrollmentStateSnapshot>(raw)
        }.getOrNull()
    }

    private companion object {
        // Larger than the legal worst-case graph, while still bounding parser work for corrupt
        // or attacker-controlled storage content before it reaches the lifecycle validator.
        const val MAX_SERIALIZED_LENGTH = 128 * 1024 * 1024
    }
}

interface EnrollmentStateStore {
    suspend fun load(): EnrollmentStateSnapshot?

    suspend fun save(snapshot: EnrollmentStateSnapshot)
}

/**
 * Durable adapter for [EnrollmentLifecycle]. A valid primary wins; if an interrupted write left
 * the primary unreadable, a valid recovery document is promoted before it is returned. The store
 * never returns a partially decoded document and does not mutate the caller's lifecycle itself.
 */
class PersistentEnrollmentStateStore(
    private val storage: EnrollmentStateStorage,
    private val codec: EnrollmentStateSnapshotCodec = EnrollmentStateSnapshotCodec(),
) : EnrollmentStateStore {
    private val mutex = Mutex()

    override suspend fun load(): EnrollmentStateSnapshot? = mutex.withLock {
        val primaryRaw = storage.read()
        val primary = primaryRaw?.let(codec::decode)
        val recoveryRaw = storage.readRecovery()
        val recovery = recoveryRaw?.let(codec::decode)

        when {
            primary != null -> primary
            recovery != null -> {
                storage.writeAtomic(codec.encode(recovery))
                recovery
            }
            primaryRaw == null && recoveryRaw == null -> null
            else -> throw EnrollmentStateCorruptionException(
                "enrollment state storage is corrupt",
            )
        }
    }

    override suspend fun save(snapshot: EnrollmentStateSnapshot) = mutex.withLock {
        storage.writeAtomic(codec.encode(snapshot))
    }
}
