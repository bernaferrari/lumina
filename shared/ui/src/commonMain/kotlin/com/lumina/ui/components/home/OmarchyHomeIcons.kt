package com.lumina.ui.components.home

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.viewmodel.isUnverifiedTailnetDevice

internal fun RemoteHost.homeDeviceIcon(): ImageVector =
    if (isUnverifiedTailnetDevice(this)) OmarchyHomeIcons.Route else platformDeviceIcon(platform, displayName)

/**
 * What kind of computer a row is, at a glance: a laptop for a Mac, panes for Windows, a
 * prompt for Linux, Omarchy's own mark for an Omarchy machine, a phone for phones.
 * Omarchy has no flag of its own on the wire; its machines are named "omarchy" by default.
 */
internal fun platformDeviceIcon(platform: com.lumina.domain.model.Platform, name: String): ImageVector = when (platform) {
    com.lumina.domain.model.Platform.MACOS -> OmarchyHomeIcons.Laptop
    com.lumina.domain.model.Platform.WINDOWS -> OmarchyHomeIcons.WindowsPanes
    com.lumina.domain.model.Platform.LINUX ->
        if (name.contains("omarchy", ignoreCase = true)) OmarchyHomeIcons.OmarchyMark else OmarchyHomeIcons.LinuxPrompt
    com.lumina.domain.model.Platform.ANDROID, com.lumina.domain.model.Platform.IOS -> OmarchyHomeIcons.Phone
    com.lumina.domain.model.Platform.WEB -> OmarchyHomeIcons.Computer
}

/** Fine, rounded line icons taken from the visual language of the supplied home-page reference. */
internal object OmarchyHomeIcons {
    private fun icon(name: String, draw: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            path(
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                pathBuilder = draw,
            )
        }.build()

    /** The same stroke style from SVG path data (24×24 viewBox), for compact definitions. */
    private fun svg(name: String, pathData: String) = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = androidx.compose.ui.graphics.vector.addPathNodes(pathData),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
    }.build()

    // Session tools.
    // A laptop trackpad: the surface over its two buttons.
    val Trackpad = svg("OmarchyTrackpad", "M4 4h16v16H4z M4 15h16 M12 15v5")
    val Keyboard = svg("OmarchyKeyboard", "M2 5h20v14H2z M5 9h1 M9 9h1 M13 9h1 M17 9h1 M5 13h1 M9 13h1 M13 13h1 M17 13h1 M7 16h10")

    // A pushpin: head cap, pinched waist, flared collar, short needle. Symmetric about x = 12.
    private const val PIN_BODY = "M8 3h8v2.5c-1 0-1.6.6-1.6 1.6v2.4l2.6 3.2V14H7v-1.3l2.6-3.2V7.1C9.6 6.1 9 5.5 8 5.5z"
    val Pin = svg("OmarchyPin", "$PIN_BODY M12 14v7")

    /** The pin while it holds something in place: the same outline, solid. */
    val PinFilled = ImageVector.Builder("OmarchyPinFilled", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = androidx.compose.ui.graphics.vector.addPathNodes(PIN_BODY),
            fill = SolidColor(Color.Black),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
        )
        addPath(
            pathData = androidx.compose.ui.graphics.vector.addPathNodes("M12 14v7"),
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.6f,
            strokeLineCap = StrokeCap.Round,
        )
    }.build()
    val Paste = svg("OmarchyPaste", "M9 4h6v3H9z M8 5H5v16h14V5h-3 M9 12h6 M9 16h4")
    val Eye = svg("OmarchyEye", "M2 12s4-7 10-7 10 7 10 7-4 7-10 7-10-7-10-7z M12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6")
    val Upload = svg("OmarchyUpload", "M12 16V4 M7 9l5-5 5 5 M4 20h16")
    val Download = svg("OmarchyDownload", "M12 4v12 M7 11l5 5 5-5 M4 20h16")
    val Bell = svg("OmarchyBell", "M6 16v-5a6 6 0 0 1 12 0v5l2 2H4z M10 20a2 2 0 0 0 4 0")
    val Folder = svg("OmarchyFolder", "M3 6h6l2 2h10v11H3z")
    val Camera = svg("OmarchyCamera", "M4 8h4l2-3h4l2 3h4v11H4z M12 11a3 3 0 1 0 0 6 3 3 0 0 0 0-6")
    val Chat = svg("OmarchyChat", "M4 5h16v11H9l-5 4z")
    val Pointer = svg("OmarchyPointer", "M5 3l14 7-6 2-2 6z")
    val Phone = svg("OmarchyPhone", "M7 2h10v20H7z M10 18h4")

    // Kinds of computer, for computer rows.
    val Laptop = svg("OmarchyLaptop", "M5 5h14v10H5z M2.5 19h19 M5 15l-2.5 4 M19 15l2.5 4")
    val WindowsPanes = svg("OmarchyWindowsPanes", "M4 5h7v6.5H4z M13 5h7v6.5h-7z M4 13.5h7V20H4z M13 13.5h7V20h-7z")
    val LinuxPrompt = svg("OmarchyLinuxPrompt", "M3 4h18v13H3z M8 21h8 M12 17v4 M7 8.5l2.5 2-2.5 2 M11.5 12.5h4")

    /** Omarchy's mark: a square that opens at the corner, around a smaller one. */
    val OmarchyMark = svg("OmarchyMark", "M11 20H4V4h16v10 M20 18v2h-5 M8 16V8h8v5")
    val Swap = svg("OmarchySwap", "M7 7h13 M16 3l4 4-4 4 M17 17H4 M8 13l-4 4 4 4")
    val Users = svg("OmarchyUsers", "M9 11a3 3 0 1 0 0-6 3 3 0 0 0 0 6 M3 20c0-3 3-5 6-5s6 2 6 5 M16 5a3 3 0 0 1 0 6 M21 20c0-3-2-4.5-4-5")
    val Volume = svg("OmarchyVolume", "M4 9h4l5-4v14l-5-4H4z M17 9a4 4 0 0 1 0 6")
    val Mute = svg("OmarchyMute", "M4 9h4l5-4v14l-5-4H4z M17 9l4 6 M21 9l-4 6")
    val Record = svg("OmarchyRecord", "M12 7a5 5 0 1 0 0 10 5 5 0 0 0 0-10")
    val Key = svg("OmarchyKey", "M8 3a5 5 0 1 0 0 10 5 5 0 0 0 0-10 M12 11l9 9 M16 15l3-3 M18 17l3-3")
    val Send = svg("OmarchySend", "M4 12l16-8-6 16-3-7z")
    val Scroll = svg("OmarchyScroll", "M8 4v16 M4 8l4-4 4 4 M16 20V4 M12 16l4 4 4-4")
    val Bolt = svg("OmarchyBolt", "M13 2L4 14h7l-1 8 9-12h-7z")
    val Grid = svg("OmarchyGrid", "M4 4h7v7H4z M13 4h7v7h-7z M4 13h7v7H4z M13 13h7v7h-7z")
    val Fullscreen = svg("OmarchyFullscreen", "M4 9V4h5 M20 9V4h-5 M4 15v5h5 M20 15v5h-5")
    val Info = svg("OmarchyInfo", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M12 11v6 M12 7h.01")
    val Command =
        svg(
            "OmarchyCommand",
            "M9 9h6v6H9z M9 9V6a3 3 0 1 0-3 3h3 M15 9V6a3 3 0 1 1 3 3h-3 M9 15v3a3 3 0 1 1-3-3h3 M15 15v3a3 3 0 1 0 3-3h-3",
        )
    val HideControls = svg("OmarchyHideControls", "M3 7h18v10H3z M7 21h10 M9 12h6")

    val Computer = icon("OmarchyComputer") {
        moveTo(3f, 4f)
        horizontalLineTo(21f)
        verticalLineTo(17f)
        horizontalLineTo(3f)
        close()
        moveTo(8f, 21f)
        horizontalLineTo(16f)
        moveTo(12f, 17f)
        verticalLineTo(21f)
    }

    val Search = icon("OmarchySearch") {
        moveTo(10f, 3f)
        curveTo(6.134f, 3f, 3f, 6.134f, 3f, 10f)
        curveTo(3f, 13.866f, 6.134f, 17f, 10f, 17f)
        curveTo(13.866f, 17f, 17f, 13.866f, 17f, 10f)
        curveTo(17f, 6.134f, 13.866f, 3f, 10f, 3f)
        close()
        moveTo(15f, 15f)
        lineTo(21f, 21f)
    }

    val Add = icon("OmarchyAdd") {
        moveTo(12f, 5f)
        verticalLineTo(19f)
        moveTo(5f, 12f)
        horizontalLineTo(19f)
    }

    /** Three dots drawn heavier than the line icons: at 1.6 they shrank to specks next to them. */
    val More = ImageVector.Builder("OmarchyMore", 24.dp, 24.dp, 24f, 24f).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 3.2f,
            strokeLineCap = StrokeCap.Round,
        ) {
            moveTo(5f, 12f)
            lineTo(5.01f, 12f)
            moveTo(12f, 12f)
            lineTo(12.01f, 12f)
            moveTo(19f, 12f)
            lineTo(19.01f, 12f)
        }
    }.build()

    val Close = icon("OmarchyClose") {
        moveTo(6f, 6f)
        lineTo(18f, 18f)
        moveTo(18f, 6f)
        lineTo(6f, 18f)
    }

    val Forward = icon("OmarchyForward") {
        moveTo(9f, 5f)
        lineTo(16f, 12f)
        lineTo(9f, 19f)
    }

    val Power = icon("OmarchyPower") {
        moveTo(12f, 2f)
        verticalLineTo(12f)
        moveTo(6f, 5f)
        arcTo(9f, 9f, 0f, true, false, 18f, 5f)
    }

    val Edit = icon("OmarchyEdit") {
        moveTo(4f, 20f)
        horizontalLineTo(8f)
        lineTo(19f, 9f)
        lineTo(15f, 5f)
        lineTo(4f, 16f)
        close()
        moveTo(13f, 7f)
        lineTo(17f, 11f)
    }

    val Route = icon("OmarchyRoute") {
        moveTo(4f, 5f)
        horizontalLineTo(9f)
        verticalLineTo(10f)
        horizontalLineTo(4f)
        close()
        moveTo(15f, 14f)
        horizontalLineTo(20f)
        verticalLineTo(19f)
        horizontalLineTo(15f)
        close()
        moveTo(6.5f, 10f)
        verticalLineTo(16.5f)
        horizontalLineTo(15f)
        moveTo(9f, 7.5f)
        horizontalLineTo(17.5f)
        verticalLineTo(14f)
    }

    val Remote = icon("OmarchyRemote") {
        moveTo(7f, 2f)
        horizontalLineTo(17f)
        verticalLineTo(22f)
        horizontalLineTo(7f)
        close()
        moveTo(10f, 18f)
        horizontalLineTo(14f)
    }

    val Warning = icon("OmarchyWarning") {
        moveTo(12f, 3f)
        lineTo(2f, 21f)
        horizontalLineTo(22f)
        close()
        moveTo(12f, 9f)
        verticalLineTo(14f)
        moveTo(12f, 17f)
        lineTo(12.01f, 17f)
    }

    val Theme = icon("OmarchyTheme") {
        moveTo(12f, 3f)
        arcTo(9f, 9f, 0f, true, false, 21f, 12f)
        horizontalLineTo(12f)
        close()
        moveTo(12f, 3f)
        verticalLineTo(12f)
    }

    val Lock = icon("OmarchyLock") {
        moveTo(6f, 10f)
        horizontalLineTo(18f)
        verticalLineTo(21f)
        horizontalLineTo(6f)
        close()
        moveTo(8f, 10f)
        verticalLineTo(7f)
        arcTo(4f, 4f, 0f, false, true, 16f, 7f)
        verticalLineTo(10f)
        moveTo(12f, 14f)
        verticalLineTo(17f)
    }

    val Shield = icon("OmarchyShield") {
        moveTo(12f, 3f)
        lineTo(20f, 6f)
        verticalLineTo(12f)
        curveTo(20f, 16.5f, 16.5f, 19.8f, 12f, 21f)
        curveTo(7.5f, 19.8f, 4f, 16.5f, 4f, 12f)
        verticalLineTo(6f)
        close()
        moveTo(9f, 12f)
        lineTo(11f, 14f)
        lineTo(15f, 10f)
    }

    val Sliders = icon("OmarchySliders") {
        moveTo(4f, 6f)
        horizontalLineTo(13f)
        moveTo(17f, 6f)
        horizontalLineTo(20f)
        moveTo(15f, 4f)
        verticalLineTo(8f)
        moveTo(4f, 12f)
        horizontalLineTo(7f)
        moveTo(11f, 12f)
        horizontalLineTo(20f)
        moveTo(9f, 10f)
        verticalLineTo(14f)
        moveTo(4f, 18f)
        horizontalLineTo(15f)
        moveTo(19f, 18f)
        horizontalLineTo(20f)
        moveTo(17f, 16f)
        verticalLineTo(20f)
    }

    val Signal = icon("OmarchySignal") {
        moveTo(3f, 8f)
        quadTo(12f, 1f, 21f, 8f)
        moveTo(6f, 12f)
        quadTo(12f, 7f, 18f, 12f)
        moveTo(9f, 16f)
        quadTo(12f, 13f, 15f, 16f)
        moveTo(12f, 20f)
        lineTo(12.01f, 20f)
    }

    val Monitor = icon("OmarchyMonitor") {
        moveTo(3f, 4f)
        horizontalLineTo(21f)
        verticalLineTo(17f)
        horizontalLineTo(3f)
        close()
        moveTo(8f, 21f)
        horizontalLineTo(16f)
        moveTo(12f, 17f)
        verticalLineTo(21f)
        moveTo(9f, 9f)
        lineTo(11f, 11f)
        lineTo(9f, 13f)
    }

    val ChevronDown = icon("OmarchyChevronDown") {
        moveTo(6f, 9f)
        lineTo(12f, 15f)
        lineTo(18f, 9f)
    }

    val Refresh = icon("OmarchyRefresh") {
        moveTo(20f, 11f)
        arcTo(8f, 8f, 0f, false, false, 5.6f, 7f)
        moveTo(4f, 13f)
        arcTo(8f, 8f, 0f, false, false, 18.4f, 17f)
        moveTo(20f, 4f)
        verticalLineTo(9f)
        horizontalLineTo(15f)
        moveTo(4f, 20f)
        verticalLineTo(15f)
        horizontalLineTo(9f)
    }

    val Play = svg("OmarchyPlay", "M7 4l13 8-13 8z")
    val Pause = svg("OmarchyPause", "M7 4h3v16H7z M14 4h3v16h-3z")
    val Stop = svg("OmarchyStop", "M6 6h12v12H6z")
    val SkipNext = svg("OmarchySkipNext", "M5 5l10 7-10 7z M18 5v14")
    val SkipPrevious = svg("OmarchySkipPrevious", "M19 5L9 12l10 7z M6 5v14")
    val Apps =
        svg(
            "OmarchyApps",
            "M5 5h2v2H5z M11 5h2v2h-2z M17 5h2v2h-2z M5 11h2v2H5z M11 11h2v2h-2z M17 11h2v2h-2z M5 17h2v2H5z M11 17h2v2h-2z M17 17h2v2h-2z",
        )
    val Terminal = svg("OmarchyTerminal", "M3 4h18v16H3z M7 9l3 3-3 3 M12 15h5")
    val File = svg("OmarchyFile", "M6 3h8l4 4v14H6z M14 3v4h4 M9 12h6 M9 16h6")
    val Star = svg("OmarchyStar", "M12 3l2.8 5.8 6.2.9-4.5 4.4 1 6.2-5.5-3-5.5 3 1-6.2L3 9.7l6.2-.9z")
    val ArrowUp = svg("OmarchyArrowUp", "M12 19V5 M5 12l7-7 7 7")
    val ArrowDown = svg("OmarchyArrowDown", "M12 5v14 M5 12l7 7 7-7")
    val ArrowRight = svg("OmarchyArrowRight", "M5 12h14 M12 5l7 7-7 7")
    val ChevronLeft = svg("OmarchyChevronLeft", "M15 5l-7 7 7 7")
    val ChevronUp = svg("OmarchyChevronUp", "M6 15l6-6 6 6")
    val Sun =
        svg(
            "OmarchySun",
            "M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8 M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4",
        )
    val Moon = svg("OmarchyMoon", "M20 14A8 8 0 1 1 10 4a6 6 0 0 0 10 10z")
    val Dim = svg("OmarchyDim", "M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8 M12 4v1 M12 19v1 M4 12h1 M19 12h1")
    val VolumeDown = svg("OmarchyVolumeDown", "M4 9h4l5-4v14l-5-4H4z M16.5 10.5a2 2 0 0 1 0 3")
    val WifiOff = svg("OmarchyWifiOff", "M3 8q9-7 18 0 M6 12q6-5 12 0 M9 16q3-3 6 0 M12 20h.01 M3 3l18 18")
    val Window = svg("OmarchyWindow", "M3 4h18v16H3z M3 8h18")
    val FullscreenExit = svg("OmarchyFullscreenExit", "M9 4v5H4 M15 4v5h5 M9 20v-5H4 M15 20v-5h5")
    val EyeOff = svg("OmarchyEyeOff", "M2 12s4-7 10-7c2 0 3.7.7 5.2 1.7 M22 12s-4 7-10 7c-2 0-3.7-.7-5.2-1.7 M3 3l18 18")
    val Globe = svg("OmarchyGlobe", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M3 12h18 M12 3c2.5 3 2.5 15 0 18 M12 3c-2.5 3-2.5 15 0 18")
    val Backspace = svg("OmarchyBackspace", "M9 5h11v14H9l-6-7z M12 9l6 6 M18 9l-6 6")
    val Drag = svg("OmarchyDrag", "M9 6h.01 M15 6h.01 M9 12h.01 M15 12h.01 M9 18h.01 M15 18h.01")
    val Performance = svg("OmarchyPerformance", "M3 3v18h18 M6 15l4-6 4 3 5-7")
    val Square = svg("OmarchySquare", "M5 5h14v14H5z")
    val PictureInPicture = svg("OmarchyPip", "M3 5h18v14H3z M12 12h7v5h-7z")
    val Bulb = svg("OmarchyBulb", "M9 18h6 M10 21h4 M12 3a6 6 0 0 0-3.5 10.9c.6.5 1 1.2 1 2.1h5c0-.9.4-1.6 1-2.1A6 6 0 0 0 12 3z")
    val Box = svg("OmarchyBox", "M3 7l9-4 9 4v10l-9 4-9-4z M3 7l9 4 9-4 M12 11v10")
    val Help = svg("OmarchyHelp", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18 M9.5 9a2.5 2.5 0 1 1 3.5 2.3c-.6.3-1 .9-1 1.7 M12 17h.01")
    val Fingerprint = svg("OmarchyFingerprint", "M12 11v4 M8 14c0-3 1.5-5 4-5s4 2 4 5 M5 12c0-4 3-7 7-7s7 3 7 7 M9.5 20c-.5-1.5-.5-3-.5-4")
    val Replay = svg("OmarchyReplay", "M4 12a8 8 0 1 0 2.3-5.7 M4 4v5h5")

    val Check = icon("OmarchyCheck") {
        moveTo(4f, 12f)
        lineTo(9f, 17f)
        lineTo(20f, 6f)
    }

    val Back = icon("OmarchyBack") {
        moveTo(19f, 12f)
        horizontalLineTo(5f)
        moveTo(12f, 5f)
        lineTo(5f, 12f)
        lineTo(12f, 19f)
    }

    val Link = icon("OmarchyLink") {
        moveTo(10f, 13f)
        lineTo(14f, 11f)
        moveTo(9f, 7f)
        horizontalLineTo(7f)
        curveTo(4.8f, 7f, 3f, 8.8f, 3f, 11f)
        curveTo(3f, 13.2f, 4.8f, 15f, 7f, 15f)
        horizontalLineTo(10f)
        moveTo(14f, 9f)
        horizontalLineTo(17f)
        curveTo(19.2f, 9f, 21f, 10.8f, 21f, 13f)
        curveTo(21f, 15.2f, 19.2f, 17f, 17f, 17f)
        horizontalLineTo(15f)
    }

    /** A viewfinder around a code: scan the pairing code on the other screen. */
    val Scan = icon("OmarchyScan") {
        moveTo(4f, 8f)
        verticalLineTo(5f)
        horizontalLineTo(8f)
        moveTo(16f, 5f)
        horizontalLineTo(20f)
        verticalLineTo(8f)
        moveTo(20f, 16f)
        verticalLineTo(19f)
        horizontalLineTo(16f)
        moveTo(8f, 19f)
        horizontalLineTo(4f)
        verticalLineTo(16f)
        moveTo(9f, 9f)
        horizontalLineTo(11f)
        verticalLineTo(11f)
        horizontalLineTo(9f)
        close()
        moveTo(13f, 9f)
        horizontalLineTo(15f)
        verticalLineTo(11f)
        horizontalLineTo(13f)
        close()
        moveTo(9f, 13f)
        horizontalLineTo(11f)
        verticalLineTo(15f)
        horizontalLineTo(9f)
        close()
        moveTo(13f, 13f)
        horizontalLineTo(15f)
        verticalLineTo(15f)
    }

    val Code = icon("OmarchyCode") {
        moveTo(5f, 5f)
        horizontalLineTo(19f)
        curveTo(20.1f, 5f, 21f, 5.9f, 21f, 7f)
        verticalLineTo(17f)
        curveTo(21f, 18.1f, 20.1f, 19f, 19f, 19f)
        horizontalLineTo(5f)
        curveTo(3.9f, 19f, 3f, 18.1f, 3f, 17f)
        verticalLineTo(7f)
        curveTo(3f, 5.9f, 3.9f, 5f, 5f, 5f)
        close()
        moveTo(7f, 10f)
        lineTo(7.01f, 10f)
        moveTo(12f, 10f)
        lineTo(12.01f, 10f)
        moveTo(17f, 10f)
        lineTo(17.01f, 10f)
        moveTo(7f, 14f)
        lineTo(7.01f, 14f)
        moveTo(12f, 14f)
        lineTo(12.01f, 14f)
        moveTo(17f, 14f)
        lineTo(17.01f, 14f)
    }

    val Nearby = icon("OmarchyNearby") {
        moveTo(12f, 12f)
        lineTo(12.01f, 12f)
        moveTo(12f, 8f)
        curveTo(14.21f, 8f, 16f, 9.79f, 16f, 12f)
        curveTo(16f, 14.21f, 14.21f, 16f, 12f, 16f)
        curveTo(9.79f, 16f, 8f, 14.21f, 8f, 12f)
        curveTo(8f, 9.79f, 9.79f, 8f, 12f, 8f)
        moveTo(12f, 2f)
        curveTo(17.52f, 2f, 22f, 6.48f, 22f, 12f)
        curveTo(22f, 17.52f, 17.52f, 22f, 12f, 22f)
        curveTo(6.48f, 22f, 2f, 17.52f, 2f, 12f)
        curveTo(2f, 6.48f, 6.48f, 2f, 12f, 2f)
        moveTo(12f, 12f)
        lineTo(19f, 5f)
    }

    val ScreenShare = icon("OmarchyScreenShare") {
        moveTo(3f, 5f)
        horizontalLineTo(21f)
        verticalLineTo(19f)
        horizontalLineTo(15f)
        moveTo(8f, 19f)
        horizontalLineTo(3f)
        verticalLineTo(5f)
        moveTo(12f, 11f)
        verticalLineTo(21f)
        moveTo(8f, 15f)
        lineTo(12f, 11f)
        lineTo(16f, 15f)
    }

    val Settings = icon("OmarchySettings") {
        moveTo(9f, 3f)
        horizontalLineTo(15f)
        lineTo(16f, 7f)
        lineTo(20f, 8f)
        lineTo(21f, 14f)
        lineTo(17f, 16f)
        lineTo(16f, 20f)
        horizontalLineTo(8f)
        lineTo(7f, 16f)
        lineTo(3f, 14f)
        lineTo(4f, 8f)
        lineTo(8f, 7f)
        close()
        moveTo(12f, 8f)
        curveTo(9.79f, 8f, 8f, 9.79f, 8f, 12f)
        curveTo(8f, 14.21f, 9.79f, 16f, 12f, 16f)
        curveTo(14.21f, 16f, 16f, 14.21f, 16f, 12f)
        curveTo(16f, 9.79f, 14.21f, 8f, 12f, 8f)
        close()
    }

    val AddressBook = icon("OmarchyAddressBook") {
        moveTo(4f, 3f)
        horizontalLineTo(17f)
        curveTo(18.1f, 3f, 19f, 3.9f, 19f, 5f)
        verticalLineTo(19f)
        curveTo(19f, 20.1f, 18.1f, 21f, 17f, 21f)
        horizontalLineTo(4f)
        close()
        moveTo(4f, 7f)
        horizontalLineTo(2f)
        moveTo(4f, 12f)
        horizontalLineTo(2f)
        moveTo(4f, 17f)
        horizontalLineTo(2f)
        moveTo(11f, 9f)
        lineTo(11.01f, 9f)
        moveTo(8.5f, 15f)
        curveTo(8.5f, 13.6f, 9.6f, 12.5f, 11f, 12.5f)
        curveTo(12.4f, 12.5f, 13.5f, 13.6f, 13.5f, 15f)
    }
}
