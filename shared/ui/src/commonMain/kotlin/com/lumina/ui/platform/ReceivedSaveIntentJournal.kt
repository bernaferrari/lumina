package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_review_interrupted_saves
import com.lumina.ui.text.uiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val MAX_RECEIVED_SAVE_INTENTS = 16
internal const val MAX_RECEIVED_SAVE_JOURNAL_BYTES = 65_536

/** Notices only: deliberately no source path, URI, process/native token or Save proof. */
@Serializable
internal data class ReceivedSaveIntentNotice(val id: String, val name: String, val destinationChosen: Boolean)

@Serializable
private data class ReceivedSaveIntentSnapshot(val version: Int, val entries: List<ReceivedSaveIntentNotice>)

/** Implementations own their private bounded disk read and atomic replacement. */
internal interface ReceivedSaveIntentStore {
    fun read(): ByteArray?
    fun replace(bytes: ByteArray)
}

/** One application owner serializes every disk transition; a fresh instance rereads disk.
 * This module has no reader/writer/provider operation and can never manufacture Saved.
 */
internal class ReceivedSaveIntentJournal(private val store: ReceivedSaveIntentStore) {
    private val lock = Mutex()
    private val json = Json { encodeDefaults = true }

    suspend fun notices(): List<ReceivedSaveIntentNotice> = withContext(Dispatchers.IO) {
        lock.withLock { read() }
    }

    /** Persist before launching the OS picker; never evict another interrupted notice. */
    suspend fun begin(id: String, name: String) = update { entries ->
        require(validId(id))
        check(entries.none { it.id == id }) { "Save request is already recorded." }
        if (entries.size >= MAX_RECEIVED_SAVE_INTENTS) {
            throw ReceivedFileExportFailure(uiText(Res.string.pio_review_interrupted_saves))
        }
        entries + ReceivedSaveIntentNotice(id, safeName(name), false)
    }

    /** An actual correlated picker result records uncertainty, never destination authority. */
    suspend fun markDestinationChosen(id: String): Boolean {
        var found = false
        update { entries ->
            entries.map {
                if (it.id == id) {
                    found = true
                    it.copy(destinationChosen = true)
                } else {
                    it
                }
            }
        }
        return found
    }

    /** A rejected picker removes only a still-unselected notice, never selected data. */
    suspend fun cancelUnselected(id: String) = update { entries ->
        entries.filterNot { it.id == id && !it.destinationChosen }
    }

    /** User acknowledgement or the actual successful-close path removes metadata only. */
    suspend fun acknowledge(id: String) = update { entries -> entries.filterNot { it.id == id } }

    private suspend fun update(transform: (List<ReceivedSaveIntentNotice>) -> List<ReceivedSaveIntentNotice>) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val before = read()
                val after = transform(before)
                validate(after)
                if (after != before) {
                    val bytes = json.encodeToString(ReceivedSaveIntentSnapshot(1, after)).encodeToByteArray()
                    check(bytes.size <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
                    store.replace(bytes)
                }
            }
        }

    private fun read(): List<ReceivedSaveIntentNotice> {
        val bytes = store.read() ?: return emptyList()
        check(bytes.size <= MAX_RECEIVED_SAVE_JOURNAL_BYTES)
        val snapshot = json.decodeFromString<ReceivedSaveIntentSnapshot>(bytes.decodeToString(throwOnInvalidSequence = true))
        check(snapshot.version == 1)
        validate(snapshot.entries)
        return snapshot.entries
    }

    private fun validate(entries: List<ReceivedSaveIntentNotice>) {
        check(entries.size <= MAX_RECEIVED_SAVE_INTENTS)
        check(entries.map { it.id }.toSet().size == entries.size)
        check(entries.all { validId(it.id) && it.name == safeName(it.name) })
    }

    private fun validId(id: String): Boolean = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(id)

    private fun safeName(name: String): String = receivedExportFileLeaf(name.filterNot { it.code < 32 || it.code == 127 })
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "Received file"
}
