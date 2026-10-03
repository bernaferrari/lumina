package com.lumina.engine.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class CompanionSnapshotCacheTest {
    private fun snapshot(message: String, video: Boolean = true) =
        DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = video, message = message)

    @Test
    fun lateReadCannotReplaceNewerCommandState() {
        val cache = CompanionSnapshotCache().apply { reset(1) }
        val read = cache.begin(1)
        val command = cache.begin(1)
        val current = snapshot("after command")
        cache.complete(command, current)
        assertEquals(current, cache.complete(read, snapshot("before command")))
        assertEquals(current, cache.current())
    }

    @Test
    fun reconnectRejectsPendingRepliesAndVideoAcknowledgements() {
        val cache = CompanionSnapshotCache().apply { reset(1) }
        val old = cache.begin(1)
        cache.reset(2)
        assertFailsWith<UnavailableProtocolOperation> { cache.complete(old, snapshot("old connection")) }
        assertFailsWith<UnavailableProtocolOperation> { cache.setVideoEnabled(old, false) }
        assertNull(cache.current())
    }

    @Test
    fun catalogReuseUsesTheSnapshotCapturedByThatRequest() {
        val cache = CompanionSnapshotCache().apply { reset(1) }
        val catalog = snapshot("catalog").copy(catalogRevision = "catalog-v1-a", capabilities = listOf("apps"))
        cache.complete(cache.begin(1), catalog)
        val first = cache.begin(1)
        val second = cache.begin(1)
        val projected = snapshot("newest").copy(catalogRevision = catalog.catalogRevision, catalogUnchanged = true)
        val restored = cache.complete(second, projected)
        assertEquals(listOf("apps"), restored.capabilities)
        assertEquals(restored, cache.complete(first, catalog.copy(message = "late")))
    }

    @Test
    fun videoAcknowledgementBeforeFirstSnapshotKeepsTheCatalogAndConfirmedMode() {
        val cache = CompanionSnapshotCache().apply { reset(1) }
        val read = cache.begin(1)
        cache.setVideoEnabled(cache.begin(1), false)
        val first = cache.complete(read, snapshot("first catalog"))
        assertEquals("first catalog", first.message)
        assertEquals(false, first.videoEnabled)
        assertEquals(true, cache.complete(cache.begin(1), snapshot("later authoritative state")).videoEnabled)
    }
}
