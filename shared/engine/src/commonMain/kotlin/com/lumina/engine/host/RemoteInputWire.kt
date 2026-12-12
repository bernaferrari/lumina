package com.lumina.engine.host

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Input the Android host can inject, parsed from the client input wire
 * (`MSG_INPUT` JSON). The wire shape is owned by Rust
 * (`lumina_core::input_wire`) and pinned by `shared/test-vectors/input-wire.json`;
 * this parser is tested against the same vectors.
 */
sealed interface RemoteInputCommand {
    /** Position in the capture frame's pixel space. */
    data class PointerMove(val x: Int, val y: Int) : RemoteInputCommand

    data class PointerButton(val button: Int, val pressed: Boolean) : RemoteInputCommand

    data class Scroll(val dy: Int) : RemoteInputCommand

    data class Key(val code: Int, val pressed: Boolean) : RemoteInputCommand

    /** Normalized (0..1) touch position; [action] is the `TouchAction` name. */
    data class Touch(val x: Float, val y: Float, val action: String?) : RemoteInputCommand
}

/** Parse one wire event, or null for malformed JSON and kinds the Android host does not inject. */
fun parseRemoteInput(json: String): RemoteInputCommand? {
    val root = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return null
    return parseRemoteInput(root)
}

internal fun parseRemoteInput(root: JsonObject): RemoteInputCommand? {
    fun value(key: String) = root[key] as? JsonPrimitive
    fun int(key: String) = value(key)?.intOrNull
    fun bool(key: String) = value(key)?.booleanOrNull
    fun float(key: String) = value(key)?.content?.toFloatOrNull()?.takeIf(Float::isFinite)
    return when (value("type")?.content) {
        "mouse_move" -> RemoteInputCommand.PointerMove(int("x") ?: return null, int("y") ?: return null)
        "mouse_button" -> RemoteInputCommand.PointerButton(int("button") ?: 0, bool("pressed") ?: return null)
        "mouse_scroll" -> RemoteInputCommand.Scroll(int("dy") ?: return null)
        "key" -> RemoteInputCommand.Key(int("code") ?: return null, bool("pressed") ?: return null)
        "touch" -> RemoteInputCommand.Touch(float("x") ?: return null, float("y") ?: return null, value("action")?.content)
        else -> null
    }
}

internal enum class AndroidNavigation { BACK, HOME, RECENTS }

// MSG_INPUT carries Windows virtual keys. Android's KEYCODE_APP_SWITCH (187)
// is VK_OEM_PLUS on the wire, so platform key constants must never be used here.
internal fun RemoteInputCommand.Key.androidNavigation(): AndroidNavigation? = when {
    !pressed -> null
    code == 0x1B -> AndroidNavigation.BACK // Escape
    code == 0x24 -> AndroidNavigation.HOME // Home
    code == 0x5D -> AndroidNavigation.RECENTS // Context menu
    else -> null
}
