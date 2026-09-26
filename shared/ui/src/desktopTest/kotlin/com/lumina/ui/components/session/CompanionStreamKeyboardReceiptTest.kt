package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.session.SessionTextDeliveryState
import com.lumina.ui.viewmodel.session.SessionTextRoute
import com.lumina.ui.viewmodel.session.SessionTextSubmission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The composer's reject-first contract and the compact receipt footer: a
 * rejected submission keeps the draft and shows its reason inline, many
 * pending records collapse into ONE latest-receipt line behind an Activity
 * toggle, a failed latest shows its actions inline, and the line's status
 * text matches the latest record's delivery state.
 */
@OptIn(ExperimentalComposeUiApi::class)
class CompanionStreamKeyboardReceiptTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        repeat(4) { render(System.nanoTime() + it * 16_000_000L) }
    }

    private fun record(
        opId: String,
        text: String = "text-$opId",
        state: SessionTextDeliveryState = SessionTextDeliveryState.SentUnacknowledged,
    ) = SessionTextSubmission(opId, text, SessionTextRoute.COMPANION, state)

    @Test
    fun rejectedSubmissionKeepsTheDraftAndShowsTheReasonInline() {
        var draft = "hello world"
        var clearedToEmpty = false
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
                    onSubmitText = { "Text is too long to type at once (limit 16384 bytes). Shorten it and try again." },
                )
            }
        }
        try {
            scene.draw()
            // Open the composer, then submit: the callback refuses.
            scene.nodes().single { it.hasText("Send text…") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText("Send text") && it.config.getOrNull(SemanticsActions.OnClick) != null }
                .config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()

            assertTrue(scene.nodes().any { it.hasText("Text is too long to type at once (limit 16384 bytes). Shorten it and try again.") })
            assertTrue(
                scene.nodes().any { it.config.getOrNull(SemanticsProperties.EditableText)?.text == "hello world" },
                "the draft survives the rejection",
            )
            assertFalse(clearedToEmpty, "the composer never clears a refused draft")
        } finally {
            scene.close()
        }
    }

    @Test
    fun acceptedSubmissionClearsTheDraft() {
        var draft = "hello world"
        var cleared = false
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
                    onSubmitText = { null },
                )
            }
        }
        try {
            scene.draw()
            scene.nodes().single { it.hasText("Send text…") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            scene.nodes().single { it.hasText("Send text") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(cleared, "an accepted submission clears the draft")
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
            assertEquals(1, scene.nodes().count { it.hasText("Sent — delivery not confirmed.") })
            // Older records' texts are collapsed behind the Activity toggle.
            assertFalse(scene.nodes().any { it.hasText("message 1") })
            assertTrue(scene.nodes().any { it.hasText("Activity (4)") })

            scene.nodes().single { it.hasText("Activity (4)") }.config[SemanticsActions.OnClick].action!!.invoke()
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText("message 1") }, "the activity list expands")
            assertTrue(scene.nodes().any { it.hasText("message 4") }, "the bounded activity list is scrollable content")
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
                state = SessionTextDeliveryState.Failed("The destination changed - 0xdef is focused now. Edit the text to send it there."),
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
                    onRetryText = { retried = it },
                )
            }
        }
        try {
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText("Couldn’t send text.") })
            assertTrue(scene.nodes().any { it.hasText("The destination changed - 0xdef is focused now. Edit the text to send it there.") })
            assertTrue(scene.nodes().any { it.hasText("the failed text") })
            scene.nodes().single { it.hasText("Retry") }.config[SemanticsActions.OnClick].action!!.invoke()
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
            SessionTextDeliveryState.Failed("no route") to "Couldn’t send text.",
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
