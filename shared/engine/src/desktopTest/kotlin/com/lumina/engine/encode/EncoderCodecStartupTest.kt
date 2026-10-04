package com.lumina.engine.encode

import com.lumina.engine.codec.openStartedCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EncoderCodecStartupTest {
    @Test fun failedConfigurationReleasesTheOpenedCodecAndPreservesItsFailure() {
        val resource = Any()
        val configureFailure = IllegalStateException("configuration rejected")
        var releases = 0
        val failure = assertFailsWith<IllegalStateException> {
            openStartedCodec(
                open = { resource },
                configureAndStart = { throw configureFailure },
                releaseOnFailure = {
                    assertSame(resource, it)
                    releases++
                },
            )
        }
        assertSame(configureFailure, failure)
        assertEquals(1, releases, "the opened codec was lost before assignment")
    }

    @Test fun failedStartStillReleasesWhenCleanupAlsoFails() {
        val startFailure = IllegalStateException("start rejected")
        val cleanupFailure = IllegalStateException("release rejected")
        var configured = false
        var releases = 0
        val failure = assertFailsWith<IllegalStateException> {
            openStartedCodec(
                open = { Any() },
                configureAndStart = {
                    configured = true
                    throw startFailure
                },
                releaseOnFailure = {
                    releases++
                    throw cleanupFailure
                },
            )
        }
        assertTrue(configured)
        assertSame(startFailure, failure)
        assertEquals(listOf(cleanupFailure), failure.suppressed.toList())
        assertEquals(1, releases)
    }

    @Test fun successfulStartTransfersOwnershipWithoutReleasingTheCodec() {
        val resource = Any()
        var starts = 0
        var releases = 0
        val started = openStartedCodec(
            open = { resource },
            configureAndStart = { starts++ },
            releaseOnFailure = { releases++ },
        )
        assertSame(resource, started)
        assertEquals(1, starts)
        assertEquals(0, releases)
    }

    @Test fun failedOpenDoesNotConfigureOrReleaseAnUnownedCodec() {
        val openFailure = IllegalStateException("open rejected")
        var starts = 0
        var releases = 0
        val failure = assertFailsWith<IllegalStateException> {
            openStartedCodec<Any>(
                open = { throw openFailure },
                configureAndStart = { starts++ },
                releaseOnFailure = { releases++ },
            )
        }
        assertSame(openFailure, failure)
        assertEquals(0, starts)
        assertEquals(0, releases)
    }
}
