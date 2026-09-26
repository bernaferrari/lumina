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

    @Test fun lateAcknowledgmentForAClearsOnlyA() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("a"))
        records = recordTextSubmission(records, "desktop", pending("b"))
        records = recordTextSubmission(records, "desktop", pending("c"))

        val afterLateAckForA = acknowledgeTextSubmission(records, "desktop", "a")

        assertEquals(listOf("b", "c"), afterLateAckForA.getValue("desktop").map { it.opId })
        // An ack for an unknown or already-cleared id changes nothing.
        assertEquals(afterLateAckForA, acknowledgeTextSubmission(afterLateAckForA, "desktop", "a"))
    }

    @Test fun acknowledgingTheLastRecordDropsTheTargetEntry() {
        var records = recordTextSubmission(emptyMap(), "desktop", pending("only"))
        records = acknowledgeTextSubmission(records, "desktop", "only")
        assertTrue(records.isEmpty())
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
}
