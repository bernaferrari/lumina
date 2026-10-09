package com.lumina.ui.marketing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionKeybind
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionShortcut
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionTheme
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.components.session.NativeDeckVideo
import com.lumina.ui.components.session.SessionControlDeck
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.omarchyWebsiteThemes
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.test.Test

/**
 * Records the real app being used, frame by frame, for the launch film: a stateful fixture
 * (workspace, focus and theme actions really change the app), driven by a human-paced cursor
 * or finger that moves on curved minimum-jerk paths, presses, drags and types. A no-op unless
 * `LUMINA_FILM_FRAMES` names an output directory; `LUMINA_MARKETING_DESKTOPS` supplies the
 * remote-screen PNGs. Frames are JPEGs at 30 fps, `<take>/f00001.jpg`…, for ffmpeg.
 */
@OptIn(ExperimentalComposeUiApi::class)
class FilmRecorderTest {
    private val out = System.getenv("LUMINA_FILM_FRAMES")?.let(::File)
    private val desktops = System.getenv("LUMINA_MARKETING_DESKTOPS")?.let(::File)
    private val fps = 30

    // ── Fixture state: what the remote Omarchy computer looks like right now ──
    private var theme by mutableStateOf("tokyo-night")
    private var workspace by mutableStateOf(1)
    private var focused by mutableStateOf("0x01")

    private val windows = listOf(
        Triple("0x01", "hyprland.rs — nvim", "nvim") to 1,
        Triple("0x02", "btop", "Alacritty") to 1,
        Triple("0x03", "~ — fastfetch", "Alacritty") to 1,
        Triple("0x04", "Omarchy — Chromium", "chromium") to 2,
        Triple("0x05", "Spotify", "Spotify") to 2,
        Triple("0x06", "Signal", "Signal") to 3,
        Triple("0x07", "Obsidian", "obsidian") to 4,
    )
    private val geometry = mapOf(
        "0x01" to listOf(10, 40, 1010, 1030),
        "0x02" to listOf(1030, 40, 880, 510),
        "0x03" to listOf(1030, 560, 880, 510),
        "0x04" to listOf(10, 40, 1260, 1030),
        "0x05" to listOf(1280, 40, 630, 1030),
        "0x06" to listOf(10, 40, 1900, 1030),
        "0x07" to listOf(10, 40, 1900, 1030),
    )

    private fun invoke(action: DesktopCompanionAction) {
        when (action.type) {
            "workspace" -> action.target?.toIntOrNull()?.let { ws ->
                workspace = ws
                focused = windows.first { it.second == ws }.first.first
            }
            "focus_window" -> action.target?.let { address ->
                windows.firstOrNull { it.first.first == address }?.let {
                    focused = address
                    workspace = it.second
                }
            }
            "theme" -> action.target?.let { if (omarchyWebsiteTheme("omarchy:$it") != null) theme = it }
        }
    }

    private fun snapshot(): DesktopCompanionSnapshot {
        val t = omarchyWebsiteTheme("omarchy:$theme")!!
        fun hex(c: Color) = "#%06X".format(c.value.toLong().ushr(32).toInt() and 0xFFFFFF)
        return DesktopCompanionSnapshot(
            schema = 1,
            supported = true,
            message = "${t.name} · Hyprland",
            theme = DesktopCompanionTheme(
                name = t.name,
                background = hex(t.background),
                foreground = hex(t.foreground),
                accent = hex(t.accent),
            ),
            workspaces = (1..4).map { id ->
                DesktopCompanionWorkspace(
                    id,
                    "$id",
                    active = id == workspace,
                    windows = windows.count {
                        it.second ==
                            id
                    },
                )
            },
            windows = windows.map { (w, ws) ->
                val g = geometry.getValue(w.first)
                DesktopCompanionWindow(w.first, w.second, w.third, ws, w.first == focused, x = g[0], y = g[1], width = g[2], height = g[3])
            },
            shortcuts = listOf(
                DesktopCompanionShortcut("semantic:fullscreen", "Fullscreen", "Super + F"),
                DesktopCompanionShortcut("semantic:floating", "Toggle floating", "Super + T"),
            ),
            keybinds = listOf(
                DesktopCompanionKeybind(listOf("SUPER"), "RETURN", "Terminal"),
                DesktopCompanionKeybind(listOf("SUPER"), "SPACE", "Launch apps"),
            ),
            menu = listOf(
                DesktopCompanionMenuItem("omarchy:style", label = "Style"),
                DesktopCompanionMenuItem("omarchy:style:theme", "omarchy:style", "Theme"),
            ) + omarchyWebsiteThemes.filter { it.dark }.take(12).map {
                DesktopCompanionMenuItem(
                    "omarchy:style:theme:${it.id}",
                    "omarchy:style:theme",
                    it.name,
                    action = DesktopCompanionAction("theme", it.id),
                )
            } + listOf(
                DesktopCompanionMenuItem("omarchy:trigger", label = "Trigger"),
                DesktopCompanionMenuItem("omarchy:trigger:toggle", "omarchy:trigger", "Toggle"),
            ),
            capabilities = listOf("move_window_to_workspace", "remote_navigation"),
            videoEnabled = true,
        )
    }

    private val pictures = mutableMapOf<String, ImageBitmap?>()
    private fun picture(t: String, ws: Int): ImageBitmap? = pictures.getOrPut("$t-$ws") {
        val file = desktops?.let { File(it, "desktop-$t-$ws.png") }?.takeIf { it.exists() }
            ?: desktops?.let { File(it, "desktop-$t-1.png") }?.takeIf { it.exists() }
        file?.let { org.jetbrains.skia.Image.makeFromEncoded(it.readBytes()).toComposeImageBitmap() }
    }

    /** The remote screen, sliding between workspaces the way Hyprland does. */
    @Composable
    private fun RemoteScreen(modifier: Modifier = Modifier) {
        AnimatedContent(
            targetState = theme to workspace,
            transitionSpec = {
                val (oldTheme, oldWs) = initialState
                val (newTheme, newWs) = targetState
                if (oldTheme != newTheme || oldWs == newWs) {
                    androidx.compose.animation.fadeIn(tween(450)) togetherWith androidx.compose.animation.fadeOut(tween(450))
                } else {
                    val dir = if (newWs > oldWs) 1 else -1
                    slideInHorizontally(tween(420)) { it * dir } togetherWith slideOutHorizontally(tween(420)) { -it * dir }
                }
            },
            modifier = modifier,
            label = "remote",
        ) { (t, ws) ->
            picture(t, ws)?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        }
    }

    @Composable
    private fun Deck() {
        SessionControlDeck(
            visible = true,
            fullScreen = true,
            hostName = "omarchy",
            hostId = "omarchy",
            snapshot = snapshot(),
            loading = false,
            errorMessage = null,
            watchOnly = false,
            onRefresh = {},
            onDismiss = {},
            onDisconnect = {},
            onInvokeAction = ::invoke,
            sessionInputAvailable = true,
            favorites = listOf(CompanionFavorite(CompanionFavoriteSource.SHORTCUT, "semantic:fullscreen", "Fullscreen")),
            sessionColorScheme = MaterialTheme.colorScheme,
            nativeVideo = NativeDeckVideo(
                enabled = true, changing = false, live = true, connected = true, error = null,
                width = 1920, height = 1080, touchMode = false, audioSupported = true, audioEnabled = true,
                onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {},
                surface = { RemoteScreen(Modifier.fillMaxSize()) },
            ),
        )
    }

    // ── Recorder: a scene, a clock, a pointer, and frames on disk ──
    private inner class Take(
        name: String,
        val width: Int,
        val height: Int,
        val scale: Float,
        val touch: Boolean,
        /** A second, input-free scene rendered on every frame from the same state (the computer). */
        mirror: Pair<androidx.compose.ui.unit.IntSize, @Composable () -> Unit>? = null,
        content: @Composable () -> Unit,
    ) : AutoCloseable {
        private val dir = File(out, name).apply {
            deleteRecursively()
            mkdirs()
        }
        private val marks = linkedMapOf<String, Double>()
        private val markFile = File(out, "$name.marks.json")

        /** Note when something happens, so the film can caption that exact moment. */
        fun mark(label: String) {
            marks[label] = frame / fps.toDouble()
            markFile.writeText(marks.entries.joinToString(",\n", "{\n", "\n}\n") { "  \"${it.key}\": ${"%.3f".format(it.value)}" })
        }
        private val mirrorDir = mirror?.let {
            File(out, "$name-mirror").apply {
                deleteRecursively()
                mkdirs()
            }
        }
        private val mirrorScene = mirror?.let { (size, body) ->
            ImageComposeScene(size.width, size.height, Density(1f)) {
                LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:$theme")!!.colorScheme()) { body() }
            }
        }
        private var frame = 0
        private var clock = 0L
        var pointer by mutableStateOf<Offset?>(null)
        var pressed by mutableStateOf(false)
        private val scene = ImageComposeScene((width * scale).roundToInt(), (height * scale).roundToInt(), Density(scale)) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:$theme")!!.colorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    content()
                    Pointer()
                }
            }
        }

        @Composable
        private fun Pointer() {
            val at = pointer ?: return
            val density = LocalDensity.current
            val dp = with(density) { IntOffset(at.x.roundToInt(), at.y.roundToInt()) }
            if (touch) {
                val r = with(density) { 28.dp.roundToPx() }
                Box(
                    Modifier.offset { IntOffset(dp.x - r, dp.y - r) }.size(56.dp).clip(CircleShape)
                        .background(Color.White.copy(alpha = if (pressed) 0.6f else 0.42f))
                        .border(3.dp, Color.White.copy(alpha = 0.9f), CircleShape),
                )
            } else {
                Canvas(Modifier.offset { dp }.size(28.dp)) {
                    val s = size.width / 24f
                    val arrow = Path().apply {
                        moveTo(3 * s, 2 * s)
                        lineTo(3 * s, 20 * s)
                        lineTo(8 * s, 15 * s)
                        lineTo(11.5f * s, 22 * s)
                        lineTo(14.5f * s, 20.6f * s)
                        lineTo(11 * s, 14 * s)
                        lineTo(18 * s, 14 * s)
                        close()
                    }
                    drawPath(arrow, Color.White)
                    drawPath(arrow, Color.Black, style = Stroke(width = 1.4f * s))
                }
            }
        }

        private fun nodes(): List<SemanticsNode> {
            fun all(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::all)
            return scene.semanticsOwners.flatMap { all(it.rootSemanticsNode) }
        }

        private fun SemanticsNode.has(label: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
            config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true

        /** Center of the clickable element showing [label], in scene pixels. */
        fun target(label: String, last: Boolean = false): Offset {
            val hits = nodes().filter { n ->
                n.config.getOrNull(SemanticsActions.OnClick) != null &&
                    (n.has(label) || n.children.any { it.has(label) })
            }
            val node = (if (last) hits.lastOrNull() else hits.firstOrNull()) ?: error("Nothing clickable labelled \"$label\"")
            return node.boundsInRoot.center
        }

        /** Advance the film by [seconds], writing a frame every 1/fps. */
        fun hold(seconds: Double) = repeat((seconds * fps).roundToInt()) { tick() }

        private fun tick(after: () -> Unit = {}) {
            after()
            Snapshot.sendApplyNotifications()
            clock += 1_000_000_000L / fps
            val image = scene.render(clock)
            frame++
            File(dir, "f%05d.jpg".format(frame)).writeBytes(image.encodeToData(EncodedImageFormat.JPEG, 92)!!.bytes)
            image.close()
            mirrorScene?.let { m ->
                val mirrored = m.render(clock)
                File(mirrorDir, "f%05d.jpg".format(frame)).writeBytes(mirrored.encodeToData(EncodedImageFormat.JPEG, 92)!!.bytes)
                mirrored.close()
            }
        }

        private fun send(type: PointerEventType, at: Offset) {
            // Compose reads "held" from the buttons for touch too; without it a moving finger is a hover.
            val buttons = if (pressed) PointerButtons(isPrimaryPressed = true) else PointerButtons()
            scene.sendPointerEvent(
                eventType = type,
                position = at,
                timeMillis = clock / 1_000_000,
                // Desktop Compose emulates touch unevenly; mouse drags drive the same gesture detectors.
                type = PointerType.Mouse,
                buttons = buttons,
                button = if (type != PointerEventType.Move) PointerButton.Primary else null,
            )
        }

        /** Move like a hand: a slight arc, minimum-jerk speed, duration growing with distance. */
        fun moveTo(to: Offset, seconds: Double? = null) {
            val from = pointer ?: Offset(to.x + width * scale * 0.18f, to.y + height * scale * 0.22f).also { pointer = it }
            val dist = hypot(to.x - from.x, to.y - from.y)
            val dur = seconds ?: (0.45 + dist / (1700.0 * scale))
            val n = (dur * fps).roundToInt().coerceAtLeast(1)
            val normal = Offset(-(to.y - from.y), to.x - from.x) * (0.12f)
            val c1 = from + (to - from) * 0.3f + normal
            val c2 = from + (to - from) * 0.75f + normal * 0.5f
            for (i in 1..n) {
                val t = i.toFloat() / n
                val e = t * t * t * (10 - 15 * t + 6 * t * t)
                val u = 1 - e
                val p = from * (u * u * u) + c1 * (3 * u * u * e) + c2 * (3 * u * e * e) + to * (e * e * e)
                tick {
                    pointer = p
                    send(PointerEventType.Move, p)
                }
            }
        }

        fun press() {
            pressed = true
            send(PointerEventType.Press, pointer!!)
        }
        fun release() {
            pressed = false
            send(PointerEventType.Release, pointer!!)
        }

        fun click(label: String, last: Boolean = false) {
            moveTo(target(label, last))
            hold(0.18)
            press()
            tick()
            tick()
            release()
            hold(0.1)
        }

        /** A finger or mouse drag from where the pointer is, [dx]/[dy] in scene pixels. */
        fun drag(dx: Float, dy: Float = 0f, seconds: Double = 0.55) {
            press()
            hold(0.08)
            moveTo(pointer!! + Offset(dx, dy), seconds)
            hold(0.04)
            release()
        }

        /** Type into the focused field one character at a time, at a person's pace. */
        fun type(text: String, perChar: Double = 0.11) {
            for (i in 1..text.length) {
                nodes().first { it.config.getOrNull(SemanticsActions.SetText) != null }
                    .config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(text.take(i)))
                hold(perChar + (if (i % 3 == 0) 0.05 else 0.0))
            }
        }

        fun leave() {
            pointer = null
        }

        init {
            repeat(20) {
                Snapshot.sendApplyNotifications()
                clock += 50_000_000L
                scene.render(clock).close()
            }
        }
        override fun close() {
            scene.close()
            mirrorScene?.close()
        }
    }

    private fun reset() {
        theme = "tokyo-night"
        workspace = 1
        focused = "0x01"
    }

    /** Phone in hand, the computer beside it: one state, both screens. */
    @Test fun connected() {
        if (out == null) return
        reset()
        com.lumina.ui.platform.desktopTouchPreview = true
        try {
            Take(
                "connected",
                390,
                844,
                2f,
                touch = true,
                mirror = androidx.compose.ui.unit.IntSize(1920, 1080) to { RemoteScreen(Modifier.fillMaxSize()) },
            ) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { Deck() }
            }.use { take ->
                take.hold(1.0)
                // Swipe the workspace pill: the computer slides to workspace 2.
                take.moveTo(take.target("Workspace 1 of 4"), 0.9)
                take.hold(0.3)
                take.drag(-130f, seconds = 0.9)
                take.mark("workspace")
                take.hold(1.6)
                // Swipe the focused window: the next window on the workspace takes focus.
                take.moveTo(take.target("Omarchy — Chromium, open windows") + Offset(-60f, 0f), 0.7)
                take.hold(0.2)
                take.drag(-200f, seconds = 0.5)
                take.mark("focus")
                take.hold(1.3)
                // Spread the workspaces and tap back to 1.
                take.click("Workspace 2 of 4")
                take.mark("spread")
                take.hold(0.6)
                take.click("1")
                take.mark("back")
                take.hold(1.4)
                // Open the Omarchy menu and pick a theme: both screens repaint.
                take.click("Omarchy menu")
                take.mark("menu")
                take.hold(0.7)
                take.click("Style")
                take.hold(0.4)
                take.click("Theme")
                take.hold(0.5)
                take.click("Gruvbox")
                take.mark("theme")
                take.hold(1.4)
                take.click("Close menu")
                take.hold(1.6)
                take.leave()
                take.hold(0.6)
            }
        } finally {
            com.lumina.ui.platform.desktopTouchPreview = false
        }
    }

    /** At a desk: the Lumina window, used with a mouse. */
    @Test fun desk() {
        if (out == null) return
        reset()
        Take("desk", 1440, 900, 4f / 3f, touch = false) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { Deck() }
        }.use { take ->
            take.hold(0.8)
            // Click workspace 2 in the header; Hyprland slides.
            take.click("2")
            take.mark("workspace")
            take.hold(1.4)
            // Open every window, then search like you would on Omarchy.
            take.click("Search windows and actions")
            take.mark("search")
            take.hold(0.5)
            take.type("spotify")
            take.hold(0.5)
            take.click("Spotify")
            take.mark("spotify")
            take.hold(1.2)
            take.click("1")
            take.hold(1.0)
            take.click("Windows", last = true)
            take.mark("windows")
            take.hold(2.0)
            take.leave()
            take.hold(0.5)
        }
    }
}
