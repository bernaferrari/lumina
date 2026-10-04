package com.lumina.engine.protocol

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** One connection's bounded icon cache. Only decorative requests share this
 * mutex: input, snapshots and control leases never wait for an icon load. */
internal class CompanionAssetResolver(
    private val isCurrent: () -> Boolean,
    private val maxEntries: Int = 256,
    private val maxBytes: Int = 2 * 1024 * 1024,
    private val request: suspend (List<String>) -> DesktopCompanionAssetBatch,
) {
    private data class Entry(val asset: DesktopCompanionAsset?, val created: TimeMark = TimeSource.Monotonic.markNow())
    init {
        require(maxEntries > 0 && maxBytes > 0)
    }
    private val requests = Mutex()
    private val cache = linkedMapOf<String, Entry>()
    private var residentBytes = 0

    suspend fun load(hashes: List<String>): List<DesktopCompanionAsset> = requests.withLock {
        requireCurrent()
        if (hashes.size > 256 || hashes.any { it.length != 40 || it.any { c -> c !in '0'..'9' && c !in 'a'..'f' } }) {
            throw FailedProtocolOperation("Icon content addresses are invalid")
        }
        val wanted = hashes.distinct()
        val found = linkedMapOf<String, DesktopCompanionAsset>()
        val missing = wanted.filter { hash ->
            val entry = cache.remove(hash)
            if (entry != null && (entry.asset != null || entry.created.elapsedNow().inWholeSeconds < 5)) {
                cache[hash] = entry
                entry.asset?.let { found[hash] = it }
                false
            } else {
                entry?.asset?.let { residentBytes -= it.dataBase64.length }
                true
            }
        }
        for (chunk in missing.chunked(8)) {
            var pending = chunk
            while (pending.isNotEmpty()) {
                requireCurrent()
                val batch = request(pending)
                requireCurrent() // A late reply must never populate a replacement session.
                validate(batch, pending)
                batch.assets.forEach { asset ->
                    val hash = requireNotNull(asset.hash)
                    found[hash] = asset
                    store(hash, asset)
                }
                val delivered = batch.assets.mapNotNull { it.hash }.toSet()
                (pending - delivered - batch.deferred.toSet()).forEach { store(it, null) }
                pending = batch.deferred
            }
        }
        requireCurrent()
        wanted.mapNotNull(found::get)
    }

    private fun requireCurrent() {
        if (!isCurrent()) throw UnavailableProtocolOperation("The session connection is unavailable.")
    }

    private fun validate(batch: DesktopCompanionAssetBatch, pending: List<String>) {
        val hashes = batch.assets.map { it.hash } + batch.deferred
        if (hashes.size > 8 ||
            hashes.any { it !in pending } ||
            hashes.distinct().size != hashes.size ||
            batch.deferred.size >= pending.size ||
            batch.assets.sumOf { it.dataBase64.length } > 64 * 1024 ||
            batch.assets.any {
                it.dataBase64.isEmpty() ||
                    it.mimeType != "image/png" ||
                    it.kind !in setOf("app_icon", "menu_glyph") ||
                    it.width !in 1..64 ||
                    it.height !in 1..64
            }
        ) {
            throw FailedProtocolOperation("The computer returned an invalid icon batch")
        }
    }

    private fun store(hash: String, asset: DesktopCompanionAsset?) {
        cache.remove(hash)?.asset?.let { residentBytes -= it.dataBase64.length }
        cache[hash] = Entry(asset)
        residentBytes += asset?.dataBase64?.length ?: 0
        while (cache.size > maxEntries || residentBytes > maxBytes) {
            val oldest = cache.entries.first()
            residentBytes -= oldest.value.asset?.dataBase64?.length ?: 0
            cache.remove(oldest.key)
        }
    }
}
