package com.luminaflex.ui.components.home

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.ui.theme.LuminaTheme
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
        width: Int = 1280,
        height: Int = 720,
        fontScale: Float = 1f,
        test: (ImageComposeScene, MutableList<String>) -> Unit,
    ) {
        val calls = mutableListOf<String>()
        val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
            LuminaTheme {
                OmarchySetupSheet(
                    preview = preview, error = null, busy = busy,
                    onPreview = { calls.add("preview:$it") }, onConfirm = { calls.add("confirm") },
                    onDismiss = { calls.add("dismiss") }, onVnc = { calls.add("vnc") }, onRdp = { calls.add("rdp") },
                    onDiscover = { calls.add("discover") }, onAddress = { calls.add("address:$it") },
                    onCode = { _, _ -> calls.add("code") }, onSupportCode = { calls.add("support") }, relayEnabled = true,
                )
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
    fun desktopChoicesStayBoundedAndNavigationDoesNotConnect() = withSheet { scene, calls ->
        scene.capture("lumina-onboarding")
        val choice = scene.button("Address or invitation").boundsInRoot
        assertTrue(choice.width in 400f..520f, "Desktop choices must be compact, not stretched across the window")
        assertEquals(640f, choice.center.x, absoluteTolerance = 1f)
        assertTrue(choice.top >= 24f && choice.bottom <= 696f)
        scene.click("Address or invitation")
        assertTrue(scene.nodes().any { it.hasText("Address or invitation") })
        assertTrue(calls.isEmpty(), "Choosing an input method must not begin a connection")
    }

    @Test
    fun addressConnectTrimsTheSubmittedValue() = withSheet { scene, calls ->
        scene.click("Address or invitation")
        scene.nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
            .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("  192.168.0.169  "))
        scene.draw()
        assertTrue(calls.isEmpty())
        scene.click("Connect")
        assertEquals(listOf("address:192.168.0.169"), calls)
    }

    @Test
    fun busyCloseCannotDismissThePendingOperation() = withSheet(busy = true) { scene, calls ->
        val close = scene.nodes().single {
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Cancel") == true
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
        assertTrue(calls.isEmpty(), "Displaying an identity preview must not grant trust")
        scene.click("Verify computer identity")
        assertTrue(scene.nodes().any { it.hasText("1234 5678 90ab cdef") })
        assertTrue(calls.isEmpty())
        scene.click("Add and open")
        assertEquals(listOf("confirm"), calls)
    }

    @Test
    fun compactLargeTextKeepsHeaderReachableAndFormScrollable() {
        listOf(390 to 640, 844 to 390).forEach { (width, height) ->
            withSheet(width = width, height = height, fontScale = 1.5f) { scene, _ ->
                scene.click("Address or invitation")
                scene.capture("lumina-onboarding-${width}x$height")
                val close = scene.nodes().single {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains("Cancel") == true
                }.touchBoundsInRoot
                assertTrue(close.width >= 44f && close.height >= 44f)
                assertTrue(close.left >= 0f && close.right <= width && close.top >= 0f && close.bottom <= height)
                scene.nodes().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                    .config[SemanticsActions.ScrollBy].action!!.invoke(0f, 1_000f)
                // ScrollBy schedules a coroutine; give native frame dispatch a
                // bounded opportunity to apply it before measuring the target.
                val deadline = System.nanoTime() + 1_000_000_000L
                while (scene.button("Connect").boundsInRoot.height < 44f && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                    scene.draw()
                }
                scene.capture("lumina-onboarding-${width}x$height-scrolled")
                val connect = scene.button("Connect").boundsInRoot
                assertTrue(connect.height >= 44f, "The submit action must remain reachable after scrolling at ${width}x$height: $connect")
                assertTrue(connect.left >= 0f && connect.right <= width && connect.top >= 0f && connect.bottom <= height)
            }
        }
    }
}
