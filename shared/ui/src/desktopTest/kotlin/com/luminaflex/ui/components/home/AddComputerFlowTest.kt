package com.luminaflex.ui.components.home

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.theme.LuminaTheme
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
    ) : AutoCloseable {
        var busy by mutableStateOf(false)
        var error by mutableStateOf<String?>(null)
        var preview by mutableStateOf<PairingPreview?>(null)
        var discovering by mutableStateOf(false)
        var discoveryError by mutableStateOf<String?>(null)
        var hosts by mutableStateOf<List<RemoteHost>>(emptyList())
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
                    onSupportCode = { calls.add("support:$it") }, relayEnabled = relayEnabled,
                    startWithNearby = startWithNearby,
                    nearbyHosts = hosts, discovering = discovering, discoveryError = discoveryError,
                    onSelectHost = { calls.add("host:$it") },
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

    @Test fun pairingErrorClearsDuringCorrectionAndDoesNotLeakToAddressEntry() = Sheet().use { sheet ->
        sheet.click("Use a pairing link")
        sheet.input("not a pairing link")
        sheet.click("Review computer")
        assertEquals(listOf("preview:not a pairing link"), sheet.calls)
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
        sheet.click("Computer address")
        assertFalse(sheet.hasText("This pairing link expired"), "Pairing errors must not contaminate a different connection method")
    }

    @Test fun busyPairingAndTrustConfirmationDoNotDispatchTwice() = Sheet(makeBusyOnRequest = true).use { sheet ->
        sheet.click("Use a pairing link")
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

    @Test fun availableConnectionMethodsDispatchExactCallbacksAndBackReturnsToServices() = Sheet().use { sheet ->
        sheet.click("Find nearby computers")
        assertEquals(listOf("discover"), sheet.calls)
        sheet.back()
        sheet.click("More connection options")
        sheet.click("Windows Remote Desktop")
        sheet.click("VNC")
        assertEquals(listOf("discover", "rdp", "vnc"), sheet.calls)
        sheet.click("Connection code")
        assertEquals(3, sheet.calls.size, "Opening a form is local navigation")
        assertTrue(sheet.button("Connect").config.contains(SemanticsProperties.Disabled))
        sheet.input("123 456 789")
        sheet.input(" test-password ", index = 1)
        sheet.click("Connect")
        assertEquals("code:123456789:test-password", sheet.calls.last())
        sheet.back()
        assertTrue(sheet.hasText("More ways to connect"))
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
        sheet.click("More connection options")
        assertFalse(sheet.hasText("Support code"))
        sheet.click("Connection code")
        assertTrue(sheet.hasText("Set up connection codes"))
        assertTrue(sheet.calls.isEmpty())
        sheet.click("Use a computer address")
        assertTrue(sheet.hasText("Connect by address"))
        assertTrue(sheet.calls.isEmpty())
    }

    @Test fun setupHelpKeepsTechnicalStepsOptionalAndExpertAddressDirect() = Sheet().use { sheet ->
        fun hasSetupCommand() = sheet.nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains("./scripts/setup-omarchy.sh") } == true
        }
        sheet.click("Setup help")
        assertTrue(sheet.hasText("Get the computer ready"))
        assertTrue(sheet.hasText("Get a pairing link"))
        assertTrue(sheet.hasText("Make sure the devices can reach each other"))
        assertFalse(hasSetupCommand(), "The beginner path must not expose a shell command by default")
        assertFalse(sheet.hasText("Copy setup command"))
        assertTrue(sheet.calls.isEmpty())

        sheet.click("Technical setup · Omarchy")
        assertTrue(hasSetupCommand())
        assertTrue(sheet.hasText("Copy setup command"))
        assertTrue(sheet.hasText("Open host setup guide"))
        sheet.click("Hide technical setup")
        assertFalse(hasSetupCommand(), "Technical details must collapse without leaving the helper")

        sheet.click("I have a pairing link")
        assertTrue(sheet.hasText("Review computer"))
        assertEquals(1, sheet.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
        assertTrue(sheet.button("Review computer").config.contains(SemanticsProperties.Disabled))
        assertTrue(sheet.calls.isEmpty(), "Getting help must not enroll or connect a computer")

        sheet.back()
        sheet.click("Computer address")
        assertTrue(sheet.hasText("Connect by address"))
        assertEquals(1, sheet.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
        assertTrue(sheet.calls.isEmpty(), "Experts retain a one-click address path without the helper")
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
        sheet.click("Enter an address instead")
        assertTrue(sheet.hasText("Connect by address"))
        assertFalse(sheet.calls.contains("dismiss"))
    }

    @Test fun directNearbyBackReturnsToHomeAndRootAddCanGoBack() {
        Sheet(startWithNearby = true).use { sheet ->
            assertTrue(sheet.hasText("Find nearby computers"))
            sheet.back()
            assertEquals(listOf("dismiss"), sheet.calls)
        }
        Sheet().use { sheet ->
            assertTrue(sheet.hasText("Add computer"))
            sheet.back()
            assertEquals(listOf("dismiss"), sheet.calls)
        }
    }
}
