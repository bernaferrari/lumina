package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.COMPANION_MAX_TEXT_BYTES
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_delivery_history_is_full_clear_or
import com.lumina.ui.res.msg_delivery_history_is_full_for_too
import com.lumina.ui.res.msg_text_is_too_long_for_the
import com.lumina.ui.res.msg_text_is_too_long_to_type
import com.lumina.ui.res.msg_the_destination_changed_is_focused_now
import com.lumina.ui.res.msg_the_destination_changed_no_window_is
import com.lumina.ui.res.msg_the_original_window_can_t_be
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText

/**
 * The composer target used when no companion window is focused: a draft keyed
 * by this sentinel was never bound to a window address, so it keeps today's
 * unbound behavior (the paste/type lands in whatever the host focuses).
 */
internal const val DESKTOP_COMPOSER_TARGET = "desktop"

/**
 * The session-owned bookkeeping for submitted remote text (N03): one bounded
 * map keyed by composer target, holding every submission that has not been
 * trimmed as resolved history. The keyboard composable only presents these
 * records — it owns none of them, so pending text survives closing and
 * reopening the panel.
 */
enum class SessionTextRoute {
    /** Companion action (`paste_text`): correlated, acknowledged by the host's echo. */
    COMPANION,

    /** Literal input events: no application-level acknowledgment exists. */
    LITERAL,
}

/**
 * Delivery state of one submission. Only a host-acknowledged [Delivered]
 * record may be trimmed to bound memory; a [Failed] record (including an
 * UNCERTAIN partial send) is user-owned and persists until the user copies,
 * edits, dismisses, retries or resolves it — bounded memory is enforced by
 * refusing new admissions, never by deleting unresolved or failed work.
 */
sealed interface SessionTextDeliveryState {
    /** Dispatch is in flight; the correlated host response has not arrived. */
    data object Sending : SessionTextDeliveryState

    /**
     * Sent on a transport without an application-level acknowledgment. Not a
     * failure: the UI shows it as sent-quiet and offers an explicit
     * "Send again" with a duplicate-delivery hint, never a Retry-as-failed.
     */
    data object SentUnacknowledged : SessionTextDeliveryState

    /** The host's operation-id echo acknowledged this exact submission. */
    data object Delivered : SessionTextDeliveryState

    /** The host or transport reported failure; [reason] explains what happened. */
    data class Failed(val reason: UiText) : SessionTextDeliveryState
}

/**
 * Whether this record may be trimmed away to bound memory: ONLY a settled-good
 * [SessionTextDeliveryState.Delivered] outcome. Unresolved work (Sending,
 * sent-quiet) and FAILED work — including an uncertain partial send — is
 * user-owned and is never silently removed.
 */
internal val SessionTextDeliveryState.isTrimEligible: Boolean
    get() = this is SessionTextDeliveryState.Delivered

data class SessionTextSubmission(
    /** Correlation id echoed by the host; a retry always carries a fresh one. */
    val opId: String,
    val text: String,
    val route: SessionTextRoute,
    val state: SessionTextDeliveryState,
    /**
     * The focused-window identity this paste was bound to at submit time
     * (address + host generation). A retry re-sends to THIS captured target —
     * never silently retargeted to whatever is focused later. Null means the
     * submission was never destination-bound (the "desktop" composer target,
     * or any literal-route send).
     */
    val expectedTarget: String? = null,
    val expectedGeneration: Long? = null,
)

/** Bounded bookkeeping: a stuck target or a paste-happy user cannot grow it without end. */
internal val MAX_TEXT_SUBMISSION_TARGETS = 16
internal val MAX_TEXT_SUBMISSIONS_PER_TARGET = 8

/** The literal route's own bound, mirroring the Sunshine text batch encoder. */
internal val LITERAL_MAX_TEXT_BYTES = 16 * 1024

/** Capacity refusals: actionable copy naming what the user must do. */
internal val CAPACITY_FULL_PER_TARGET_REASON: UiText =
    uiText(Res.string.msg_delivery_history_is_full_clear_or)
internal val CAPACITY_FULL_MAP_REASON: UiText =
    uiText(Res.string.msg_delivery_history_is_full_for_too)

/**
 * Retry refusal for a companion-target-bound record whose companion route is
 * unavailable: the captured destination can only be verified over the
 * companion route, and retrying over the literal path would silently type
 * into whatever is focused NOW. The record is kept; sending to the focused
 * window exists as its own explicit opt-in action.
 */
internal val COMPANION_RETRY_ROUTE_UNAVAILABLE_REASON: UiText =
    uiText(Res.string.msg_the_original_window_can_t_be)

/** One atomic admission step: [Reserved] carries the new records; [Refused] the actionable reason. */
internal sealed interface TextSubmissionReservation {
    data class Reserved(val records: Map<String, List<SessionTextSubmission>>) : TextSubmissionReservation
    data class Refused(val reason: UiText) : TextSubmissionReservation
}

/**
 * The ATOMIC check-and-reserve step for every submission path (submit, retry,
 * send-to-current): the strict capacity check and the append happen together,
 * as one pure function of the same records, inside the caller's single
 * serialized Orbit intent — no other submission can interleave between the
 * check and the insert and steal the last slot. The caller commits
 * [TextSubmissionReservation.Reserved.records] BEFORE anything is delivered
 * and BEFORE the composer is told it may clear its draft; a
 * [TextSubmissionReservation.Refused] keeps the records (and the draft)
 * untouched.
 */
internal fun reserveTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    submission: SessionTextSubmission,
): TextSubmissionReservation {
    textSubmissionCapacityReason(records, target)?.let { return TextSubmissionReservation.Refused(it) }
    val reserved = recordTextSubmission(records, target, submission)
        ?: return TextSubmissionReservation.Refused(CAPACITY_FULL_PER_TARGET_REASON)
    return TextSubmissionReservation.Reserved(reserved)
}

/**
 * Append one submission for [target], keeping order and both bounds —
 * STRICTLY. When the target's list is full, only a
 * [trim-eligible][SessionTextDeliveryState.isTrimEligible] (host-acknowledged
 * Delivered) record may be dropped to make room; when the map is full, only a
 * target whose records are ALL trim-eligible may be evicted. Any other append
 * is REFUSED (null returned, records untouched): unresolved and FAILED work is
 * user-owned and is never silently removed. Callers reserve through
 * [reserveTextSubmission] so a refusal keeps the composer's draft.
 */
internal fun recordTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    submission: SessionTextSubmission,
): Map<String, List<SessionTextSubmission>>? {
    val existing = records[target].orEmpty()
    val kept = if (existing.size >= MAX_TEXT_SUBMISSIONS_PER_TARGET) {
        val trimAt = existing.indexOfFirst { it.state.isTrimEligible }
        if (trimAt < 0) return null // full of unresolved/failed work: refuse, never evict
        existing.toMutableList().apply { removeAt(trimAt) }
    } else {
        existing
    }
    var bounded = records
    if (target !in bounded && bounded.size >= MAX_TEXT_SUBMISSION_TARGETS) {
        // Evict only a target whose records are ALL settled-good — never one
        // still holding unresolved or failed work.
        val evictable = bounded.entries.firstOrNull { (_, list) -> list.all { it.state.isTrimEligible } }?.key
            ?: return null
        bounded -= evictable
    }
    return bounded + (target to kept + submission)
}

/**
 * An acknowledgment settles exactly the record whose operation id matches — a
 * late ack for one submission can never settle another. The record stays as
 * resolved [SessionTextDeliveryState.Delivered] history (shown behind the
 * activity toggle) instead of vanishing; trimming keeps memory bounded.
 */
internal fun acknowledgeTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.map {
        if (it.opId == opId) it.copy(state = SessionTextDeliveryState.Delivered) else it
    }
    if (remaining == existing) return records
    return records + (target to remaining)
}

/** A terminal response arrived that was not this record's acknowledgment: quiet-sent it. */
internal fun markTextSentUnacknowledged(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.map {
        if (it.opId == opId && it.state == SessionTextDeliveryState.Sending) {
            it.copy(state = SessionTextDeliveryState.SentUnacknowledged)
        } else {
            it
        }
    }
    if (remaining == existing) return records
    return records + (target to remaining)
}

internal fun failTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
    reason: UiText,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    // Unknown opIds never create (or vacuously empty) a target list: settling
    // a wiped history is handled by re-insertion, not by planting an empty
    // key that would count toward the target bound.
    if (existing.none { it.opId == opId }) return records
    return records + (
        target to existing.map {
            if (it.opId == opId) it.copy(state = SessionTextDeliveryState.Failed(reason)) else it
        }
        )
}

/**
 * Settle one reserved record with its honest outcome, in ONE pure step:
 *
 * - still tracked → transition exactly that opId (sent-quiet or Failed);
 * - vanished AND explicitly dismissed by the user → nothing (their decision wins);
 * - vanished because the history was wiped mid-delivery (auto-reconnect) →
 *   RE-INSERT the record with its outcome: the composer already cleared its
 *   draft at reservation, so this record is the only copy of the text.
 *
 * A re-insertion that would exceed the strict bounds is refused (records
 * unchanged) — bounded memory is never traded for the restore.
 */
internal fun settleReservedTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    dismissedOpIds: Set<String>,
    target: String,
    submission: SessionTextSubmission,
    quietSent: Boolean,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target]
    if (existing != null && existing.any { it.opId == submission.opId }) {
        return if (quietSent) {
            markTextSentUnacknowledged(records, target, submission.opId)
        } else {
            failTextSubmission(records, target, submission.opId, (submission.state as SessionTextDeliveryState.Failed).reason)
        }
    }
    if (submission.opId in dismissedOpIds) return records
    return recordTextSubmission(records, target, submission) ?: records
}

/** Remove one record — used after Edit pulls its text back into the draft, or Discard. */
internal fun dismissTextSubmission(
    records: Map<String, List<SessionTextSubmission>>,
    target: String,
    opId: String,
): Map<String, List<SessionTextSubmission>> {
    val existing = records[target] ?: return records
    val remaining = existing.filterNot { it.opId == opId }
    return if (remaining.isEmpty()) records - target else records + (target to remaining)
}

/**
 * Capacity gate consulted by the SAME strict rule the append enforces (so a
 * pre-send refusal and an append refusal can never disagree): null when a
 * submission may be recorded, otherwise an actionable reason. A target at the
 * per-target bound only rejects when trimming could not free a slot without
 * dropping unresolved or FAILED work; the map bound only rejects when no
 * fully settled target can be evicted instead.
 */
internal fun textSubmissionCapacityReason(records: Map<String, List<SessionTextSubmission>>, target: String): UiText? {
    val existing = records[target].orEmpty()
    if (existing.size >= MAX_TEXT_SUBMISSIONS_PER_TARGET && existing.none { it.state.isTrimEligible }) {
        return CAPACITY_FULL_PER_TARGET_REASON
    }
    if (target !in records &&
        records.size >= MAX_TEXT_SUBMISSION_TARGETS &&
        records.values.none { list -> list.all { it.state.isTrimEligible } }
    ) {
        return CAPACITY_FULL_MAP_REASON
    }
    return null
}

/**
 * Client-side pre-validation aligned with the shared wire limit: null when the
 * text may be submitted, otherwise a clear reason carrying the exact limit.
 */
internal fun companionTextLimitReason(text: String): UiText? = if (text.encodeToByteArray().size > COMPANION_MAX_TEXT_BYTES) {
    uiText(Res.string.msg_text_is_too_long_for_the, COMPANION_MAX_TEXT_BYTES)
} else {
    null
}

/**
 * The literal route's own pre-validation (16 KiB, matching the Sunshine text
 * batch encoder): runs BEFORE the draft is cleared, so an oversized literal
 * submission is refused loudly instead of silently dropping the text.
 */
internal fun literalTextLimitReason(text: String): UiText? = if (text.encodeToByteArray().size > LITERAL_MAX_TEXT_BYTES) {
    uiText(Res.string.msg_text_is_too_long_to_type, LITERAL_MAX_TEXT_BYTES)
} else {
    null
}

/**
 * Viewer-facing reason when the host rejects a paste because the window it was
 * bound to is no longer the focused destination — and, on the submit side,
 * when the composer's target window is no longer the focused one at all (the
 * submission is refused before anything is sent). Names the current target so
 * the user can re-target explicitly (Edit pulls the text into the composer;
 * resubmitting captures the new focused window).
 */
internal fun staleDestinationReason(currentTarget: String?): UiText = if (currentTarget.isNullOrBlank()) {
    uiText(Res.string.msg_the_destination_changed_no_window_is)
} else {
    uiText(Res.string.msg_the_destination_changed_is_focused_now, currentTarget)
}

/** Bounded per-batch diagnostics kept behind the consolidated line's Details. */
internal val MAX_INPUT_INTERRUPTION_DETAILS = 12

/**
 * ONE consolidated raw-input interruption state for the whole session: every
 * failed or UNCERTAIN literal batch UPDATES this line (count + newest detail)
 * instead of stacking a snackbar per batch. The full per-batch history stays
 * reachable behind Details; dismissing the line is always the user's call.
 */
data class LiteralInputInterruption(
    /** How many interrupted batches this notice covers. */
    val failures: Int,
    /** The newest batch's full diagnostic line (what a per-batch toast used to say). */
    val lastReason: UiText,
    /** Bounded per-batch diagnostics, OLDEST FIRST. */
    val details: List<UiText>,
)

/** Append one interrupted batch to the consolidated notice (creating it on the first failure). */
internal fun LiteralInputInterruption?.recordInterruption(detail: UiText): LiteralInputInterruption = LiteralInputInterruption(
    failures = (this?.failures ?: 0) + 1,
    lastReason = detail,
    details = ((this?.details ?: emptyList()) + detail).takeLast(MAX_INPUT_INTERRUPTION_DETAILS),
)

/**
 * Whether this batch is a TRANSIENT POINTER SAMPLE: position moves only, no
 * keys, clicks, text or scroll. Losing one loses nothing the user owns — the
 * next move supersedes it — so a failed or uncertain move-only batch never
 * raises the "input interrupted" line. Batches that carry user intent
 * (keys, buttons, scroll, text) always surface their delivery failure.
 */
internal val List<com.lumina.engine.sunshine.SunshineInputEvent>.isTransientPointerSample: Boolean
    get() = isNotEmpty() &&
        all {
            it is com.lumina.engine.sunshine.SunshineInputEvent.MoveAbsolute ||
                it is com.lumina.engine.sunshine.SunshineInputEvent.MoveRelative
        }
