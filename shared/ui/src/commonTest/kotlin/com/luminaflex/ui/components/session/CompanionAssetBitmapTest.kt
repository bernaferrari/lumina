package com.luminaflex.ui.components.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val ONE_BY_ONE_PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

class CompanionAssetBitmapCacheTest {
    @Test
    fun unchangedAssetReusesDecodedBitmapButMetadataChangesDoNot() {
        clearCompanionAssetBitmapCacheForTest()
        try {
            val first = assertNotNull(decodeCompanionIcon(ONE_BY_ONE_PNG, "image/png", 1, 1))
            val second = assertNotNull(decodeCompanionIcon(ONE_BY_ONE_PNG, "image/png", 1, 1))
            assertSame(first, second)

            val changedMetadata = assertNotNull(decodeCompanionIcon(ONE_BY_ONE_PNG, "image/png", 2, 1))
            assertNotSame(first, changedMetadata)
        } finally {
            clearCompanionAssetBitmapCacheForTest()
        }
    }

    @Test
    fun malformedOrOversizedAssetsDoNotEnterCache() {
        clearCompanionAssetBitmapCacheForTest()
        try {
            assertNull(decodeCompanionIcon("not base64", "image/png", 1, 1))
            assertNull(decodeCompanionIcon("AAAA", "image/png", 1, 1))
            assertNull(decodeCompanionIcon("A".repeat(((32 * 1024 + 2) / 3) * 4 + 1), "image/png", 1, 1))
            assertEquals(0, companionAssetBitmapCacheEntryCountForTest())
            assertEquals(0L, companionAssetBitmapCacheInputBytesForTest())
            assertEquals(0L, companionAssetBitmapCacheDecodedBytesForTest())
        } finally {
            clearCompanionAssetBitmapCacheForTest()
        }
    }

    @Test
    fun cacheStaysWithinCountAndByteBounds() {
        clearCompanionAssetBitmapCacheForTest()
        try {
            repeat(COMPANION_ASSET_CACHE_MAX_ENTRIES + 8) { index ->
                assertNotNull(decodeCompanionIcon(ONE_BY_ONE_PNG, "image/png", index + 1, index + 1))
            }

            assertEquals(COMPANION_ASSET_CACHE_MAX_ENTRIES, companionAssetBitmapCacheEntryCountForTest())
            assertTrue(companionAssetBitmapCacheInputBytesForTest() <= COMPANION_ASSET_CACHE_MAX_INPUT_BYTES)
            assertTrue(companionAssetBitmapCacheDecodedBytesForTest() <= COMPANION_ASSET_CACHE_MAX_DECODED_BYTES)
        } finally {
            clearCompanionAssetBitmapCacheForTest()
        }
    }
}
