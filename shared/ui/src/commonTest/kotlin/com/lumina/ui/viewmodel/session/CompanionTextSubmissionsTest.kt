package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionTextSubmissionsTest {
    private fun pending(opId: String, text: String = "draft $opId") = SessionTextSubmission(
        opId = opId,
        text = text,
        route = SessionTextRoute.COMPANION,
        state = SessionTextDeliveryState.SentUnacknowledged,
    )

    @Test fun secondSubmissionIsRetainedBesideTheFirstInOrder() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("a"))
        records = recordTextSubmission(records, "desktop", pending("b"))

        assertEquals(listOf("a", "b"), records.getValue("desktop").map { it.opId })
        assertEquals(2, records.getValue("desktop").size)
    }

    @Test fun submissionsForDifferentTargetsNeverMix() {
        var records = recordTextSubmission(emptyMap(), "0x1", pending("a"))
        records = recordTextSubmission(records, "0x2", pending("b"))

        assertEquals(listOf("a"), records.getValue("0x1").map { it.opId })
        assertEquals(listOf("b"), records.getValue("0x2").map { it.opId })
    }

    @Test fun lateAcknowledgmentForADeliversOnlyA() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("a"))
        records = recordTextSubmission(records, "desktop", pending("b"))
        records = recordTextSubmission(records, "desktop", pending("c"))

        val afterLateAckForA = acknowledgeTextSubmission(records, "desktop", "a")

        // An acknowledgment settles exactly its own record - as resolved
        // Delivered history, not by vanishing (it stays visible behind the
        // activity toggle until trimmed).
        assertEquals(listOf("a", "b", "c"), afterLateAckForA.getValue("desktop").map { it.opId })
        assertEquals(SessionTextDeliveryState.Delivered, afterLateAckForA.getValue("desktop").first().state)
        // An ack for an unknown or already-delivered id changes nothing.
        assertEquals(afterLateAckForA, acknowledgeTextSubmission(afterLateAckForA, "desktop", "a"))
    }

    @Test fun acknowledgingTheLastRecordKeepsItAsDeliveredHistory() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("only"))
        records = acknowledgeTextSubmission(records, "desktop", "only")
        assertEquals(listOf(SessionTextDeliveryState.Delivered), records.getValue("desktop").map { it.state })
    }

    @Test fun aTerminalUnmatchedResponseQuietsTheSendingRecord() {
        var records = recordTextSubmission(
            emptyMap(),
            "desktop",
            pending("a").copy(state = SessionTextDeliveryState.Sending),
        )
        records = markTextSentUnacknowledged(records, "desktop", "a")
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, records.getValue("desktop").single().state)
        // Already settled records are untouched.
        assertEquals(records, markTextSentUnacknowledged(records, "desktop", "a"))
    }

    @Test fun failureTransitionsOnlyTheMatchingRecord() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("a"))
        records = recordTextSubmission(records, "desktop", pending("b"))
        records = failTextSubmission(records, "desktop", "b", "Connection reset")

        val byId = records.getValue("desktop").associateBy { it.opId }
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, byId.getValue("a").state)
        assertEquals(SessionTextDeliveryState.Failed("Connection reset"), byId.getValue("b").state)
    }

    @Test fun editRemovesItsOwnRecordOnly() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("a"))
        records = recordTextSubmission(records, "desktop", pending("b"))
        records = dismissTextSubmission(records, "desktop", "a")

        assertEquals(listOf("b"), records.getValue("desktop").map { it.opId })
    }

    @Test fun bookkeepingIsBoundedPerTargetAndOverall() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET + 3) { index ->
            records = recordTextSubmission(records, "desktop", pending("op-$index"))
        }
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, records.getValue("desktop").size)
        assertEquals(
            (3 until MAX_TEXT_SUBMISSIONS_PER_TARGET + 3).map { "op-$it" },
            records.getValue("desktop").map { it.opId },
            "The oldest submissions are dropped first",
        )

        var manyTargets = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS + 2) { index ->
            manyTargets = recordTextSubmission(manyTargets, "target-$index", pending("op-$index"))
        }
        assertEquals(MAX_TEXT_SUBMISSION_TARGETS, manyTargets.size)
        assertTrue("target-0" !in manyTargets && "target-1" !in manyTargets)
    }

    @Test fun oversizedTextIsRejectedClientSideWithTheLimitInTheMessage() {
        assertNull(companionTextLimitReason("short text"))
        assertNull(
            companionTextLimitReason("é".repeat(COMPANION_MAX_TEXT_BYTES / 2)),
            "Multibyte text at exactly the byte limit is allowed",
        )

        val reason = companionTextLimitReason("x".repeat(COMPANION_MAX_TEXT_BYTES + 1))
        assertTrue(reason!!.contains("$COMPANION_MAX_TEXT_BYTES"), "The limit must be in the message: $reason")
    }

    @Test fun fullTargetRejectsNewSubmissionsOnlyWhileAllRecordsAreUnresolved() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            records = recordTextSubmission(records, "desktop", pending("op-$index"))
        }
        val reason = textSubmissionCapacityReason(records, "desktop")
        assertTrue(reason != null && reason.contains("Delivery history is full"), "actionable reason: $reason")

        records = acknowledgeTextSubmission(records, "desktop", "op-0")
        assertNull(textSubmissionCapacityReason(records, "desktop"))
        records = failTextSubmission(records, "desktop", "op-1", "broken pipe")
        assertNull(textSubmissionCapacityReason(records, "desktop"))
    }

    @Test fun mapLevelCapacityRejectsOnlyWhenNoTargetIsFullyResolved() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS) { index ->
            records = recordTextSubmission(records, "target-$index", pending("op-$index"))
        }
        val reason = textSubmissionCapacityReason(records, "target-new")
        assertTrue(reason != null && reason.contains("Delivery history is full"), "map-level reason: $reason")

        records = acknowledgeTextSubmission(records, "target-0", "op-0")
        assertNull(textSubmissionCapacityReason(records, "target-new"))
    }

    @Test fun resolvedRecordTrimmingStillBoundsMemory() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET - 1) { index ->
            records = recordTextSubmission(records, "desktop", pending("unresolved-$index"))
        }
        records = recordTextSubmission(records, "desktop", pending("settled").copy(state = SessionTextDeliveryState.Delivered))

        records = recordTextSubmission(records, "desktop", pending("newest"))

        val ids = records.getValue("desktop").map { it.opId }
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, ids.size)
        assertTrue(!ids.contains("settled"), "the resolved record is the one trimmed")
        assertTrue(ids.contains("unresolved-0"), "unresolved records are never silently dropped")
        assertTrue(ids.contains("newest"))
    }

    @Test fun mapEvictionTakesOnlyFullyResolvedTargets() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS) { index ->
            records = recordTextSubmission(records, "target-$index", pending("op-$index"))
        }
        records = acknowledgeTextSubmission(records, "target-0", "op-0")
        records = recordTextSubmission(records, "target-1", pending("op-1b"))
        records = acknowledgeTextSubmission(records, "target-1", "op-1")

        records = recordTextSubmission(records, "target-fresh", pending("fresh-op"))

        assertTrue(!records.containsKey("target-0"), "the fully-resolved target is evicted")
        assertTrue(records.containsKey("target-1"), "a target holding unresolved work is never evicted")
        assertTrue(records.containsKey("target-fresh"))
        assertEquals(MAX_TEXT_SUBMISSION_TARGETS, records.size)
    }

    @Test fun literalLimitReasonNamesTheSixteenKiBBound() {
        assertNull(literalTextLimitReason("short"))
        assertNull(literalTextLimitReason("é".repeat(LITERAL_MAX_TEXT_BYTES / 2)), "exactly at the byte limit is allowed")
        val reason = literalTextLimitReason("x".repeat(LITERAL_MAX_TEXT_BYTES + 1))
        assertTrue(reason!!.contains("$LITERAL_MAX_TEXT_BYTES"), "the limit must be in the message: $reason")
    }

    @Test fun staleDestinationReasonNamesTheCurrentTarget() {
        assertTrue(staleDestinationReason("0xdef").contains("0xdef"))
        assertTrue(staleDestinationReason(null).contains("no window"), "an unconfirmable focus is said plainly")
        assertTrue(staleDestinationReason("  ").contains("no window"))
    }
}
