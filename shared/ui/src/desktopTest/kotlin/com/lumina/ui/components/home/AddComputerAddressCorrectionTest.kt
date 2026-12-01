package com.lumina.ui.components.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.connect
import com.lumina.ui.res.msg_invalid_pairing_link
import com.lumina.ui.res.gliff_checking
import com.lumina.ui.res.ux_review_computer
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Shared form interactions; callback dispatch does not establish host connectivity. */
@OptIn(ExperimentalComposeUiApi::class)
class AddComputerAddressCorrectionTest {
    private val addressError = "Enter a computer name or IP address, optionally followed by a port."

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private inner class Sheet : AutoCloseable {
        var visible by mutableStateOf(true)
        var busy by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        val calls = mutableListOf<String>()
        val scene = ImageComposeScene(1280, 900, Density(1f)) {
            LuminaTheme {
                if (visible) {
                    OmarchySetupSheet(
                        preview = null,
                        error = error,
                        busy = busy,
                        startWithAddress = true,
                        onPreview = { calls.add("preview:$it") },
                        onConfirm = { calls.add("confirm") },
                        onDismiss = { visible = false },
                        onVnc = {},
                        onRdp = {},
                        onDiscover = {},
                        onAddress = {
                            calls.add("address:$it")
                            visible = false
                        },
                        onCode = { _, _ -> },
                        onSupportCode = {},
                        relayEnabled = true,
                    )
                }
            }
        }

        init {
            draw()
        }

        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }

        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }

        fun hasText(value: String) = nodes().any {
            it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true
        }

        fun field() = nodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }

        fun value() = field().config[SemanticsProperties.EditableText].text

        fun input(value: String) {
            field().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
            draw()
        }

        fun button(value: String) = nodes().first { node ->
            node.config.getOrNull(SemanticsProperties.Role) == Role.Button &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true
                }
        }

        fun click(value: String) {
            val point = button(value).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }

        fun go() {
            field().config[SemanticsActions.OnImeAction].action!!.invoke()
            draw()
        }

        fun assertAddressError() {
            assertTrue(hasText(addressError), "The error belongs beside the retained address field")
            assertNotNull(field().config.getOrNull(SemanticsProperties.Error), "The field must expose its invalid state")
        }

        fun assertNoAddressError() {
            assertFalse(hasText(addressError))
            assertEquals(null, field().config.getOrNull(SemanticsProperties.Error))
        }

        override fun close() = scene.close()
    }

    @Test
    fun invalidConnectRetainsTheValueAndCorrectedAddressDispatchesOnce() = Sheet().use { sheet ->
        val invalid = " <redacted> "
        sheet.input(invalid)
        sheet.assertNoAddressError()
        sheet.click(l10n(Res.string.connect))
        assertTrue(sheet.visible, "A rejected address must keep the Add computer form open")
        assertEquals(invalid, sheet.value(), "Rejecting an address must preserve the exact entered value")
        assertTrue(sheet.calls.isEmpty())
        sheet.assertAddressError()

        sheet.input("still invalid")
        sheet.assertAddressError()
        sheet.input(" pc.local:4434 ")
        sheet.assertNoAddressError()
        assertTrue(sheet.calls.isEmpty(), "Correcting a value must not connect automatically")
        sheet.click(l10n(Res.string.connect))
        assertEquals(listOf("address:pc.local:4434"), sheet.calls)
        assertFalse(sheet.visible, "An accepted value keeps the existing dismissal behavior")
    }

    @Test
    fun invalidImeGoRetainsTheFormAndIpv6CorrectionUsesTheSameAction() = Sheet().use { sheet ->
        val invalid = "bad host"
        sheet.input(invalid)
        sheet.assertNoAddressError()
        sheet.go()
        assertTrue(sheet.visible, "IME Go must validate before the form dismisses")
        assertEquals(invalid, sheet.value())
        assertTrue(sheet.calls.isEmpty())
        sheet.assertAddressError()

        sheet.input(" [2001:db8::1]:4434 ")
        sheet.assertNoAddressError()
        sheet.go()
        assertEquals(listOf("address:[2001:db8::1]:4434"), sheet.calls)
        assertFalse(sheet.visible)
    }

    @Test
    fun invalidManualSubmitKeepsTheOldPairingErrorDismissedAndInvitationCorrectionReviews() = Sheet().use { sheet ->
        sheet.input("lumina://not-a-pairing-link")
        sheet.click(l10n(Res.string.ux_review_computer))
        assertEquals(listOf("preview:lumina://not-a-pairing-link"), sheet.calls)
        assertTrue(sheet.visible)
        sheet.error = l10n(Res.string.msg_invalid_pairing_link)
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))

        sheet.input("bad host")
        assertFalse(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))
        sheet.click(l10n(Res.string.connect))
        assertTrue(sheet.visible, "Changing input routes must not submit an invalid plain address")
        assertEquals(listOf("preview:lumina://not-a-pairing-link"), sheet.calls)
        assertFalse(
            sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)),
            "A plain-address error must not resurrect an old pairing error",
        )
        sheet.assertAddressError()

        sheet.input(" lumina://host?data=corrected ")
        sheet.assertNoAddressError()
        assertFalse(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))
        sheet.click(l10n(Res.string.ux_review_computer))
        assertEquals(
            listOf("preview:lumina://not-a-pairing-link", "preview:lumina://host?data=corrected"),
            sheet.calls,
        )
        assertTrue(sheet.visible, "An invitation still requires identity review before dismissal")
    }

    @Test
    fun validHostIpAndProtocolAddressesDispatchTrimmedOnce() {
        listOf(
            " 192.0.2.1 ",
            " pc.local:4434 ",
            " 2001:db8::1 ",
            " vnc://pc.local:5901 ",
            " rdp://[2001:db8::1]:3390 ",
            " sunshine://pc.local:47989 ",
        ).forEach { value ->
            Sheet().use { sheet ->
                sheet.input(value)
                sheet.assertNoAddressError()
                sheet.click(l10n(Res.string.connect))
                assertEquals(listOf("address:${value.trim()}"), sheet.calls, value)
                assertFalse(sheet.visible, value)
            }
        }
    }

    @Test
    fun busyFormRejectsBothPointerAndImeSubmissionWithoutAnAddressError() = Sheet().use { sheet ->
        val value = " pc.local:4434 "
        sheet.input(value)
        sheet.busy = true
        sheet.draw()
        assertTrue(sheet.button(l10n(Res.string.gliff_checking)).config.contains(SemanticsProperties.Disabled))
        assertTrue(sheet.field().config.contains(SemanticsProperties.Disabled))
        sheet.click(l10n(Res.string.gliff_checking))
        sheet.field().config.getOrNull(SemanticsActions.OnImeAction)?.action?.invoke()
        sheet.draw()
        assertTrue(sheet.visible)
        assertEquals(value, sheet.value())
        assertTrue(sheet.calls.isEmpty())
        sheet.assertNoAddressError()
    }
}
