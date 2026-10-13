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
            nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Back") == true }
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
        sheet.click("Use VNC, RDP or a support code")
        sheet.click("Support code")
        sheet.input("12 34 56")
        sheet.pointerClick("Connect")
        assertEquals(listOf("support:123456"), sheet.calls)
        assertTrue(sheet.button("Connecting…").config.contains(SemanticsProperties.Disabled))
        val input = sheet.nodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
        assertEquals("123456", input.config[SemanticsProperties.EditableText].text)
        assertTrue(input.config.contains(SemanticsProperties.Disabled), "The retained code becomes read-only while connecting")
        sheet.pointerClick("Connecting…")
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
        sheet.pointerClick("Connect")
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
        sheet.pointerClick("Scan code")
        assertEquals(listOf("preview:$scanned"), sheet.calls)
        assertTrue(sheet.hasText("ID or address"))
        sheet.busy = false
        sheet.error = "Invalid pairing link"
        sheet.draw()
        assertTrue(sheet.hasText("Invalid pairing link"))
        val input = sheet.nodes().single { it.config.getOrNull(SemanticsProperties.EditableText) != null }
        assertEquals(scanned, input.config[SemanticsProperties.EditableText].text)
        sheet.input("lumina://host?data=corrected-scan")
        assertFalse(sheet.hasText("Invalid pairing link"))
        sheet.pointerClick("Review computer")
        assertEquals(listOf("preview:$scanned", "preview:lumina://host?data=corrected-scan"), sheet.calls)
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun pairingErrorClearsDuringCorrectionAndDoesNotLeakToAddressEntry() = Sheet().use { sheet ->
        sheet.click("ID or address")
        sheet.input("lumina://not-a-pairing-link")
        sheet.click("Review computer")
        assertEquals(listOf("preview:lumina://not-a-pairing-link"), sheet.calls)
        sheet.error = "Invalid pairing link"
        sheet.draw()
        assertTrue(sheet.hasText("Invalid pairing link"))
        sheet.input("  lumina://host?data=corrected  ")
        assertFalse(sheet.hasText("Invalid pairing link"), "An old pairing error must clear while correcting its input")
        sheet.click("Review computer")
        assertEquals("preview:lumina://host?data=corrected", sheet.calls.last())
        sheet.error = "This pairing link expired"
        sheet.draw()
        assertTrue(sheet.hasText("This pairing link expired"))
        sheet.back()
        sheet.click("It isn’t set up yet")
        assertFalse(sheet.hasText("This pairing link expired"), "Pairing errors must not follow you to another page")
    }

    @Test fun busyPairingAndTrustConfirmationDoNotDispatchTwice() = Sheet(makeBusyOnRequest = true).use { sheet ->
        sheet.click("ID or address")
        sheet.input("lumina://host?data=test")
        sheet.pointerClick("Review computer")
        assertEquals(1, sheet.calls.size)
        assertTrue(sheet.button("Adding computer…").config.contains(SemanticsProperties.Disabled))
        sheet.pointerClick("Adding computer…")
        assertEquals(1, sheet.calls.size)
        sheet.preview = PairingPreview("Test computer", "192.0.2.1", "test-fingerprint", true)
        sheet.busy = false
        sheet.draw()
        assertEquals(1, sheet.calls.size, "Identity preview requires explicit confirmation")
        sheet.pointerClick("Add and open")
        sheet.pointerClick("Adding computer…")
        assertEquals(listOf("preview:lumina://host?data=test", "confirm"), sheet.calls)
    }

    @Test fun browserInvitationIsReviewedAndConfirmedAsViewOnlyWithoutInventingACertificate() = Sheet().use { sheet ->
        val invitation = "https://viewer.example.test/screen#code=123456&device=123456789&key=" +
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D&relay=https%3A%2F%2Frelay.example.test"
        sheet.click("ID or address")
        sheet.input(invitation)
        sheet.pointerClick("Review computer")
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
        assertTrue(sheet.hasText("View this browser’s shared screen. Keyboard, mouse, clipboard, sound and files are unavailable."))
        assertTrue(sheet.hasText("Opens in: https://viewer.example.test\nConnection server: https://relay.example.test"))
        assertFalse(sheet.hasText("Identity details"))
        assertEquals(1, sheet.calls.size, "A browser invitation still needs explicit owner and role confirmation")
        sheet.pointerClick("Add and open")
        assertEquals(listOf("preview:$invitation", "confirm"), sheet.calls)
    }

    @Test fun availableConnectionMethodsDispatchExactCallbacksAndBackReturnsToServices() = Sheet().use { sheet ->
        sheet.click("Find nearby computers")
        assertEquals(listOf("discover"), sheet.calls)
        sheet.back()
        sheet.click("Use VNC, RDP or a support code")
        sheet.click("Windows Remote Desktop")
        sheet.click("VNC")
        assertEquals(listOf("discover", "rdp", "vnc"), sheet.calls)
        assertFalse(sheet.hasText("Lumina ID"), "Lumina IDs belong to ID or address, not other services")
        sheet.click("Support code")
        sheet.input("12 34 56")
        sheet.click("Connect")
        assertEquals("support:123456", sheet.calls.last())
        sheet.back()
        assertTrue(sheet.hasText("More ways to connect"))
        sheet.back()
        assertTrue(sheet.hasText("Add computer"))
    }

    @Test fun missingRelayShowsRecoveryWithoutPretendingToConnect() = Sheet(relayEnabled = false).use { sheet ->
        sheet.click("Use VNC, RDP or a support code")
        assertFalse(sheet.hasText("Support code"))
        assertTrue(sheet.calls.isEmpty())
    }

    @Test fun setupGuideKeepsTechnicalStepsOptionalAndReturnsToTheChoices() = Sheet().use { sheet ->
        fun hasSetupCommand() = sheet.nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any {
                it.text.contains("lumina-host-agent share pair")
            } == true
        }
        sheet.click("It isn’t set up yet")
        assertTrue(sheet.hasText("On the other computer"))
        assertTrue(sheet.hasText("Turn on sharing"))
        sheet.capture("add-setup")
        assertFalse(hasSetupCommand(), "The beginner path must not expose a shell command by default")
        assertFalse(sheet.hasText("Copy commands"))

        sheet.click("Set up from a terminal")
        assertTrue(hasSetupCommand())
        assertTrue(sheet.hasText("Copy commands"))
        assertTrue(sheet.hasText("Open setup guide"))
        sheet.click("Hide terminal setup")
        assertFalse(hasSetupCommand(), "Technical details must collapse without leaving the helper")

        assertFalse(sheet.hasText("Use its pairing link"), "The guide doesn’t repeat the ways to add a computer")
        sheet.click("It’s ready")
        assertTrue(sheet.hasText("It isn’t set up yet"), "Ready returns to the ways to add it")
        sheet.click("ID or address")
        assertEquals(1, sheet.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
        assertTrue(sheet.button("Connect").config.contains(SemanticsProperties.Disabled))
        sheet.input("lumina://host?data=abc")
        assertTrue(sheet.hasText("Review computer"), "The action names what an invitation will do")
        assertTrue(sheet.calls.isEmpty(), "Getting help must not enroll or connect a computer")

        sheet.back()
        assertTrue(sheet.hasText("It isn’t set up yet"), "After the guide, Back goes to the choices, not through the guide again")
        sheet.click("ID or address")
        sheet.click("ID or address")
        sheet.input(" studio.local ")
        sheet.click("Connect")
        assertEquals(listOf("address:studio.local"), sheet.calls, "Experts keep a direct address path")
    }

    @Test fun nearbyKeepsProgressErrorsAndResultsInsideTheAddFlow() = Sheet().use { sheet ->
        sheet.discovering = true
        sheet.click("Find nearby computers")
        assertEquals(listOf("discover"), sheet.calls)
        assertTrue(sheet.hasText("Looking for computers…"))
        assertTrue(sheet.button("Search again").config.contains(SemanticsProperties.Disabled))
        sheet.discovering = false
        sheet.discoveryError = "Check local network access, then try again."
        sheet.draw()
        assertTrue(sheet.hasText("Couldn’t search this network"))
        assertTrue(sheet.hasText("Check local network access, then try again."))
        assertFalse(sheet.hasText("No computers found yet"))
        sheet.click("Search again")
        assertEquals(listOf("discover", "discover"), sheet.calls)
        sheet.discoveryError = null
        sheet.draw()
        assertTrue(sheet.hasText("No computers found yet"))
        sheet.capture("nearby-empty")
        sheet.hosts = listOf(RemoteHost("studio", "Studio computer", Platform.LINUX, address = "192.168.1.8"))
        sheet.draw()
        assertTrue(sheet.hasText("Choose a computer to connect"))
        sheet.capture("nearby-results")
        sheet.click("Studio computer")
        assertEquals("host:studio", sheet.calls.last())
        sheet.click("Use an address")
        assertTrue(sheet.hasText("ID or address"))
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun directPagesGoBackToTheChoicesAndRootAddCanClose() {
        // Opened straight on a page (nearby, or back from the Windows PC form), Back lands on the
        // Add computer choices instead of closing the dialog.
        Sheet(startWithNearby = true).use { sheet ->
            assertTrue(sheet.hasText("Find nearby computers"))
            sheet.back()
            assertTrue(sheet.calls.isEmpty())
            assertTrue(sheet.hasText("It isn’t set up yet"))
        }
        Sheet().use { sheet ->
            assertTrue(sheet.hasText("Add computer"))
            assertFalse(sheet.nodes().any { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Back") == true })
            sheet.nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Cancel") == true }
                .config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals(listOf("dismiss"), sheet.calls)
        }
    }
}
