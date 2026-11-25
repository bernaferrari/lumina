package com.lumina.engine.protocol

import com.lumina.engine.rust.RustRemoteCursor
import kotlinx.serialization.json.Json

private val cursorJson = Json { ignoreUnknownKeys = true }

/** The image is shared across position-only updates. Pixels use straight-alpha RGBA. */
class RemoteCursorShape(val width: Int, val height: Int, val hotspotX: Int, val hotspotY: Int, val rgba: ByteArray)

data class RemoteCursor(val displayIndex: Int, val visible: Boolean, val x: Float, val y: Float, val shape: RemoteCursorShape)

internal fun mergeRemoteCursor(previous: RemoteCursor?, update: RustRemoteCursor): RemoteCursor? {
    if (update.reset) return null
    if (!update.x.isFinite() || !update.y.isFinite() || update.x !in -1f..2f || update.y !in -1f..2f) return null
    val shape = if (update.rgba.isNotEmpty()) {
        if (update.width !in 1..256 ||
            update.height !in 1..256 ||
            update.hotspotX !in 0 until update.width ||
            update.hotspotY !in 0 until update.height ||
            update.rgba.size != update.width * update.height * 4
        ) {
            return null
        }
        RemoteCursorShape(update.width, update.height, update.hotspotX, update.hotspotY, update.rgba)
    } else {
        previous?.takeIf { it.displayIndex == update.displayIndex }?.shape ?: return null
    }
    return RemoteCursor(update.displayIndex, update.visible, update.x, update.y, shape)
}

/** A declaration from this authenticated connection, independent of cursor pixels. */
enum class CursorPresentation { Unspecified, Embedded, Metadata }

/** The bounded JSON request used by native connect; old hosts omit the declaration. */
internal suspend fun queryCursorPresentation(request: suspend (String) -> String): CursorPresentation {
    val response = cursorJson
        .decodeFromString<CompanionWireResponse>(request("""{"type":"snapshot","target":"cursor_presentation"}"""))
    if (response.error != null) return CursorPresentation.Unspecified
    return when (response.snapshot?.cursorPresentation) {
        "embedded" -> CursorPresentation.Embedded
        "metadata" -> CursorPresentation.Metadata
        else -> CursorPresentation.Unspecified
    }
}
