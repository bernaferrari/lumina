package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_delivery_history_is_full_clear_or
import com.lumina.ui.res.msg_delivery_history_is_full_for_too
import com.lumina.ui.res.msg_text_is_too_long_for_the
import com.lumina.ui.res.msg_text_is_too_long_to_type
import com.lumina.ui.res.msg_the_destination_changed_is_focused_now
import com.lumina.ui.res.msg_the_destination_changed_no_window_is
import com.lumina.ui.text.assertText
import com.lumina.ui.text.isText
import com.lumina.ui.text.verbatim
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionTextSubmissionsTest {
    private fun pending(opId: String, text: String = "draft $opId") = SessionTextSubmission(
        opId = opId,
        text = text,
        route = SessionTextRoute.COMPANION,
        state = SessionTextDeliveryState.SentUnacknowledged,
    )

    /** Strict append: admissions under the bounds always succeed in these fixtures. */
    private fun admit(
        records: Map<String, List<SessionTextSubmission>>,
        target: String,
        submission: SessionTextSubmission,
    ): Map<String, List<SessionTextSubmission>> = recordTextSubmission(records, target, submission)!!

    @Test fun secondSubmissionIsRetainedBesideTheFirstInOrder() {
        var records = admit(emptyMap(), "desktop", pending("a"))
        records = admit(records, "desktop", pending("b"))

        assertEquals(listOf("a", "b"), records.getValue("desktop").map { it.opId })
        assertEquals(2, records.getValue("desktop").size)
    }

    @Test fun submissionsForDifferentTargetsNeverMix() {
        var records = admit(emptyMap(), "0x1", pending("a"))
        records = admit(records, "0x2", pending("b"))

        assertEquals(listOf("a"), records.getValue("0x1").map { it.opId })
        assertEquals(listOf("b"), records.getValue("0x2").map { it.opId })
    }

    @Test fun lateAcknowledgmentForADeliversOnlyA() {
        var records = admit(emptyMap(), "desktop", pending("a"))
        records = admit(records, "desktop", pending("b"))
        records = admit(records, "desktop", pending("c"))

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
        var records = admit(emptyMap(), "desktop", pending("only"))
        records = acknowledgeTextSubmission(records, "desktop", "only")
        assertEquals(listOf(SessionTextDeliveryState.Delivered), records.getValue("desktop").map { it.state })
    }

    @Test fun aTerminalUnmatchedResponseQuietsTheSendingRecord() {
        var records = admit(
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
        var records = admit(emptyMap(), "desktop", pending("a"))
        records = admit(records, "desktop", pending("b"))
        records = failTextSubmission(records, "desktop", "b", verbatim("Connection reset"))

        val byId = records.getValue("desktop").associateBy { it.opId }
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, byId.getValue("a").state)
        assertEquals(SessionTextDeliveryState.Failed(verbatim("Connection reset")), byId.getValue("b").state)
    }

    @Test fun editRemovesItsOwnRecordOnly() {
        var records = admit(emptyMap(), "desktop", pending("a"))
        records = admit(records, "desktop", pending("b"))
        records = dismissTextSubmission(records, "desktop", "a")

        assertEquals(listOf("b"), records.getValue("desktop").map { it.opId })
    }

    @Test fun boundedPerTargetRefusesWhenOnlyUnresolvedWorkRemains() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            records = admit(records, "desktop", pending("op-$index"))
        }
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, records.getValue("desktop").size)

        // The list is full of unresolved work: the append REFUSES (null) and
        // the records are untouched — never a silent eviction of the oldest
        // unresolved record.
        assertNull(recordTextSubmission(records, "desktop", pending("op-overflow")))
        assertEquals(
            (0 until MAX_TEXT_SUBMISSIONS_PER_TARGET).map { "op-$it" },
            records.getValue("desktop").map { it.opId },
        )
    }

    @Test fun mapBoundRefusesWhenNoTargetIsFullySettled() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS) { index ->
            records = admit(records, "target-$index", pending("op-$index"))
        }
        assertNull(
            recordTextSubmission(records, "target-fresh", pending("fresh-op")),
            "no fully-settled target can be evicted, so the append refuses",
        )
        assertFalse("target-fresh" in records)
        assertEquals(MAX_TEXT_SUBMISSION_TARGETS, records.size)
    }

    @Test fun oversizedTextIsRejectedClientSideWithTheLimitInTheMessage() {
        assertNull(companionTextLimitReason("short text"))
        assertNull(
            companionTextLimitReason("é".repeat(COMPANION_MAX_TEXT_BYTES / 2)),
            "Multibyte text at exactly the byte limit is allowed",
        )

        val reason = companionTextLimitReason("x".repeat(COMPANION_MAX_TEXT_BYTES + 1))
        assertText(Res.string.msg_text_is_too_long_for_the, reason, COMPANION_MAX_TEXT_BYTES, message = "The limit is in the message")
    }

    @Test fun fullTargetRejectsNewSubmissionsOnlyWhileNoRecordIsTrimEligible() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            records = admit(records, "desktop", pending("op-$index"))
        }
        val reason = textSubmissionCapacityReason(records, "desktop")
        assertText(Res.string.msg_delivery_history_is_full_clear_or, reason, message = "actionable reason")

        records = acknowledgeTextSubmission(records, "desktop", "op-0")
        assertNull(textSubmissionCapacityReason(records, "desktop"), "a settled-good record is trim-eligible")

        // FAILED work is user-owned: it never frees capacity by itself.
        records = failTextSubmission(records, "desktop", "op-1", verbatim("broken pipe"))
        assertNull(
            textSubmissionCapacityReason(records, "desktop"),
            "the settled record still admits; the failed one does not trim anything but does not block either",
        )

        var allFailed = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            allFailed = failTextSubmission(admit(allFailed, "desktop", pending("f-$index")), "desktop", "f-$index", verbatim("broken pipe"))
        }
        assertTrue(textSubmissionCapacityReason(allFailed, "desktop") != null, "a target full of failed work refuses admissions")
    }

    @Test fun settlingAReservedRecordTransitionsOnlyItsOwnOpId() {
        var records = admit(emptyMap(), "desktop", pending("a").copy(state = SessionTextDeliveryState.Sending))
        records = admit(records, "desktop", pending("b"))

        val settled = settleReservedTextSubmission(
            records,
            dismissedOpIds = emptySet(),
            target = "desktop",
            submission = pending("a").copy(state = SessionTextDeliveryState.Failed(verbatim("route lost"))),
            quietSent = false,
        )

        val byId = settled.getValue("desktop").associateBy { it.opId }
        assertEquals(SessionTextDeliveryState.Failed(verbatim("route lost")), byId.getValue("a").state)
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, byId.getValue("b").state)

        val quiet = settleReservedTextSubmission(
            records,
            dismissedOpIds = emptySet(),
            target = "desktop",
            submission = pending("a"),
            quietSent = true,
        )
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, quiet.getValue("desktop").single { it.opId == "a" }.state)
    }

    @Test fun settlingAVanishedRecordRestoresTheTextAfterAWipe() {
        // The history was wiped mid-delivery (auto-reconnect): the composer's
        // draft is long cleared, so the settle re-inserts the only copy.
        val restored = settleReservedTextSubmission(
            records = emptyMap(),
            dismissedOpIds = emptySet(),
            target = "desktop",
            submission = pending("gone").copy(text = "hello", state = SessionTextDeliveryState.SentUnacknowledged),
            quietSent = true,
        )

        val record = restored.getValue("desktop").single()
        assertEquals("hello", record.text)
        assertEquals(SessionTextDeliveryState.SentUnacknowledged, record.state)
    }

    @Test fun settlingAVanishedRecordRespectsAnExplicitUserDiscard() {
        val restored = settleReservedTextSubmission(
            records = emptyMap(),
            dismissedOpIds = setOf("gone"),
            target = "desktop",
            submission = pending("gone").copy(text = "hello"),
            quietSent = true,
        )

        assertTrue("desktop" !in restored, "a user-discarded record is never resurrected")
    }

    @Test fun failingAnUnknownOperationIdNeverPlantsAnEmptyTarget() {
        var records = admit(emptyMap(), "desktop", pending("a"))

        records = failTextSubmission(records, "fresh-target", "unknown", verbatim("boom"))
        assertTrue("fresh-target" !in records, "an unknown opId does not create a target list")

        records = failTextSubmission(records, "desktop", "unknown", verbatim("boom"))
        assertEquals(listOf(SessionTextDeliveryState.SentUnacknowledged), records.getValue("desktop").map { it.state })
    }

    @Test fun mapLevelCapacityRejectsOnlyWhenNoTargetIsFullySettled() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS) { index ->
            records = admit(records, "target-$index", pending("op-$index"))
        }
        val reason = textSubmissionCapacityReason(records, "target-new")
        assertText(Res.string.msg_delivery_history_is_full_for_too, reason, message = "map-level reason")

        records = acknowledgeTextSubmission(records, "target-0", "op-0")
        assertNull(textSubmissionCapacityReason(records, "target-new"))
    }

    @Test fun reservationRefusesExactlyWhenTheStrictAppendWould() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            records = admit(records, "desktop", pending("op-$index"))
        }
        val refused = reserveTextSubmission(records, "desktop", pending("new"))
        assertTrue(
            refused is TextSubmissionReservation.Refused && refused.reason.isText(Res.string.msg_delivery_history_is_full_clear_or),
            "the atomic gate refuses with the actionable copy: $refused",
        )
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, records.getValue("desktop").size)

        records = acknowledgeTextSubmission(records, "desktop", "op-0")
        val reserved = reserveTextSubmission(records, "desktop", pending("new")) as TextSubmissionReservation.Reserved
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, reserved.records.getValue("desktop").size)
        assertTrue(reserved.records.getValue("desktop").none { it.opId == "op-0" }, "only the settled record is trimmed")
        assertTrue(reserved.records.getValue("desktop").any { it.opId == "new" })
    }

    @Test fun failedRecordsAreNeverSilentlyRemovedAndOneDismissalFreesExactlyOneSlot() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET) { index ->
            records = failTextSubmission(admit(records, "desktop", pending("f-$index")), "desktop", "f-$index", verbatim("broken pipe"))
        }

        // Eight failed records: a new submission is rejected and NOTHING is removed.
        assertNull(recordTextSubmission(records, "desktop", pending("more")))
        assertText(Res.string.msg_delivery_history_is_full_clear_or, textSubmissionCapacityReason(records, "desktop"))
        assertEquals(
            (0 until MAX_TEXT_SUBMISSIONS_PER_TARGET).map { "f-$it" },
            records.getValue("desktop").map { it.opId },
        )

        // The user dismisses one record: exactly one slot frees.
        records = dismissTextSubmission(records, "desktop", "f-0")
        assertNull(textSubmissionCapacityReason(records, "desktop"))
        records = admit(records, "desktop", pending("after-dismiss"))
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, records.getValue("desktop").size)
        assertTrue(records.getValue("desktop").any { it.opId == "after-dismiss" })
    }

    @Test fun resolvedRecordTrimmingStillBoundsMemory() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET - 1) { index ->
            records = admit(records, "desktop", pending("unresolved-$index"))
        }
        records = admit(records, "desktop", pending("settled").copy(state = SessionTextDeliveryState.Delivered))

        records = admit(records, "desktop", pending("newest"))

        val ids = records.getValue("desktop").map { it.opId }
        assertEquals(MAX_TEXT_SUBMISSIONS_PER_TARGET, ids.size)
        assertTrue(!ids.contains("settled"), "the resolved record is the one trimmed")
        assertTrue(ids.contains("unresolved-0"), "unresolved records are never silently dropped")
        assertTrue(ids.contains("newest"))
    }

    @Test fun failedRecordsAreNotTrimEligibleEvenBesideSettledOnes() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSIONS_PER_TARGET - 2) { index ->
            records = admit(records, "desktop", pending("unresolved-$index"))
        }
        records = admit(records, "desktop", pending("delivered").copy(state = SessionTextDeliveryState.Delivered))
        records = failTextSubmission(admit(records, "desktop", pending("failed")), "desktop", "failed", verbatim("route lost"))

        records = admit(records, "desktop", pending("newest"))

        val ids = records.getValue("desktop").map { it.opId }
        assertTrue(!ids.contains("delivered"), "the settled-good record is trimmed first")
        assertTrue(ids.contains("failed"), "failed work is user-owned and never silently removed")
        assertTrue(ids.contains("newest"))
    }

    @Test fun mapEvictionTakesOnlyFullySettledTargets() {
        var records = emptyMap<String, List<SessionTextSubmission>>()
        repeat(MAX_TEXT_SUBMISSION_TARGETS) { index ->
            records = admit(records, "target-$index", pending("op-$index"))
        }
        // Only target-0 becomes fully settled (its single record acknowledged);
        // target-1 holds a FAILED record — user-owned, not evictable.
        records = acknowledgeTextSubmission(records, "target-0", "op-0")
        records = failTextSubmission(records, "target-1", "op-1", verbatim("route lost"))

        records = admit(records, "target-fresh", pending("fresh-op"))

        assertTrue(!records.containsKey("target-0"), "the fully-settled target is evicted")
        assertTrue(records.containsKey("target-1"), "a target holding failed work is never evicted")
        assertTrue(records.containsKey("target-fresh"))
        assertEquals(MAX_TEXT_SUBMISSION_TARGETS, records.size)
    }

    @Test fun literalLimitReasonNamesTheSixteenKiBBound() {
        assertNull(literalTextLimitReason("short"))
        assertNull(literalTextLimitReason("é".repeat(LITERAL_MAX_TEXT_BYTES / 2)), "exactly at the byte limit is allowed")
        val reason = literalTextLimitReason("x".repeat(LITERAL_MAX_TEXT_BYTES + 1))
        assertText(Res.string.msg_text_is_too_long_to_type, reason, LITERAL_MAX_TEXT_BYTES, message = "the limit is in the message")
    }

    @Test fun staleDestinationReasonNamesTheCurrentTarget() {
        assertText(Res.string.msg_the_destination_changed_is_focused_now, staleDestinationReason("0xdef"), "0xdef")
        assertText(Res.string.msg_the_destination_changed_no_window_is, staleDestinationReason(null), message = "an unconfirmable focus")
        assertText(Res.string.msg_the_destination_changed_no_window_is, staleDestinationReason("  "))
    }

    @Test fun interruptionsAccumulateIntoOneUpdatableNotice() {
        var notice: LiteralInputInterruption? = null
        repeat(3) { index -> notice = notice.recordInterruption(verbatim("failure ${index + 1}")) }

        val accumulated = notice!!
        assertEquals(3, accumulated.failures)
        assertEquals(verbatim("failure 3"), accumulated.lastReason)
        assertEquals(listOf("failure 1", "failure 2", "failure 3").map(::verbatim), accumulated.details)
    }

    @Test fun interruptionDetailsStayBounded() {
        var notice: LiteralInputInterruption? = null
        repeat(MAX_INPUT_INTERRUPTION_DETAILS + 4) { index -> notice = notice.recordInterruption(verbatim("failure $index")) }

        val bounded = notice!!
        assertEquals(MAX_INPUT_INTERRUPTION_DETAILS + 4, bounded.failures, "the count keeps growing")
        assertEquals(MAX_INPUT_INTERRUPTION_DETAILS, bounded.details.size, "the diagnostics history is bounded")
        assertEquals(verbatim("failure ${MAX_INPUT_INTERRUPTION_DETAILS + 3}"), bounded.details.last(), "the newest detail is kept")
    }
}
