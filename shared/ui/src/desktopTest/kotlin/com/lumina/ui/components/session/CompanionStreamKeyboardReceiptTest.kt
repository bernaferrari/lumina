package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.fine_compose_text
import com.lumina.ui.res.fine_edit_pending
import com.lumina.ui.res.fine_retry_send
import com.lumina.ui.res.fine_send_again
import com.lumina.ui.res.fine_send_text
import com.lumina.ui.res.fine_send_to_current
import com.lumina.ui.res.fine_text_copy
import com.lumina.ui.res.fine_text_discard
import com.lumina.ui.res.fine_text_failed
import com.lumina.ui.res.fine_text_pending
import com.lumina.ui.res.msg_text_is_too_long_to_type
import com.lumina.ui.res.msg_the_destination_changed_is_focused_now
import com.lumina.ui.res.msg_the_original_window_can_t_be
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.resolve
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
import com.lumina.ui.viewmodel.session.SessionTextSubmission
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The composer's reject-first contract and the compact receipt footer: a
 * refused submission keeps the draft and shows its reason inline, many
 * pending records collapse into ONE latest-receipt line behind an Activity
 * list that opens even for a single record and includes the newest record,
 * a failed latest shows its actions inline, and each row's actions live
 * behind an overflow affordance that expands full-width action rows.
 */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionStreamKeyboardReceiptTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun SemanticsNode.hasContentDescription(value: String) =
        config.getOrNull(SemanticsProperties.ContentDescription)?.contains(value) == true

    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        repeat(4) { render(System.nanoTime() + it * 16_000_000L) }
    }

    private fun record(
        opId: String,
        text: String = "text-$opId",
        state: SessionTextDeliveryState = SessionTextDeliveryState.SentUnacknowledged,
        route: SessionTextRoute = SessionTextRoute.COMPANION,
        expectedTarget: String? = null,
    ) = SessionTextSubmission(opId, text, route, state, expectedTarget)

    @Test
    fun refusedSubmissionKeepsTheDraftAndShowsTheReasonInline() {
        var draft = "hello world"
        var clearedToEmpty = false
        val reason = uiText(Res.string.msg_text_is_too_long_to_type, 16384)
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = draft,
                    onDraftChange = {
                        if (it.isEmpty()) clearedToEmpty = true
                        draft = it
                    },
                    onDismiss = {},
                    onInput = {},
                    onSubmitText = { _, onDecided -> onDecided(reason) },
                )
            }
        }
        try {
            scene.draw()
            // Open the composer, then submit: the session refuses.
            scene.nodes().single { it.hasText(l10n(Res.string.fine_compose_text)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText(l10n(Res.string.fine_send_text)) && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()

            assertTrue(scene.nodes().any { it.hasText(runBlocking { reason.resolve() }) })
            assertTrue(
                scene.nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "hello world" },
                "the draft survives the refusal",
            )
            assertFalse(clearedToEmpty, "the composer never clears a refused draft")
        } finally {
            scene.close()
        }
    }

    @Test
    fun acceptedSubmissionClearsTheDraftOnlyOnceReserved() {
        var draft = "hello world"
        var cleared = false
        var decided = false
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = draft,
                    onDraftChange = {
                        if (it.isEmpty()) cleared = true
                        draft = it
                    },
                    onDismiss = {},
                    onInput = {},
                    onSubmitText = { _, onDecided ->
                        // The decision is asynchronous: the draft clears when
                        // the reservation is confirmed, not on tap.
                        decided = true
                        onDecided(null)
                    },
                )
            }
        }
        try {
            scene.draw()
            scene.nodes().single { it.hasText(l10n(Res.string.fine_compose_text)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText(l10n(Res.string.fine_send_text)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(decided)
            assertTrue(cleared, "an admitted submission clears the draft")
        } finally {
            scene.close()
        }
    }

    @Test
    fun manyUnackedRecordsCollapseIntoOneReceiptLineBehindAnActivityToggle() {
        val pending = (1..5).map { record("op-$it", text = "message $it") }
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = "",
                    onDraftChange = {},
                    onDismiss = {},
                    onInput = {},
                    pending = pending,
                )
            }
        }
        try {
            scene.draw()
            // Exactly ONE quiet receipt line - not one stacked row per record.
            assertEquals(1, scene.nodes().count { it.hasText(l10n(Res.string.fine_text_pending)) })
            // Older records' texts are collapsed behind the Activity toggle.
            assertFalse(scene.nodes().any { it.hasText("message 1") })
            // The count now covers EVERY record, newest included.
            assertTrue(scene.nodes().any { it.hasText("Activity (5)") })

            scene.nodes().single { it.hasText("Activity (5)") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText("message 1") }, "the activity list expands")
            assertTrue(scene.nodes().any { it.hasText("message 4") }, "the bounded activity list is scrollable content")
            assertTrue(scene.nodes().any { it.hasText("message 5") }, "the NEWEST record is in the list too")
        } finally {
            scene.close()
        }
    }

    @Test
    fun singleRecordReceiptOpensDetailsWithTheOverflowActions() {
        val pending = listOf(record("op-only", text = "the only message"))
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = "",
                    onDraftChange = {},
                    onDismiss = {},
                    onInput = {},
                    pending = pending,
                    onRetryText = { _, onDecided -> onDecided(null) },
                    targetLabel = "Terminal",
                )
            }
        }
        try {
            scene.draw()
            // Details are reachable even when the latest is the ONLY record.
            assertTrue(scene.nodes().any { it.hasText("Activity (1)") })
            assertFalse(scene.nodes().any { it.hasText("the only message") }, "collapsed shows no record text")

            scene.nodes().single { it.hasText("Activity (1)") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText("the only message") }, "the single record’s row is in Details")

            // The overflow affordance expands full-width action rows on request.
            assertFalse(scene.nodes().any { it.hasText(l10n(Res.string.fine_text_copy)) }, "actions stay behind the overflow affordance")
            scene.nodes().single { it.hasContentDescription("More message actions") }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.fine_text_copy)) })
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.fine_send_again)) })
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.fine_edit_pending)) })
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.fine_text_discard)) })
            assertFalse(
                scene.nodes().any { it.hasText(l10n(Res.string.fine_send_to_current)) },
                "an unbound record never offers the explicit opt-in",
            )
        } finally {
            scene.close()
        }
    }

    @Test fun overflowRefusedActionsReportTheirReasonInline() {
        val pending = listOf(
            record("op-failed", text = "the failed text", state = SessionTextDeliveryState.Failed(verbatim("host busy"))),
            record("op-latest", text = "the quiet text"),
        )
        val refusal = uiText(Res.string.msg_the_original_window_can_t_be)
        var retryReported: String? = null
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = "",
                    onDraftChange = {},
                    onDismiss = {},
                    onInput = {},
                    pending = pending,
                    onRetryText = { opId, onDecided ->
                        retryReported = opId
                        onDecided(refusal)
                    },
                )
            }
        }
        try {
            scene.draw()
            // Expand Details, then the FAILED row's overflow, then Retry: the
            // refusal surfaces inline under the row instead of vanishing.
            // (The compact line shows the sent-quiet LATEST, so the failed
            // row's Retry is the only one on screen.)
            scene.nodes().single { it.hasText("Activity (2)") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            // The FAILED record is the first row: expand its overflow.
            scene.nodes().filter { it.hasContentDescription("More message actions") }
                .first().config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText(l10n(Res.string.fine_retry_send)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertEquals("op-failed", retryReported)
            assertTrue(scene.nodes().any { it.hasText(runBlocking { refusal.resolve() }) }, "the refused retry shows its reason")
        } finally {
            scene.close()
        }
    }

    @Test
    fun sendToTheFocusedWindowIsOfferedOnlyForCompanionBoundRecords() {
        val pending = listOf(
            record("op-bound", text = "bound text", expectedTarget = "0xabc"),
            record("op-literal", text = "literal text", route = SessionTextRoute.LITERAL),
        )
        var sentToCurrent: String? = null
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = "",
                    onDraftChange = {},
                    onDismiss = {},
                    onInput = {},
                    pending = pending,
                    onSendToCurrentText = { opId, onDecided ->
                        sentToCurrent = opId
                        onDecided(null)
                    },
                    targetLabel = "Terminal",
                )
            }
        }
        try {
            scene.draw()
            scene.nodes().single { it.hasText("Activity (2)") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()

            // Rows appear in record order: the bound record's overflow first.
            val overflows = scene.nodes().filter { it.hasContentDescription("More message actions") }
            assertEquals(2, overflows.size)
            overflows.first().config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()

            // The action names the destination the text would go to NOW.
            scene.nodes().single { it.hasText("Send to the focused window · Terminal") }

            // The literal record never offers the unbound opt-in: expanding
            // its overflow too must not add a second one.
            scene.nodes().filter { it.hasContentDescription("More message actions") }
                .last().config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertEquals(
                1,
                scene.nodes().count { it.hasText("Send to the focused window · Terminal") },
                "only the companion-bound record offers the explicit opt-in",
            )

            scene.nodes().single { it.hasText("Send to the focused window · Terminal") }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertEquals("op-bound", sentToCurrent)
        } finally {
            scene.close()
        }
    }

    @Test
    fun failedLatestRecordShowsItsActionsAndReasonInline() {
        val pending = listOf(
            record("op-old", text = "older note"),
            record(
                "op-latest",
                text = "the failed text",
                state = SessionTextDeliveryState.Failed(uiText(Res.string.msg_the_destination_changed_is_focused_now, "0xdef")),
            ),
        )
        var retried: String? = null
        val scene = ImageComposeScene(500, 700, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                CompanionStreamKeyboard(
                    visible = true,
                    draft = "",
                    onDraftChange = {},
                    onDismiss = {},
                    onInput = {},
                    pending = pending,
                    onRetryText = { opId, onDecided ->
                        retried = opId
                        onDecided(null)
                    },
                )
            }
        }
        try {
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.fine_text_failed)) })
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.msg_the_destination_changed_is_focused_now, "0xdef")) })
            assertTrue(scene.nodes().any { it.hasText("the failed text") })
            scene.nodes().single { it.hasText(l10n(Res.string.fine_retry_send)) }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertEquals("op-latest", retried)
        } finally {
            scene.close()
        }
    }

    @Test
    fun receiptLineStatusTextMatchesTheLatestDeliveryState() {
        for ((state, label) in listOf(
            SessionTextDeliveryState.Sending to "Sending…",
            SessionTextDeliveryState.SentUnacknowledged to "Sent — delivery not confirmed.",
            SessionTextDeliveryState.Delivered to "Delivered.",
            SessionTextDeliveryState.Failed(verbatim("no route")) to "Couldn’t send text.",
        )) {
            val scene = ImageComposeScene(500, 700, Density(1f)) {
                LuminaTheme(darkTheme = true) {
                    CompanionStreamKeyboard(
                        visible = true,
                        draft = "",
                        onDraftChange = {},
                        onDismiss = {},
                        onInput = {},
                        pending = listOf(record("op-1", state = state)),
                        targetLabel = "Terminal",
                    )
                }
            }
            try {
                scene.draw()
                // The compact line carries the status AND the target identity.
                assertTrue(
                    scene.nodes().any { node ->
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "$label · Terminal" } == true
                    },
                    "state ${state::class.simpleName} shows <$label · Terminal>",
                )
            } finally {
                scene.close()
            }
        }
    }
}
