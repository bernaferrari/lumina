package com.lumina.ui.components.home

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.lumina.connectivity.pairing.PairingPreview
import com.lumina.ui.res.Res
import com.lumina.ui.res.add_address_help_title
import com.lumina.ui.res.add_address_hint
import com.lumina.ui.res.add_address_or_invite
import com.lumina.ui.res.add_address_prefill
import com.lumina.ui.res.add_address_prefill_from
import com.lumina.ui.res.add_setup
import com.lumina.ui.res.add_setup_guide
import com.lumina.ui.res.cancel
import com.lumina.ui.res.connect
import com.lumina.ui.res.ux_add_open
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class AddComputerSheetTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun SemanticsNode.hasText(value: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == value } == true
    private fun ImageComposeScene.button(value: String) = nodes().first {
        it.config.getOrNull(SemanticsActions.OnClick) != null && descendants(it).any { child -> child.hasText(value) }
    }
    private fun ImageComposeScene.addressField(): SemanticsNode = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }

    private fun SemanticsNode.editableText(): String = config.getOrNull(SemanticsProperties.EditableText)?.text
        ?: config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
        ?: ""

    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }
    private fun ImageComposeScene.capture(name: String) {
        val directory = System.getenv("LUMINA_ONBOARDING_SCREENSHOTS") ?: return
        File(directory).mkdirs()
        File(directory, "$name.png").writeBytes(render(System.nanoTime()).encodeToData()!!.bytes)
    }
    private fun ImageComposeScene.click(value: String) {
        button(value).config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }
    private fun withSheet(
        busy: Boolean = false,
        preview: PairingPreview? = null,
        startWithAddress: Boolean = false,
        initialAddress: String = "",
        initialName: String = "",
        width: Int = 1280,
        height: Int = 720,
        fontScale: Float = 1f,
        onOpenUri: (String) -> Unit = {},
        test: (ImageComposeScene, MutableList<String>) -> Unit,
    ) {
        val calls = mutableListOf<String>()
        val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
            LuminaTheme {
                CompositionLocalProvider(
                    LocalUriHandler provides object : UriHandler {
                        override fun openUri(uri: String) = onOpenUri(uri)
                    },
                ) {
                    OmarchySetupSheet(
                        preview = preview, error = null, busy = busy,
                        startWithAddress = startWithAddress,
                        initialAddress = initialAddress, initialName = initialName,
                        onPreview = { calls.add("preview:$it") }, onConfirm = { calls.add("confirm") },
                        onDismiss = { calls.add("dismiss") }, onVnc = { calls.add("vnc") }, onRdp = { calls.add("rdp") },
                        onDiscover = { calls.add("discover") }, onAddress = { calls.add("address:$it") },
                        onCode = { _, _ -> calls.add("code") }, onSupportCode = { calls.add("support") }, relayEnabled = true,
                    )
                }
            }
        }
        try {
            scene.draw()
            test(scene, calls)
        } finally {
            scene.close()
        }
    }

    @Test
    fun firstTimeSetupOpensTheEndUserInstallerGuide() {
        val opened = mutableListOf<String>()
        withSheet(onOpenUri = { opened.add(it) }) { scene, calls ->
            scene.click(l10n(Res.string.add_setup))
            scene.click(l10n(Res.string.add_setup_guide))
            assertEquals(listOf("https://github.com/bernaferrari/lumina/blob/main/omarchy/README.md"), opened)
            assertTrue(calls.isEmpty(), "Opening setup instructions must not start a connection")
        }
    }

    @Test
    fun desktopChoicesStayBoundedAndNavigationDoesNotConnect() = withSheet { scene, calls ->
        scene.capture("lumina-onboarding")
        val choice = scene.button(l10n(Res.string.add_address_or_invite)).boundsInRoot
        assertTrue(choice.width in 400f..520f, "Desktop choices must be compact, not stretched across the window")
        assertEquals(640f, choice.center.x, absoluteTolerance = 1f)
        assertTrue(choice.top >= 24f && choice.bottom <= 696f)
        scene.click(l10n(Res.string.add_address_or_invite))
        assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.add_address_or_invite)) })
        assertTrue(calls.isEmpty(), "Choosing an input method must not begin a connection")
    }

    @Test
    fun addressConnectTrimsTheSubmittedValue() = withSheet { scene, calls ->
        scene.click(l10n(Res.string.add_address_or_invite))
        scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("  192.168.0.169  "))
        scene.draw()
        assertTrue(calls.isEmpty())
        scene.click(l10n(Res.string.connect))
        assertEquals(listOf("address:192.168.0.169"), calls)
    }

    @Test
    fun tailnetCandidatePrefillSeedsTheAddressWithoutConnecting() = withSheet(
        startWithAddress = true,
        initialAddress = "100.101.102.103",
        initialName = "studio",
    ) { scene, calls ->
        assertEquals("100.101.102.103", scene.addressField().editableText())
        assertTrue(
            scene.nodes().any { it.hasText(l10n(Res.string.add_address_prefill_from, "studio")) },
            "The prefill must say which peer it came from",
        )
        assertTrue(calls.isEmpty(), "A prefill is a starting point, never an automatic connection")
        scene.click(l10n(Res.string.connect))
        assertEquals(listOf("address:100.101.102.103"), calls, "Submitting the prefill goes through the same explicit verification flow")
    }

    @Test
    fun unnamedCandidatePrefillShowsAGenericNote() = withSheet(
        startWithAddress = true,
        initialAddress = "100.101.102.103",
    ) { scene, _ ->
        assertEquals("100.101.102.103", scene.addressField().editableText())
        assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.add_address_prefill)) })
    }

    @Test
    fun manualAddressEntryStartsEmptyAsBefore() = withSheet(startWithAddress = true) { scene, calls ->
        assertEquals("", scene.addressField().editableText())
        assertTrue(calls.isEmpty())
    }

    @Test
    fun addressHelpShowsPortDetailsOnRequest() = withSheet(startWithAddress = true) { scene, _ ->
        val portHint = l10n(Res.string.add_address_hint)
        assertFalse(scene.nodes().any { it.hasText(portHint) })
        scene.click(l10n(Res.string.add_address_help_title))
        assertTrue(scene.nodes().any { it.hasText(portHint) })
    }

    @Test
    fun idPasswordIsMaskedAndStillSubmits() = withSheet(startWithAddress = true) { scene, calls ->
        scene.addressField().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("123456789"))
        scene.draw()
        val password = scene.nodes().single { it.config.contains(SemanticsProperties.Password) }
        password.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("test-password"))
        scene.draw()
        scene.click(l10n(Res.string.connect))
        assertEquals(listOf("code"), calls)
    }

    @Test
    fun editingThePrefillSurvivesRecomposition() {
        val calls = mutableListOf<String>()
        val recompose = mutableStateOf(0)
        val scene = ImageComposeScene(1280, 720, Density(1f)) {
            LuminaTheme {
                recompose.value // a recomposition of the same open sheet must never reseed the field
                OmarchySetupSheet(
                    preview = null, error = null, busy = false,
                    startWithAddress = true,
                    initialAddress = "100.101.102.103",
                    initialName = "studio",
                    onPreview = {}, onConfirm = {}, onDismiss = {}, onVnc = {}, onRdp = {},
                    onDiscover = {}, onAddress = { calls.add("address:$it") },
                    onCode = { _, _ -> }, onSupportCode = {}, relayEnabled = true,
                )
            }
        }
        try {
            scene.draw()
            scene.addressField().config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("192.168.0.169"))
            scene.draw()
            assertEquals("192.168.0.169", scene.addressField().editableText())
            recompose.value += 1
            scene.draw()
            assertEquals(
                "192.168.0.169",
                scene.addressField().editableText(),
                "The same prefill recomposing must keep the person’s edit",
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun busyCloseCannotDismissThePendingOperation() = withSheet(busy = true) { scene, calls ->
        val close = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.cancel)) == true
        }
        assertTrue(close.config.contains(SemanticsProperties.Disabled))
        val point = close.boundsInRoot.center
        scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
        scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
        scene.draw()
        assertTrue(calls.isEmpty(), "A disabled close control must not cancel a busy pairing")
    }

    @Test
    fun previewRequiresExplicitTrustConfirmation() = withSheet(
        preview = PairingPreview("Studio computer", "192.168.0.169", "1234567890abcdef", true),
    ) { scene, calls ->
        assertTrue(scene.nodes().any { it.hasText("Studio computer") })
        assertTrue(scene.nodes().any { it.hasText("192.168.0.169") })
        assertTrue(scene.nodes().any { it.hasText("1234 5678 90AB CDEF") })
        assertTrue(calls.isEmpty(), "Showing the security code must not grant trust")
        scene.click(l10n(Res.string.ux_add_open))
        assertEquals(listOf("confirm"), calls)
    }

    @Test
    fun compactLargeTextKeepsHeaderReachableAndFormScrollable() {
        listOf(390 to 640, 844 to 390).forEach { (width, height) ->
            withSheet(width = width, height = height, fontScale = 1.5f) { scene, _ ->
                scene.click(l10n(Res.string.add_address_or_invite))
                scene.capture("lumina-onboarding-${width}x$height")
                val close = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.cancel)) == true
                }.touchBoundsInRoot
                assertTrue(close.width >= 44f && close.height >= 44f)
                assertTrue(close.left >= 0f && close.right <= width && close.top >= 0f && close.bottom <= height)
                scene.nodes().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .config[SemanticsActions.ScrollBy].action!!.invoke(0f, 1_000f)
                // ScrollBy schedules a coroutine; give native frame dispatch a
                // bounded opportunity to apply it before measuring the target.
                val deadline = System.nanoTime() + 1_000_000_000L
                while (scene.button(l10n(Res.string.connect)).boundsInRoot.height < 44f && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                    scene.draw()
                }
                scene.capture("lumina-onboarding-${width}x$height-scrolled")
                val connect = scene.button(l10n(Res.string.connect)).boundsInRoot
                assertTrue(connect.height >= 44f, "The submit action must remain reachable after scrolling at ${width}x$height: $connect")
                assertTrue(connect.left >= 0f && connect.right <= width && connect.top >= 0f && connect.bottom <= height)
            }
        }
    }
}
