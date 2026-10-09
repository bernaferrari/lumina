package com.lumina.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.ui.qr.QrEcLevel
import com.lumina.ui.qr.encodeQr

/**
 * A dependency-free QR code rendered to a Compose [Canvas].
 *
 * Encodes [content] (UTF-8) with a pure-Kotlin encoder (see `QrEncoder`) and
 * draws the module matrix as crisp squares. Used for invitation links and the
 * wormhole share URL so another Lumina install (or a phone camera) can scan the
 * connection details instead of typing them.
 *
 * Falls back to a placeholder block when the content is too large to encode at
 * the chosen level (versions are capped at 10 — plenty for any URL we emit).
 *
 * @param content  String to encode (invitation URL, share link, …).
 * @param modifier Layout modifier; the QR fills the resulting box.
 * @param size     Edge length of the rendered code (excludes the quiet zone).
 * @param ec       Error-correction level (default M — robust to partial damage).
 * @param dark     Colour of the modules: the theme's text colour, like everything else.
 * @param light    Colour behind them; transparent, so the code sits on the surface it's
 *                 drawn on. The quiet zone keeps that surface clear around it.
 * @param quiet    Quiet-zone width in modules (spec recommends ≥ 4).
 */
@Composable
fun LuminaQrCode(
    content: String,
    modifier: Modifier = Modifier,
    size: Dp = 192.dp,
    ec: QrEcLevel = QrEcLevel.M,
    dark: Color = MaterialTheme.colorScheme.onSurface,
    light: Color = Color.Transparent,
    quiet: Int = 4,
) {
    val qr = remember(content, ec) { encodeQr(content, ec) }
    Canvas(
        modifier =
        modifier
            .size(size)
            .background(light),
    ) {
        if (qr == null) return@Canvas
        val totalModules = qr.size + quiet * 2
        // Whole pixels per module: fractional ones leave anti-aliased seams between
        // neighbouring squares, which look like a grid and can confuse scanners.
        val modulePx = kotlin.math.floor(this.size.width / totalModules).coerceAtLeast(1f)
        val offset = kotlin.math.floor((this.size.width - modulePx * qr.size) / 2f)
        // One paint pass for the dark modules; the background covers the light ones.
        val moduleSize = Size(modulePx, modulePx)
        for (row in 0 until qr.size) {
            for (col in 0 until qr.size) {
                if (!qr.dark(row, col)) continue
                drawRect(
                    color = dark,
                    topLeft = Offset(offset + col * modulePx, offset + row * modulePx),
                    size = moduleSize,
                )
            }
        }
    }
}
