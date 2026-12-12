package com.lumina.ui.components.home

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.connectivity.pairing.PairingPreview
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.platform.supportsGliff
import com.lumina.ui.res.Res
import com.lumina.ui.res.add_address_or_invite
import com.lumina.ui.res.add_other_services
import com.lumina.ui.res.add_other_services_without_gliff
import com.lumina.ui.res.add_scan
import com.lumina.ui.res.add_setup
import com.lumina.ui.res.add_setup_guide
import com.lumina.ui.res.add_setup_ready
import com.lumina.ui.res.add_setup_step2_title
import com.lumina.ui.res.add_setup_terminal
import com.lumina.ui.res.add_setup_terminal_hide
import com.lumina.ui.res.add_setup_title
import com.lumina.ui.res.back
import com.lumina.ui.res.cancel
import com.lumina.ui.res.common_connecting
import com.lumina.ui.res.connect
import com.lumina.ui.res.gliff_checking
import com.lumina.ui.res.home_opens_in_nconnection_server
import com.lumina.ui.res.msg_enter_the_6_digit_support_code
import com.lumina.ui.res.msg_invalid_pairing_link
import com.lumina.ui.res.nearby_empty_title
import com.lumina.ui.res.nearby_error_title
import com.lumina.ui.res.nearby_results_title
import com.lumina.ui.res.nearby_search_again
import com.lumina.ui.res.nearby_searching_title
import com.lumina.ui.res.nearby_use_address
import com.lumina.ui.res.platform_lumina_id
import com.lumina.ui.res.ui_view_this_browser_s_shared_screen_keyboard_mouse_d941d3
import com.lumina.ui.res.ux_add_computer
import com.lumina.ui.res.ux_add_open
import com.lumina.ui.res.ux_adding
import com.lumina.ui.res.ux_copy_command
import com.lumina.ui.res.ux_nearby
import com.lumina.ui.res.ux_review_computer
import com.lumina.ui.res.ux_support_code_title
import com.lumina.ui.res.ux_vnc
import com.lumina.ui.res.ux_windows_remote_desktop
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

/** Native UI dispatch coverage. Callback observations do not establish host connectivity. */
@OptIn(ExperimentalComposeUiApi::class)
class AddComputerFlowTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    private inner class Sheet(
        val relayEnabled: Boolean = true,
        val makeBusyOnRequest: Boolean = false,
        val startWithNearby: Boolean = false,
        val scannerEnabled: Boolean = false,
    ) : AutoCloseable {
        var busy by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        var preview by mutableStateOf<PairingPreview?>(null)
        var discovering by mutableStateOf(false)
        var discoveryError by mutableStateOf<String?>(null)
        var hosts by mutableStateOf<List<RemoteHost>>(emptyList())
        var supportCodeBusy by mutableStateOf(false)
        var supportCodeError by mutableStateOf<String?>(null)
        var scannedText = ""
        var scanCallback: ((String) -> Unit)? = null
        val calls = mutableListOf<String>()
        val scene = ImageComposeScene(1280, 900, Density(1f)) {
            LuminaTheme {
                OmarchySetupSheet(
                    preview, error, busy,
                    onPreview = {
                        calls.add("preview:$it")
                        if (makeBusyOnRequest) busy = true
                    },
                    onConfirm = {
                        calls.add("confirm")
                        if (makeBusyOnRequest) busy = true
                    },
                    onDismiss = { calls.add("dismiss") }, onVnc = { calls.add("vnc") }, onRdp = { calls.add("rdp") },
                    onDiscover = { calls.add("discover") }, onAddress = { calls.add("address:$it") },
                    onCode = { id, password -> calls.add("code:$id:$password") },
                    onSupportCode = {
                        calls.add("support:$it")
                        if (makeBusyOnRequest) supportCodeBusy = true
                    }, relayEnabled = relayEnabled,
                    startWithNearby = startWithNearby,
                    nearbyHosts = hosts, discovering = discovering, discoveryError = discoveryError,
                    onSelectHost = { calls.add("host:$it") },
                    supportCodeBusy = supportCodeBusy,
                    supportCodeError = supportCodeError,
                    codeScanner = { callback ->
                        if (scannerEnabled) {
                            scanCallback = callback
                            val launch: () -> Unit = { scanCallback?.invoke(scannedText) }
                            launch
                        } else {
                            null
                        }
                    },
                )
            }
        }
        init {
            draw()
        }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render(System.nanoTime())
        }
        fun capture(name: String) {
            val directory = System.getenv("LUMINA_ONBOARDING_SCREENSHOTS") ?: return
            File(directory).mkdirs()
            File(directory, "$name.png").writeBytes(scene.render(System.nanoTime()).encodeToData()!!.bytes)
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun hasText(value: String) =
            nodes().any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true }
        fun button(value: String) = nodes().first { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == value } == true
                }
        }
        fun click(value: String) {
            button(value).config[SemanticsActions.OnClick].action!!.invoke()
            draw()
        }
        fun back() {
            nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.back)) == true }
                .config[SemanticsActions.OnClick].action!!.invoke()
            draw()
        }
        fun input(value: String, index: Int = 0) {
            nodes().filter { it.config.getOrNull(SemanticsActions.SetText) != null }[index]
                .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value))
            draw()
        }
        fun pointerClick(value: String) {
            val point = button(value).boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }
        override fun close() = scene.close()
    }

    @Test fun supportCodeKeepsItsValueAndInlineFailureUntilTheUserRetries() = Sheet(makeBusyOnRequest = true).use { sheet ->
        sheet.click(l10n(Res.string.ux_support_code_title))
        sheet.input("123456789")
        assertTrue(sheet.hasText(l10n(Res.string.msg_enter_the_6_digit_support_code)))
        assertTrue(sheet.button(l10n(Res.string.connect)).config.contains(SemanticsProperties.Disabled))
        sheet.input("12 34 56")
        sheet.pointerClick(l10n(Res.string.connect))
        assertEquals(listOf("support:123456"), sheet.calls)
        assertTrue(sheet.button(l10n(Res.string.common_connecting)).config.contains(SemanticsProperties.Disabled))
        val input = sheet.nodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
        assertEquals("123456", input.config[SemanticsProperties.EditableText].text)
        assertTrue(input.config.contains(SemanticsProperties.Disabled), "The retained code becomes read-only while connecting")
        sheet.pointerClick(l10n(Res.string.common_connecting))
        input.config[SemanticsActions.OnImeAction].action!!.invoke()
        sheet.draw()
        assertEquals(1, sheet.calls.size, "Click and IME Go cannot submit a busy one-time code again")
        sheet.supportCodeBusy = false
        sheet.supportCodeError = "That code didn’t work. Try again, or ask for a fresh code."
        sheet.draw()
        assertTrue(sheet.hasText(sheet.supportCodeError!!), "Failure remains beside the retained field, not only in a toast")
        assertEquals(
            "123456",
            sheet.nodes().single {
                it.config.getOrNull(SemanticsProperties.EditableText) != null
            }.config[SemanticsProperties.EditableText].text,
        )
        sheet.input("654321")
        assertFalse(sheet.hasText(sheet.supportCodeError!!), "Editing a new code hides the old failure")
        sheet.pointerClick(l10n(Res.string.connect))
        assertEquals(listOf("support:123456", "support:654321"), sheet.calls)
        sheet.supportCodeBusy = false
        sheet.draw()
        assertTrue(sheet.hasText(sheet.supportCodeError!!), "An identical repeated failure must reappear after a corrected retry")
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun scannedInvalidInvitationFromChoicesRemainsEditableWithItsInlineError() = Sheet(
        makeBusyOnRequest = true,
        scannerEnabled = true,
    ).use { sheet ->
        val scanned = "lumina://host?data=broken-scan"
        sheet.scannedText = scanned
        sheet.pointerClick(l10n(Res.string.add_scan))
        assertEquals(listOf("preview:$scanned"), sheet.calls)
        assertTrue(sheet.hasText(l10n(Res.string.add_address_or_invite)))
        sheet.busy = false
        sheet.error = l10n(Res.string.msg_invalid_pairing_link)
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))
        val input = sheet.nodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
        assertEquals(scanned, input.config[SemanticsProperties.EditableText].text)
        sheet.input("lumina://host?data=corrected-scan")
        assertFalse(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))
        sheet.pointerClick(l10n(Res.string.ux_review_computer))
        assertEquals(listOf("preview:$scanned", "preview:lumina://host?data=corrected-scan"), sheet.calls)
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun pairingErrorClearsDuringCorrectionAndDoesNotLeakToAddressEntry() = Sheet().use { sheet ->
        sheet.click(l10n(Res.string.add_address_or_invite))
        sheet.input("lumina://not-a-pairing-link")
        sheet.click(l10n(Res.string.ux_review_computer))
        assertEquals(listOf("preview:lumina://not-a-pairing-link"), sheet.calls)
        sheet.error = l10n(Res.string.msg_invalid_pairing_link)
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)))
        sheet.input("  lumina://host?data=corrected  ")
        assertFalse(sheet.hasText(l10n(Res.string.msg_invalid_pairing_link)), "An old pairing error must clear while correcting its input")
        sheet.click(l10n(Res.string.ux_review_computer))
        assertEquals("preview:lumina://host?data=corrected", sheet.calls.last())
        sheet.error = "This pairing link expired"
        sheet.draw()
        assertTrue(sheet.hasText("This pairing link expired"))
        sheet.back()
        sheet.click(l10n(Res.string.add_setup))
        assertFalse(sheet.hasText("This pairing link expired"), "Pairing errors must not follow you to another page")
    }

    @Test fun busyPairingAndTrustConfirmationDoNotDispatchTwice() = Sheet(makeBusyOnRequest = true).use { sheet ->
        sheet.click(l10n(Res.string.add_address_or_invite))
        sheet.input("lumina://host?data=test")
        sheet.pointerClick(l10n(Res.string.ux_review_computer))
        assertEquals(1, sheet.calls.size)
        assertTrue(sheet.button(l10n(Res.string.gliff_checking)).config.contains(SemanticsProperties.Disabled))
        sheet.pointerClick(l10n(Res.string.gliff_checking))
        assertEquals(1, sheet.calls.size)
        sheet.preview = PairingPreview("Test computer", "192.0.2.1", "test-fingerprint", true)
        sheet.busy = false
        sheet.draw()
        assertEquals(1, sheet.calls.size, "Identity preview requires explicit confirmation")
        sheet.pointerClick(l10n(Res.string.ux_add_open))
        sheet.pointerClick(l10n(Res.string.ux_adding))
        assertEquals(listOf("preview:lumina://host?data=test", "confirm"), sheet.calls)
    }

    @Test fun browserInvitationIsReviewedAndConfirmedAsViewOnlyWithoutInventingACertificate() = Sheet().use { sheet ->
        val invitation = "https://viewer.example.test/screen#code=123456&device=123456789&key=" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D&relay=https%3A%2F%2Frelay.example.test"
        sheet.click(l10n(Res.string.add_address_or_invite))
        sheet.input(invitation)
        sheet.pointerClick(l10n(Res.string.ux_review_computer))
        assertEquals(listOf("preview:$invitation"), sheet.calls)
        sheet.preview = PairingPreview(
            name = "Browser screen",
            address = "https://viewer.example.test",
            certificateFingerprint = "",
            hasCredential = true,
            deviceId = "123456789",
            authority = PairingAuthorityKind.BROWSER_SCREEN,
            applicationOrigin = "https://viewer.example.test",
            relayOrigin = "https://relay.example.test",
        )
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.ui_view_this_browser_s_shared_screen_keyboard_mouse_d941d3)))
        assertTrue(
            sheet.hasText(l10n(Res.string.home_opens_in_nconnection_server, "https://viewer.example.test", "https://relay.example.test")),
        )
        assertFalse(sheet.hasText("Identity details"))
        assertEquals(1, sheet.calls.size, "A browser invitation still needs explicit owner and role confirmation")
        sheet.pointerClick(l10n(Res.string.ux_add_open))
        assertEquals(listOf("preview:$invitation", "confirm"), sheet.calls)
    }

    @Test fun availableConnectionMethodsDispatchExactCallbacksAndBackReturnsToServices() = Sheet().use { sheet ->
        sheet.click(l10n(Res.string.ux_nearby))
        assertEquals(listOf("discover"), sheet.calls)
        sheet.back()
        sheet.click(l10n(if (supportsGliff) Res.string.add_other_services else Res.string.add_other_services_without_gliff))
        sheet.click(l10n(Res.string.ux_windows_remote_desktop))
        sheet.click(l10n(Res.string.ux_vnc))
        assertEquals(listOf("discover", "rdp", "vnc"), sheet.calls)
        assertFalse(sheet.hasText(l10n(Res.string.platform_lumina_id)), "Lumina IDs belong to ID or address, not other services")
        sheet.back()
        sheet.click(l10n(Res.string.ux_support_code_title))
        sheet.input("12 34 56")
        sheet.click(l10n(Res.string.connect))
        assertEquals("support:123456", sheet.calls.last())
        sheet.back()
        assertTrue(sheet.hasText(l10n(Res.string.ux_add_computer)))
    }

    @Test fun addressFieldRecognizesGroupedSupportCodesAndPreservesLeadingZeroes() = Sheet(makeBusyOnRequest = true).use { sheet ->
        sheet.click(l10n(Res.string.add_address_or_invite))
        sheet.input("007-123")
        sheet.click(l10n(Res.string.connect))
        assertEquals(listOf("support:007123"), sheet.calls)
        assertTrue(sheet.hasText(l10n(Res.string.common_connecting)))
    }

    @Test fun missingRelayShowsRecoveryWithoutPretendingToConnect() = Sheet(relayEnabled = false).use { sheet ->
        sheet.click(l10n(if (supportsGliff) Res.string.add_other_services else Res.string.add_other_services_without_gliff))
        assertFalse(sheet.hasText(l10n(Res.string.ux_support_code_title)))
        assertTrue(sheet.calls.isEmpty())
    }

    @Test fun setupGuideKeepsTechnicalStepsOptionalAndReturnsToTheChoices() = Sheet().use { sheet ->
        fun hasSetupCommand() = sheet.nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any {
                it.text.contains("lumina-host-agent share pair")
            } == true
        }
        sheet.click(l10n(Res.string.add_setup))
        assertTrue(sheet.hasText(l10n(Res.string.add_setup_title)))
        assertTrue(sheet.hasText(l10n(Res.string.add_setup_step2_title)))
        sheet.capture("add-setup")
        assertFalse(hasSetupCommand(), "The beginner path must not expose a shell command by default")
        assertFalse(sheet.hasText(l10n(Res.string.ux_copy_command)))

        sheet.click(l10n(Res.string.add_setup_terminal))
        assertTrue(hasSetupCommand())
        assertTrue(sheet.hasText(l10n(Res.string.ux_copy_command)))
        assertTrue(sheet.hasText(l10n(Res.string.add_setup_guide)))
        sheet.click(l10n(Res.string.add_setup_terminal_hide))
        assertFalse(hasSetupCommand(), "Technical details must collapse without leaving the helper")

        assertFalse(sheet.hasText("Use its pairing link"), "The guide doesn’t repeat the ways to add a computer")
        sheet.click(l10n(Res.string.add_setup_ready))
        assertTrue(sheet.hasText(l10n(Res.string.add_setup)), "Ready returns to the ways to add it")
        sheet.click(l10n(Res.string.add_address_or_invite))
        assertEquals(1, sheet.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
        assertTrue(sheet.button(l10n(Res.string.connect)).config.contains(SemanticsProperties.Disabled))
        sheet.input("lumina://host?data=abc")
        assertTrue(sheet.hasText(l10n(Res.string.ux_review_computer)), "The action names what an invitation will do")
        assertTrue(sheet.calls.isEmpty(), "Getting help must not enroll or connect a computer")

        sheet.back()
        assertTrue(sheet.hasText(l10n(Res.string.add_setup)), "After the guide, Back goes to the choices, not through the guide again")
        sheet.click(l10n(Res.string.add_address_or_invite))
        sheet.input(" studio.local ")
        sheet.click(l10n(Res.string.connect))
        assertEquals(listOf("address:studio.local"), sheet.calls, "Experts keep a direct address path")
    }

    @Test fun nearbyKeepsProgressErrorsAndResultsInsideTheAddFlow() = Sheet().use { sheet ->
        sheet.discovering = true
        sheet.click(l10n(Res.string.ux_nearby))
        assertEquals(listOf("discover"), sheet.calls)
        assertTrue(sheet.hasText(l10n(Res.string.nearby_searching_title)))
        assertTrue(sheet.button(l10n(Res.string.nearby_search_again)).config.contains(SemanticsProperties.Disabled))
        sheet.discovering = false
        sheet.discoveryError = "Check local network access, then try again."
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.nearby_error_title)))
        assertTrue(sheet.hasText("Check local network access, then try again."))
        assertFalse(sheet.hasText(l10n(Res.string.nearby_empty_title)))
        sheet.click(l10n(Res.string.nearby_search_again))
        assertEquals(listOf("discover", "discover"), sheet.calls)
        sheet.discoveryError = null
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.nearby_empty_title)))
        sheet.capture("nearby-empty")
        sheet.hosts = listOf(RemoteHost("studio", "Studio computer", Platform.LINUX, address = "192.168.1.8"))
        sheet.draw()
        assertTrue(sheet.hasText(l10n(Res.string.nearby_results_title)))
        sheet.capture("nearby-results")
        sheet.click("Studio computer")
        assertEquals("host:studio", sheet.calls.last())
        sheet.click(l10n(Res.string.nearby_use_address))
        assertTrue(sheet.hasText(l10n(Res.string.add_address_or_invite)))
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun directPagesGoBackToTheChoicesAndRootAddCanClose() {
        // Opened straight on a page (nearby, or back from the Windows PC form), Back lands on the
        // Add computer choices instead of closing the dialog.
        Sheet(startWithNearby = true).use { sheet ->
            assertTrue(sheet.hasText(l10n(Res.string.ux_nearby)))
            sheet.back()
            assertTrue(sheet.calls.isEmpty())
            assertTrue(sheet.hasText(l10n(Res.string.add_setup)))
        }
        Sheet().use { sheet ->
            assertTrue(sheet.hasText(l10n(Res.string.ux_add_computer)))
            assertFalse(
                sheet.nodes().any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.back)) ==
                        true
                },
            )
            sheet.nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.cancel)) == true }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf("dismiss"), sheet.calls)
        }
    }
}
