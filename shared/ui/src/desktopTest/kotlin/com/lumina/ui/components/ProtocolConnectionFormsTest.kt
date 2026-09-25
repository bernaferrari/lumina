package com.lumina.ui.components

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.*
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class ProtocolConnectionFormsTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }
    private fun ImageComposeScene.capture(name: String) {
        val path = System.getenv("LUMINA_ONBOARDING_SCREENSHOTS") ?: return
        File(path).mkdirs()
        File(path, "$name.png").writeBytes(render(System.nanoTime()).encodeToData()!!.bytes)
    }
    private fun SemanticsNode.text(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun ImageComposeScene.button(value: String) = nodes().first {
        it.config.getOrNull(SemanticsActions.OnClick) != null && descendants(it).any { child -> child.text(value) }
    }
    private fun ImageComposeScene.field(label: String) = nodes().single {
        it.config.getOrNull(SemanticsActions.SetText) != null &&
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    }
    private fun ImageComposeScene.input(label: String, text: String) {
        field(label).config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text))
        draw()
    }
    private fun ImageComposeScene.click(text: String) {
        button(text).config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }
    private fun ImageComposeScene.toggle(label: String) {
        nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true }
            .config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }

    private fun ImageComposeScene.settleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 2_000_000_000L
        do {
            draw()
            if (condition()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        assertTrue(condition(), "Dialog transition did not finish")
    }

    @Test fun protocolBackPreservesDiscardDestinationAndCancellation() {
        for (protocol in listOf("rdp", "vnc")) {
            for (action in listOf("blankBack", "cancelBack", "discardBack", "discardClose")) {
                var backs = 0
                var closes = 0
                var visible by mutableStateOf(true)
                val scene = ImageComposeScene(1280, 900, Density(1f)) {
                    LuminaTheme {
                        val close = {
                            closes++
                            visible = false
                        }
                        val back = {
                            backs++
                            visible = false
                        }
                        if (protocol == "rdp") {
                            LuminaAddRdpMachineSheet(visible, close, { _, _ -> }, onBack = back)
                        } else {
                            LuminaAddVncMachineSheet(visible, close, {}, onBack = back)
                        }
                    }
                }
                try {
                    scene.draw()
                    val editorOwnerCount = scene.semanticsOwners.size
                    if (action != "blankBack") scene.input("Computer address", "workstation.local")
                    scene.toggle(if (action == "discardClose") "Cancel" else "Back")
                    if (action == "blankBack") {
                        assertEquals(1, backs)
                        assertEquals(0, closes)
                        assertFalse(visible)
                    } else {
                        assertEquals(0, backs)
                        assertEquals(0, closes)
                        scene.settleUntil { scene.nodes().any { it.text("Discard changes?") } }
                        if (action == "cancelBack") {
                            scene.click("Cancel")
                            scene.settleUntil { scene.semanticsOwners.size == editorOwnerCount }
                            assertTrue(visible)
                            assertEquals(0, backs)
                            assertEquals(0, closes)
                            assertEquals("workstation.local", scene.field("Computer address").config[SemanticsProperties.EditableText].text)
                        } else {
                            scene.click("Discard")
                            scene.settleUntil { !visible }
                            assertEquals(if (action == "discardBack") 1 else 0, backs)
                            assertEquals(if (action == "discardClose") 1 else 0, closes)
                        }
                    }
                } finally {
                    scene.close()
                }
            }
        }
    }

    @Test fun pastedProtocolAddressesSaveNormalizedEndpointsAndRejectMalformedInput() {
        for (protocol in listOf("rdp", "vnc")) {
            val saved = mutableListOf<Pair<String, Int>>()
            val scene = ImageComposeScene(1280, 900, Density(1f)) {
                LuminaTheme {
                    if (protocol == "rdp") {
                        LuminaAddRdpMachineSheet(true, {}, { machine, _ -> saved.add(machine.host to machine.port) })
                    } else {
                        LuminaAddVncMachineSheet(true, {}, { saved.add(it.host to it.port) })
                    }
                }
            }
            try {
                scene.draw()
                if (protocol == "rdp") scene.input("Username", "alice")
                scene.click("Connection options")
                scene.input("Port", "6000")
                for ((input, expected) in listOf(
                    "pc.local" to ("pc.local" to 6000),
                    "pc.local:6001" to ("pc.local" to 6001),
                    " ${protocol.uppercase()}://pc.local:6002 " to ("pc.local" to 6002),
                    "2001:db8::1" to ("2001:db8::1" to 6000),
                    "$protocol://[2001:db8::1]:6003" to ("2001:db8::1" to 6003),
                )) {
                    scene.input("Computer address", input)
                    assertFalse(scene.button("Save computer").config.contains(SemanticsProperties.Disabled), input)
                    scene.click("Save computer")
                    assertEquals(expected, saved.last(), input)
                }
                val count = saved.size
                for (invalid in listOf(
                    "https://pc.local",
                    "pc.local:0",
                    "pc.local:65536",
                    "[broken]:6001",
                    "a b",
                    "$protocol://user@pc.local",
                    "$protocol://pc.local/path",
                )) {
                    scene.input("Computer address", invalid)
                    assertTrue(scene.button("Save computer").config.contains(SemanticsProperties.Disabled), invalid)
                    scene.field("Computer address").config[SemanticsActions.OnImeAction].action!!.invoke()
                    scene.draw()
                    assertEquals(count, saved.size, invalid)
                    assertTrue(scene.nodes().any { it.text("Enter a computer name or IP address, optionally followed by a port.") })
                }
                scene.input("Computer address", "recovered.local")
                scene.click("Save computer")
                assertEquals("recovered.local" to 6000, saved.last())
            } finally {
                scene.close()
            }
        }
    }

    @Test fun rdpKeepsDefaultFormCompactAndKeyboardSubmitPreservesCredentials() {
        val saved = mutableListOf<Pair<RdpMachine, String?>>()
        val scene =
            ImageComposeScene(1280, 800, Density(1f)) {
                LuminaTheme {
                    LuminaAddRdpMachineSheet(true, {}, { machine, password ->
                        saved.add(
                            machine to password,
                        )
                    })
                }
            }
        try {
            scene.draw()
            scene.capture("rdp-default")
            assertEquals(3, scene.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
            assertTrue(scene.button("Save computer").config.contains(SemanticsProperties.Disabled))
            scene.input("Computer address", "  workstation.local  ")
            scene.input("Username", "  alice  ")
            scene.input("Password (optional)", " pass with spaces ")
            scene.field("Password (optional)").config[SemanticsActions.OnImeAction].action!!.invoke()
            assertEquals(1, saved.size)
            assertEquals("workstation.local", saved.single().first.host)
            assertEquals("workstation.local", saved.single().first.name)
            assertEquals("alice", saved.single().first.username)
            assertEquals(3389, saved.single().first.port)
            assertEquals(" pass with spaces ", saved.single().second)
            val button = scene.button("Save computer").boundsInRoot
            assertTrue(button.height >= 48f && button.right > 640f, "Save sits at the right of the dialog footer")
        } finally {
            scene.close()
        }
    }

    @Test fun rdpOptionalPortValidationAndSftpDefaultHostAreFunctional() {
        var saved: RdpMachine? = null
        val scene = ImageComposeScene(1280, 900, Density(1f)) {
            LuminaTheme {
                LuminaAddRdpMachineSheet(true, {}, { machine, _ ->
                    saved =
                        machine
                })
            }
        }
        try {
            scene.draw()
            scene.input("Computer address", "pc.local")
            scene.input("Username", "alice")
            scene.click("Connection options")
            scene.input("Port", "0")
            assertTrue(scene.button("Save computer").config.contains(SemanticsProperties.Disabled))
            scene.input("Port", "3390")
            scene.toggle("OpenSSH file access")
            scene.input("SSH username", "files")
            scene.capture("rdp-advanced")
            scene.click("Save computer")
            val machine = assertNotNull(saved)
            val tunnel = assertNotNull(machine.sshTunnel)
            assertEquals(3390, machine.port)
            assertEquals("pc.local", tunnel.host, "Blank SSH host uses the advertised same-computer default")
            assertEquals("files", tunnel.username)
            assertTrue(tunnel.sidecarOnly)
        } finally {
            scene.close()
        }
    }

    @Test fun vncEditPreservesAdvancedSettingsAndDirtyCloseRequiresConfirmation() {
        val original = VncMachine(
            id = "existing", name = "Studio", host = "studio.local", port = 5901, authMode = VncAuthMode.MACOS_LOGIN,
            username = "alice", useTls = true, wakeMacAddress = "aa:bb:cc:dd:ee:ff",
            sshTunnel = SshTunnelConfig("gateway.local", 2222, "files", "secret", "/key", "studio.local", 5901, true),
        )
        var saved: VncMachine? = null
        var dismissals = 0
        val scene =
            ImageComposeScene(1280, 900, Density(1f)) {
                LuminaTheme { LuminaAddVncMachineSheet(true, { dismissals++ }, { saved = it }, original) }
            }
        try {
            scene.draw()
            scene.capture("vnc-advanced")
            scene.click("Update computer")
            assertEquals(original, saved)
            scene.input("Name", "Edited")
            scene.toggle("Cancel")
            assertEquals(0, dismissals)
            assertTrue(scene.nodes().any { it.text("Discard changes?") })
            scene.click("Discard")
            assertEquals(1, dismissals)
        } finally {
            scene.close()
        }
    }

    @Test fun narrowLargeTextKeepsDismissAndSubmitVisibleAboveScrollableOptions() {
        for ((width, height, scale) in listOf(Triple(1280, 800, 1f), Triple(390, 640, 1.5f), Triple(844, 390, 1.5f))) {
            val scene = ImageComposeScene(width, height, Density(1f, scale)) { LuminaTheme { LuminaAddVncMachineSheet(true, {}, {}) } }
            try {
                scene.draw()
                scene.capture("vnc-default-${width}x$height")
                assertEquals(1, scene.nodes().count { it.config.getOrNull(SemanticsActions.SetText) != null })
                scene.click("Connection options")
                scene.capture("vnc-advanced-${width}x$height")
                val close = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Cancel") == true
                }.touchBoundsInRoot
                val save = scene.button("Save computer").boundsInRoot
                assertTrue(close.height >= 44 && close.top >= 0 && close.bottom <= height)
                assertTrue(
                    save.height >= 48 && save.top >= 0 && save.bottom <= height,
                    "Submit must stay visible at $width x $height: $save",
                )
                assertTrue(scene.nodes().any { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null })
            } finally {
                scene.close()
            }
        }
    }
}
