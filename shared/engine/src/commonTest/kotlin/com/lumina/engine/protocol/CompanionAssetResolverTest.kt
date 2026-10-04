package com.lumina.engine.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CompanionAssetResolverTest {
    private fun hash(n: Int) = n.toString(16).padStart(40, '0')
    private fun asset(n: Int) = DesktopCompanionAsset("app_icon", "image/png", "AQID", 64, 64, hash(n))

    @Test fun repeated_visible_icons_reuse_cache_and_deferred_assets_make_progress() = runBlocking<Unit> {
        val calls = mutableListOf<List<String>>()
        val loader = CompanionAssetResolver({ true }) { hashes ->
            calls += hashes
            DesktopCompanionAssetBatch(listOf(asset(hashes.first().takeLast(1).toInt(16))), hashes.drop(1))
        }
        assertEquals(listOf(asset(1), asset(2)), loader.load(listOf(hash(1), hash(2))))
        assertEquals(listOf(listOf(hash(1), hash(2)), listOf(hash(2))), calls)
        assertEquals(listOf(asset(2), asset(1)), loader.load(listOf(hash(2), hash(1))))
        assertEquals(2, calls.size)
    }

    @Test fun reconnect_rejects_late_reply_without_caching_it() = runBlocking<Unit> {
        var current = true
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val loader = CompanionAssetResolver({ current }) {
            started.complete(Unit)
            release.await()
            DesktopCompanionAssetBatch(listOf(asset(1)))
        }
        val pending = async { runCatching { loader.load(listOf(hash(1))) } }
        started.await()
        current = false
        release.complete(Unit)
        assertIs<UnavailableProtocolOperation>(pending.await().exceptionOrNull())
    }

    @Test fun unrelated_assets_and_nonprogressing_deferrals_are_rejected() = runBlocking<Unit> {
        val wrong = CompanionAssetResolver({ true }) { DesktopCompanionAssetBatch(listOf(asset(2))) }
        assertFailsWith<FailedProtocolOperation> { wrong.load(listOf(hash(1))) }
        val parked = CompanionAssetResolver({ true }) { hashes -> DesktopCompanionAssetBatch(emptyList(), hashes) }
        assertFailsWith<FailedProtocolOperation> { parked.load(listOf(hash(1))) }
    }

    @Test fun batches_and_resident_cache_remain_bounded() = runBlocking<Unit> {
        val calls = mutableListOf<List<String>>()
        val loader = CompanionAssetResolver({ true }, maxEntries = 2, maxBytes = 8) { hashes ->
            calls += hashes
            DesktopCompanionAssetBatch(hashes.map { hash -> asset(hash.takeLast(1).toInt(16)) })
        }
        loader.load((1..9).map(::hash))
        assertTrue(calls.all { it.size <= 8 })
        loader.load(listOf(hash(1)))
        assertEquals(listOf(hash(1)), calls.last(), "Evicted assets must reload instead of retaining an unbounded cache")
    }
}
