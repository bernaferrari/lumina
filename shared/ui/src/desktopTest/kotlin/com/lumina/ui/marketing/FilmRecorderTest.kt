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
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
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
import com.lumina.engine.protocol.DesktopCompanionViewport
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.engine.protocol.DesktopCompanionWorkspace
import com.lumina.ui.components.session.NativeDeckVideo
import com.lumina.ui.components.session.SessionControlDeck
import com.lumina.ui.res.Res
import com.lumina.ui.res.home_theme
import com.lumina.ui.res.session_close_menu
import com.lumina.ui.res.session_omarchy_menu
import com.lumina.ui.res.session_search_windows_and_actions
import com.lumina.ui.res.session_windows
import com.lumina.ui.res.sui_workspace_of
import com.lumina.ui.testing.l10n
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

    private val titles = linkedMapOf(
        "0x01" to Triple("0x01", "hyprland.rs — nvim", "nvim"),
        "0x02" to Triple("0x02", "btop", "Alacritty"),
        "0x03" to Triple("0x03", "~ — fastfetch", "Alacritty"),
        "0x04" to Triple("0x04", "Omarchy — Chromium", "chromium"),
        "0x05" to Triple("0x05", "Spotify", "Spotify"),
        "0x06" to Triple("0x06", "Signal", "Signal"),
        "0x07" to Triple("0x07", "Obsidian", "obsidian"),
    )

    /** Where each window was painted in the captured desktops: its picture comes from there. */
    private val home = mapOf(
        "0x01" to (1 to listOf(10, 40, 1010, 1030)),
        "0x02" to (1 to listOf(1030, 40, 880, 510)),
        "0x03" to (1 to listOf(1030, 560, 880, 510)),
        // Measured from desktop-*-2.png: Chromium ends at 1159, Spotify starts at 1169.
        "0x04" to (2 to listOf(10, 40, 1150, 1030)),
        "0x05" to (2 to listOf(1170, 40, 740, 1030)),
        "0x06" to (3 to listOf(10, 40, 1900, 1030)),
        "0x07" to (4 to listOf(10, 40, 1900, 1030)),
    )

    /** Each workspace's tiling order, master first, like Hyprland's master layout. */
    private val tiling = androidx.compose.runtime.mutableStateMapOf(
        1 to listOf("0x01", "0x02", "0x03"),
        2 to listOf("0x04", "0x05"),
        3 to listOf("0x06"),
        4 to listOf("0x07"),
    )
    private val masterWidth = androidx.compose.runtime.mutableStateMapOf(1 to 1010, 2 to 1150, 3 to 1010, 4 to 1010)

    private val windows: List<Pair<Triple<String, String, String>, Int>>
        get() = tiling.entries.sortedBy { it.key }.flatMap { (ws, list) -> list.map { titles.getValue(it) to ws } }

    /** The master layout on a 1920×1080 screen under a 40px bar, with 10px gaps. */
    private val geometry: Map<String, List<Int>>
        get() = tiling.flatMap { (ws, list) ->
            val master = masterWidth.getValue(ws)
            list.mapIndexed { index, address ->
                address to when {
                    list.size == 1 -> listOf(10, 40, 1900, 1030)
                    index == 0 -> listOf(10, 40, master, 1030)
                    else -> {
                        val rows = list.size - 1
                        val h = (1030 - 10 * (rows - 1)) / rows
                        listOf(20 + master, 40 + (index - 1) * (h + 10), 1890 - master, h)
                    }
                }
            }
        }.toMap()
    private fun invoke(action: DesktopCompanionAction) {
        when (action.type) {
            "workspace" -> action.target?.toIntOrNull()?.let { ws ->
                workspace = ws
                windows.firstOrNull { it.second == ws }?.let { focused = it.first.first }
            }
            "focus_window" -> action.target?.let { address ->
                windows.firstOrNull { it.first.first == address }?.let {
                    focused = address
                    workspace = it.second
                }
            }
            "theme" -> action.target?.let { if (omarchyWebsiteTheme("omarchy:$it") != null) theme = it }
            "reorder_window" -> action.target?.split('@')?.let { (source, target) ->
                val ws = tiling.entries.firstOrNull { source in it.value }?.key ?: return@let
                tiling[ws] = tiling.getValue(ws).map {
                    when (it) {
                        source -> target
                        target -> source
                        else -> it
                    }
                }
                focused = source
            }
            "move_window_to_workspace" -> action.target?.split('@')?.let { parts ->
                val address = parts.first()
                val to = parts.last().toIntOrNull() ?: return@let
                val from = tiling.entries.firstOrNull { address in it.value }?.key ?: return@let
                tiling[from] = tiling.getValue(from) - address
                tiling[to] = tiling.getValue(to) + address
                tiling[from]?.firstOrNull()?.let { focused = it }
            }
            "close_window" -> action.target?.let { address ->
                val ws = tiling.entries.firstOrNull { address in it.value }?.key ?: return@let
                tiling[ws] = tiling.getValue(ws) - address
                tiling[ws]?.firstOrNull()?.let { focused = it }
            }
            "resize_window" -> action.target?.split('@')?.let { parts ->
                val address = parts[0]
                val width = parts.getOrNull(2)?.toIntOrNull() ?: return@let
                val ws = tiling.entries.firstOrNull { address in it.value }?.key ?: return@let
                val master = if (tiling.getValue(ws).firstOrNull() == address) width else 1890 - width
                masterWidth[ws] = master.coerceIn(480, 1420)
            }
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
            capabilities = listOf(
                "move_window_to_workspace",
                "remote_navigation",
                "reorder_window",
                "resize_window",
                "window_state",
                "close_window",
            ),
            videoEnabled = true,
            workspaceViewport = DesktopCompanionViewport(0, 0, 1920, 1080),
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
        ) { (t, ws) -> SemanticDesktop(t, ws) }
    }

    /**
     * The remote screen drawn from the fixture's own tiling: the bar and wallpaper from the
     * capture, and each window cut from where it was captured and placed where it is now.
     * So a swap, a move or a close shows on screen exactly as Hyprland would do it.
     */
    @Composable
    private fun SemanticDesktop(t: String, ws: Int) {
        val base = picture(t, ws) ?: return
        val palette = omarchyWebsiteTheme("omarchy:$t")!!
        val background = palette.background
        val accent = palette.accent
        val muted = palette.foreground.copy(alpha = 0.25f)
        val placed = (tiling[ws] ?: emptyList()).map { address ->
            val g = geometry.getValue(address)
            val target = androidx.compose.ui.geometry.Rect(
                g[0].toFloat(),
                g[1].toFloat(),
                (g[0] + g[2]).toFloat(),
                (g[1] + g[3]).toFloat(),
            )
            // Keyed by window, so each one slides from where it was, not from its list slot.
            androidx.compose.runtime.key(address) {
                address to androidx.compose.animation.core.animateRectAsState(target, tween(380), label = address).value
            }
        }
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            val ratio = 1920f / 1080f
            val w = minOf(maxWidth, maxHeight * ratio)
            androidx.compose.foundation.Canvas(Modifier.size(w, w / ratio).testTag("remote-screen")) {
                val k = size.width / 1920f
                drawRect(background)
                drawImage(
                    base,
                    srcSize = androidx.compose.ui.unit.IntSize(base.width, (40f * base.height / 1080f).roundToInt()),
                    dstSize = androidx.compose.ui.unit.IntSize(size.width.roundToInt(), (40f * k).roundToInt()),
                )
                placed.forEach { (address, rect) ->
                    val (homeWs, g) = home.getValue(address)
                    val source = picture(t, homeWs) ?: base
                    val sx = source.width / 1920f
                    // Inside Hyprland's 2px border, at the captured scale: a wider window shows
                    // more of its own background rather than stretched text.
                    val inset = 2
                    val srcX = ((g[0] + inset) * sx).roundToInt()
                    val srcY = ((g[1] + inset) * sx).roundToInt()
                    val srcW = ((g[2] - inset * 2) * sx).roundToInt()
                    val srcH = ((g[3] - inset * 2) * sx).roundToInt()
                    val dstX = (rect.left + inset) * k
                    val dstY = (rect.top + inset) * k
                    val dstW = (rect.width - inset * 2) * k
                    val dstH = (rect.height - inset * 2) * k
                    val scale = dstH / srcH
                    val shownW = minOf(srcW.toFloat(), dstW / scale)
                    val fill = source.toPixelMap(srcX + srcW - 4, srcY + srcH / 2, 1, 1)[0, 0]
                    drawRect(fill, Offset(dstX, dstY), Size(dstW, dstH))
                    drawImage(
                        source,
                        srcOffset = androidx.compose.ui.unit.IntOffset(srcX, srcY),
                        srcSize = androidx.compose.ui.unit.IntSize(shownW.roundToInt(), srcH),
                        dstOffset = androidx.compose.ui.unit.IntOffset(dstX.roundToInt(), dstY.roundToInt()),
                        dstSize = androidx.compose.ui.unit.IntSize((shownW * scale).roundToInt(), dstH.roundToInt()),
                    )
                    val border = if (address == focused) accent else muted
                    drawRect(
                        border,
                        Offset(rect.left * k, rect.top * k),
                        Size(rect.width * k, rect.height * k),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(inset * k),
                    )
                }
            }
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

        /** A point on the remote screen, in host pixels (1920×1080), as scene pixels. */
        fun host(x: Int, y: Int): Offset {
            val screen = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == "remote-screen" }
                ?: error("The remote screen isn't showing")
            val r = screen.boundsInRoot
            return Offset(r.left + x / 1920f * r.width, r.top + y / 1080f * r.height)
        }

        /** The middle of a window as it's tiled right now. */
        fun window(address: String): Offset {
            val g = geometry.getValue(address)
            return host(g[0] + g[2] / 2, g[1] + g[3] / 2)
        }

        /** Rest a finger on [from] until the window lifts, carry it to [to], and let go. */
        fun lift(from: Offset, to: Offset, carry: Double = 1.1) {
            moveTo(from)
            hold(0.25)
            press()
            hold(0.75)
            moveTo(to, carry)
            hold(0.55)
            release()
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
        tiling.clear()
        tiling.putAll(mapOf(1 to listOf("0x01", "0x02", "0x03"), 2 to listOf("0x04", "0x05"), 3 to listOf("0x06"), 4 to listOf("0x07")))
        masterWidth.putAll(mapOf(1 to 1010, 2 to 1150, 3 to 1010, 4 to 1010))
    }

    /** Windows you can pick up: swap two, send one to the next workspace, close one. */
    @Test fun lift() {
        if (out == null) return
        reset()
        com.lumina.ui.platform.desktopTouchPreview = true
        try {
            Take(
                "lift",
                390,
                844,
                2f,
                touch = true,
                mirror = androidx.compose.ui.unit.IntSize(1920, 1080) to { RemoteScreen(Modifier.fillMaxSize()) },
            ) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { Deck() }
            }.use { take ->
                take.hold(1.0)
                // Pick up btop and drop it on nvim: they trade places.
                take.lift(take.window("0x02"), take.window("0x01"))
                take.mark("swap")
                take.hold(1.6)
                // Carry fastfetch to the right edge: it moves to workspace 2.
                take.lift(take.window("0x03"), Offset(take.width * take.scale - 14f, take.window("0x03").y))
                take.mark("move")
                take.hold(1.6)
                // And drop btop on Close.
                // The Close zone sits 28dp above the picture's bottom edge and is 48dp tall.
                take.lift(take.window("0x02"), Offset(take.width * take.scale / 2f, take.height * take.scale - 52f * take.scale))
                take.mark("close")
                take.hold(1.8)
            }
        } finally {
            com.lumina.ui.platform.desktopTouchPreview = false
        }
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
                take.click(l10n(Res.string.sui_workspace_of, "2", "4"))
                take.mark("spread")
                take.hold(0.6)
                take.click("1")
                take.mark("back")
                take.hold(1.4)
                // Open the Omarchy menu and pick a theme: both screens repaint.
                take.click(l10n(Res.string.session_omarchy_menu))
                take.mark("menu")
                take.hold(0.7)
                take.click("Style")
                take.hold(0.4)
                take.click(l10n(Res.string.home_theme))
                take.hold(0.5)
                take.click("Gruvbox")
                take.mark("theme")
                take.hold(1.4)
                take.click(l10n(Res.string.session_close_menu))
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
            take.click(l10n(Res.string.session_search_windows_and_actions))
            take.mark("search")
            take.hold(0.5)
            take.type("spotify")
            take.hold(0.5)
            take.click("Spotify")
            take.mark("spotify")
            take.hold(1.2)
            take.click("1")
            take.hold(1.0)
            take.click(l10n(Res.string.session_windows), last = true)
            take.mark("windows")
            take.hold(2.0)
            take.leave()
            take.hold(0.5)
        }
    }
}
