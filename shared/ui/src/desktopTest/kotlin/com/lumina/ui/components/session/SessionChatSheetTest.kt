package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.engine.protocol.ChatMessage
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_send_cd
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SessionChatSheetTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun opensAtLatestMessageAndFollowsNewMessagesAtBottom() {
        var messages by androidx.compose.runtime.mutableStateOf(List(50) { ChatMessage("Message $it", true, it.toLong()) })
        val scene = ImageComposeScene(390, 640, Density(1f)) {
            LuminaTheme { SessionChatSheet(true, messages, onSend = { true }, onDismiss = {}) }
        }
        fun draw() = repeat(5) {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun visible(text: String) = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.any {
            it.config.getOrNull(SemanticsProperties.Text)?.any { value -> value.text == text } == true &&
                it.boundsInRoot.top >= 0f &&
                it.boundsInRoot.bottom <= 640f
        }
        try {
            draw()
            assertTrue(visible("Message 49"))
            messages = messages + ChatMessage("Latest reply", true, 50)
            draw()
            assertTrue(visible("Latest reply"))
        } finally {
            scene.close()
        }
    }

    @Test fun failedSendKeepsTheDraftForRetry() {
        val scene = ImageComposeScene(390, 640, Density(1f)) {
            LuminaTheme {
                SessionChatSheet(true, emptyList(), onSend = { false }, onDismiss = {})
            }
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        try {
            draw()
            val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Please retry"))
            draw()
            val sendButton = nodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_send_cd)) == true
                    }
            }
            val point = sendButton.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()

            val draft = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            assertEquals("Please retry", draft.config[SemanticsProperties.EditableText].text)
        } finally {
            scene.close()
        }
    }

    @Test fun landscapeComposerStaysVisibleAndSendsThenClearsWithLongHistory() {
        for (fontScale in listOf(1f, 1.5f)) {
            val sent = mutableListOf<String>()
            val scene = ImageComposeScene(844, 390, Density(1f, fontScale)) {
                LuminaTheme {
                    SessionChatSheet(
                        true,
                        List(50) { ChatMessage("Message $it: reviewing the remote desktop together.", it % 2 == 0, it.toLong()) },
                        sent::add,
                        {},
                    )
                }
            }
            fun draw() {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
            fun field() = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            fun sendButton() = nodes().first { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any {
                        it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_send_cd)) == true
                    }
            }
            fun input(text: String) {
                field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
                draw()
            }
            try {
                draw()
                for (node in listOf(field(), sendButton())) {
                    assertTrue(
                        node.boundsInRoot.top >= 0f && node.boundsInRoot.bottom <= 390f,
                        "Composer must be visible without scrolling history",
                    )
                    assertTrue(node.boundsInRoot.height >= 48f)
                }
                assertTrue(sendButton().config.contains(SemanticsProperties.Disabled))
                input("First message")
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "chat-landscape-$fontScale.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
                }
                val point = sendButton().boundsInRoot.center
                scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
                scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
                draw()
                assertEquals(listOf("First message"), sent)
                assertEquals("", field().config[SemanticsProperties.EditableText].text)
                assertTrue(sendButton().config.contains(SemanticsProperties.Disabled))
                input("Second message")
                field().config[SemanticsActions.OnImeAction].action!!.invoke()
                draw()
                assertEquals(listOf("First message", "Second message"), sent)
                assertEquals("", field().config[SemanticsProperties.EditableText].text)
                field().config[SemanticsActions.OnImeAction].action!!.invoke()
                assertEquals(2, sent.size, "Submitting an empty draft must not send twice")
            } finally {
                scene.close()
            }
        }
    }
}
