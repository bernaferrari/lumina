package com.lumina.engine.decode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecoderPacketMailboxTest {
    private fun packet(timestamp: Long, keyframe: Boolean = false, width: Int = 8, bytes: Int = 16) =
        EncodedVideoPacket(width, 8, timestamp, keyframe, ByteArray(bytes))

    @Test
    fun heldWorkerHasOneWakeAndDropsAWholeOverflowedReferenceChain() {
        val mailbox = DecoderPacketMailbox(false)
        var wakes = 0
        val admitted = mutableListOf<DecoderPacketMailbox.Work>()
        var recoveries = 0
        repeat(100) { index ->
            val result = mailbox.offer(packet(index.toLong(), keyframe = index == 0))
            if (result.schedule) wakes++
            if (result.recover) recoveries++
            result.work?.let(admitted::add)
            assertTrue(mailbox.queuedPackets <= 4)
        }
        assertEquals(1, wakes, "packets must not each retain a dispatcher closure")
        assertTrue(recoveries > 0)
        assertTrue(admitted.all { it.isCompleted })
        assertNull(mailbox.take().work, "dependent frames after overflow are unusable")
        assertNotNull(mailbox.offer(packet(101, keyframe = true)).work)
        assertNotNull(mailbox.offer(packet(102)).work)
        assertEquals(101L, mailbox.take().work?.packet?.timestampUs)
        assertEquals(102L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun newerKeyframeReplacesQueuedOlderChainWithoutKeepingItsInterframes() {
        val mailbox = DecoderPacketMailbox(false)
        val older = assertNotNull(mailbox.offer(packet(1, true)).work)
        val dependent = assertNotNull(mailbox.offer(packet(2)).work)
        mailbox.offer(packet(3, true))
        mailbox.offer(packet(4))
        assertTrue(older.isCompleted)
        assertTrue(dependent.isCompleted)
        assertEquals(3L, mailbox.take().work?.packet?.timestampUs)
        assertEquals(4L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun unavailableInputRetriesAheadOfItsDependentFrames() {
        val mailbox = DecoderPacketMailbox(false)
        mailbox.offer(packet(1, true))
        val first = assertNotNull(mailbox.take().work)
        mailbox.offer(packet(2))
        mailbox.offer(packet(3))
        assertFalse(mailbox.retry(first).recover)
        assertEquals(1L, mailbox.take().work?.packet?.timestampUs)
        assertEquals(2L, mailbox.take().work?.packet?.timestampUs)
        assertEquals(3L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun retryFromOlderChainCannotPrecedeANewerKeyframe() {
        val mailbox = DecoderPacketMailbox(false)
        mailbox.offer(packet(1, true))
        val first = assertNotNull(mailbox.take().work)
        mailbox.offer(packet(3, true))
        mailbox.retry(first)
        assertTrue(first.isCompleted)
        assertEquals(3L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun detachedBootstrapIsBoundedAndAttachmentRequiresAFreshReferenceChain() {
        val mailbox = DecoderPacketMailbox(true)
        repeat(100) { index -> assertFalse(mailbox.offer(packet(index.toLong(), true)).schedule) }
        assertEquals(0, mailbox.queuedPackets)
        val surface = Any()
        val attached = mailbox.attach(surface)
        assertTrue(attached.schedule)
        assertTrue(attached.recover)
        assertEquals(99L, mailbox.take().work?.packet?.timestampUs)
        assertNull(mailbox.offer(packet(100)).work, "packets between bootstrap and attachment were discarded")
        assertNotNull(mailbox.offer(packet(101, true)).work)
        assertNotNull(mailbox.offer(packet(102)).work)
    }

    @Test
    fun surfaceReplacementAndRetirementRejectAlreadyQueuedRenderCallbacks() {
        val mailbox = DecoderPacketMailbox(true)
        val oldSurface = Any()
        mailbox.attach(oldSurface)
        mailbox.offer(packet(1, true))
        val old = mailbox.take()
        var publications = 0
        val oldHook = { mailbox.publishIfCurrent(old.epoch, oldSurface) { publications++ } }
        oldHook()
        assertEquals(1, publications)
        val replacement = Any()
        mailbox.attach(replacement)
        oldHook()
        assertEquals(1, publications)
        mailbox.offer(packet(2, true))
        val current = mailbox.take()
        mailbox.retire()
        mailbox.publishIfCurrent(current.epoch, replacement) { publications++ }
        assertEquals(1, publications)
        assertFalse(mailbox.hasSurface)
        assertNull(mailbox.offer(packet(3, true)).work)
    }

    @Test
    fun timeoutFromRetiredEpochCannotDiscardReplacementWork() {
        val mailbox = DecoderPacketMailbox(false)
        mailbox.offer(packet(1, true))
        val old = assertNotNull(mailbox.take().work)
        mailbox.offer(packet(2, true, width = 16))
        assertFalse(mailbox.invalidate(old.epoch).recover)
        assertEquals(2L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun timeoutFromOlderReferenceChainCannotDiscardItsNewerKeyframe() {
        val mailbox = DecoderPacketMailbox(false)
        mailbox.offer(packet(1, true))
        val old = assertNotNull(mailbox.take().work)
        mailbox.offer(packet(2, true))
        assertFalse(mailbox.invalidate(old).recover)
        assertEquals(2L, mailbox.take().work?.packet?.timestampUs)
    }

    @Test
    fun detachClearsQueuedCompletionsAndSameSurfaceDoesNotRecreateAChain() {
        val mailbox = DecoderPacketMailbox(true)
        val surface = Any()
        mailbox.attach(surface)
        val accepted = assertNotNull(mailbox.offer(packet(1, true)).work)
        assertFalse(mailbox.attach(surface).recover)
        assertFalse(accepted.isCompleted)
        mailbox.attach(null)
        assertTrue(accepted.isCompleted)
        assertNull(mailbox.take().work)
    }

    @Test
    fun queuedBytesAndMalformedPacketsHaveBoundedAdmission() {
        val mailbox = DecoderPacketMailbox(false)
        val keyframe = assertNotNull(mailbox.offer(packet(1, true, bytes = 8 * 1024 * 1024)).work)
        val dependent = assertNotNull(mailbox.offer(packet(2, bytes = 8 * 1024 * 1024)).work)
        assertTrue(mailbox.offer(packet(3)).recover)
        assertTrue(keyframe.isCompleted)
        assertTrue(dependent.isCompleted)
        assertEquals(0, mailbox.queuedPackets)
        assertTrue(mailbox.offer(packet(4, true, width = -1)).recover)
        assertNull(mailbox.offer(packet(5)).work)
    }

    @Test
    fun producerRacingWorkerCompletionStillSchedulesOnlyOneNextWake() {
        val mailbox = DecoderPacketMailbox(false)
        assertTrue(mailbox.offer(packet(1, true)).schedule)
        mailbox.take().work?.finish()
        assertFalse(mailbox.finishWake(false))
        assertTrue(mailbox.offer(packet(2)).schedule)
        assertFalse(mailbox.offer(packet(3)).schedule)
        mailbox.take()
        assertTrue(mailbox.finishWake(false))
    }
}
