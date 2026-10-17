package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.engine.host.RemoteInputCommand
import com.lumina.engine.host.parseRemoteInput
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.TouchAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Golden vectors shared with Rust (`shared/test-vectors`). Rust parses every
 * `wire` strictly (unknown fields denied); here Kotlin must produce exactly the
 * same bytes, so a rename on either side fails one of the two suites.
 */
class RustWireGoldenTest {
    private val strict = Json { ignoreUnknownKeys = false }
    private val serializer = RustBridgeSerializer()

    private fun cases(resource: String) = checkNotNull(javaClass.getResourceAsStream(resource)) { "missing $resource" }
        .bufferedReader()
        .use { Json.parseToJsonElement(it.readText()) }
        .jsonObject
        .getValue("cases")
        .jsonArray
        .map { it.jsonObject }

    private fun JsonElement.canonical() = Json.encodeToString(JsonElement.serializer(), this)

    private fun JsonObject.toInputEvent(): InputEvent {
        fun int(key: String) = getValue(key).jsonPrimitive.int
        fun optionalInt(key: String) = get(key)?.jsonPrimitive?.int
        fun float(key: String) = getValue(key).jsonPrimitive.float
        fun bool(key: String) = getValue(key).jsonPrimitive.boolean
        fun text(key: String) = getValue(key).jsonPrimitive.content
        return when (text("kind")) {
            "MouseMove" -> InputEvent.MouseMove(int("x"), int("y"), optionalInt("refWidth"), optionalInt("refHeight"))
            "MouseButton" -> InputEvent.MouseButton(int("button"), bool("pressed"))
            "MouseScroll" -> InputEvent.MouseScroll(int("deltaX"), int("deltaY"))
            "Key" -> InputEvent.Key(int("keyCode"), bool("pressed"), int("modifiers"))
            "Text" -> InputEvent.Text(text("text"))
            "PasteText" -> InputEvent.PasteText(text("text"))
            "Touch" -> InputEvent.Touch(int("pointerId"), float("x"), float("y"), TouchAction.valueOf(text("action")))
            "Stylus" -> InputEvent.Stylus(
                float("x"),
                float("y"),
                float("pressure"),
                float("tiltX"),
                float("tiltY"),
                TouchAction.valueOf(text("action")),
            )
            else -> error("Uncovered input kind: $this")
        }
    }

    @Test
    fun kotlinInputProducerMatchesTheRustOwnedWireExactly() {
        val cases = cases("/input-wire.json")
        val kinds = cases.map { it.getValue("event").jsonObject.getValue("kind").jsonPrimitive.content }.toSet()
        assertEquals(
            setOf("MouseMove", "MouseButton", "MouseScroll", "Key", "Text", "PasteText", "Touch", "Stylus"),
            kinds,
            "every InputEvent kind needs a golden case",
        )
        for (case in cases) {
            val produced = serializer.input(case.getValue("event").jsonObject.toInputEvent())
            assertEquals(case.getValue("wire").canonical(), produced, case.getValue("name").toString())
        }
    }

    @Test
    fun androidHostParserReadsTheGoldenWire() {
        val expected = mapOf(
            "move_with_reference_frame" to RemoteInputCommand.PointerMove(960, 540),
            "legacy_move_without_reference_frame" to RemoteInputCommand.PointerMove(12, 34),
            "button" to RemoteInputCommand.PointerButton(2, true),
            "scroll" to RemoteInputCommand.Scroll(2),
            "key" to RemoteInputCommand.Key(65, false),
            "touch" to RemoteInputCommand.Touch(0.25f, 0.75f, "DOWN"),
        )
        for (case in cases("/input-wire.json")) {
            val name = case.getValue("name").jsonPrimitive.content
            val parsed = parseRemoteInput(case.getValue("wire").canonical())
            if (name in expected) {
                assertEquals(expected[name], parsed, name)
            } else {
                // Text, paste and stylus are not injected by the Android host.
                assertNull(parsed, name)
            }
        }
    }

    @Test
    fun kotlinCapabilitiesMatchTheRustCapabilitySetExactly() {
        for (case in cases("/capabilities.json")) {
            val capability = strict.decodeFromJsonElement(Capability.serializer(), case.getValue("capability"))
            val produced = serializer.capabilities(
                capability,
                case["host_addr"]?.jsonPrimitive?.content,
                case["cert_path"]?.jsonPrimitive?.content,
            )
            assertEquals(case.getValue("wire").canonical(), produced, case.getValue("name").toString())
        }
    }
}
