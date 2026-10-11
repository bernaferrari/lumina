package com.lumina.engine.rust

import com.lumina.engine.protocol.InputEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

class InputWireFixtureTest {
    @Test
    fun kotlinProducerMatchesTheFixturesConsumedByTheRustInputOwner() {
        val resource = checkNotNull(javaClass.getResourceAsStream("/input-events.json"))
        val fixtures = resource.bufferedReader().use { Json.parseToJsonElement(it.readText()).jsonArray }
        val serializer = RustBridgeSerializer()
        for (fixture in fixtures) {
            val wire = fixture.jsonObject.getValue("wire").jsonObject
            fun integer(key: String) = wire.getValue(key).jsonPrimitive.int
            fun text(key: String) = wire.getValue(key).jsonPrimitive.content
            val pressed = wire["pressed"]?.jsonPrimitive?.boolean ?: false
            val event = when (text("type")) {
                "mouse_move" -> InputEvent.MouseMove(integer("x"), integer("y"), integer("ref_width"), integer("ref_height"))
                "mouse_button" -> InputEvent.MouseButton(integer("button"), pressed)
                "mouse_scroll" -> InputEvent.MouseScroll(integer("dx"), integer("dy"))
                "key" -> InputEvent.Key(integer("code"), pressed, integer("mods"))
                "text" -> InputEvent.Text(text("text"))
                "paste_text" -> InputEvent.PasteText(text("text"))
                else -> error("Uncovered fixture: $fixture")
            }
            assertEquals(wire, Json.parseToJsonElement(serializer.input(event)))
        }
    }
}
