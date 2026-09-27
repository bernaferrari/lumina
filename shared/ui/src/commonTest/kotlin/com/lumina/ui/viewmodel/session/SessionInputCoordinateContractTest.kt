package com.lumina.ui.viewmodel.session

import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.rust.RustBridgeSerializer
import com.lumina.engine.sunshine.SunshineInputEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * GOLDEN-VECTOR cross-boundary contract for absolute pointer coordinates.
 *
 * The mapper resolves a touch into its live reference frame, the serializer
 * puts that frame ON THE WIRE (`ref_width`/`ref_height`), and the host maps
 * FROM the carried reference into the selected display. The fixture payloads
 * below are byte-frozen: the Rust twin of this table
 * (rust/lumina-host-agent/src/input_injection.rs,
 * `carried_reference_golden_vectors_*`) decodes the SAME JSON strings and
 * asserts the SAME final display-space coordinates, so the two sides of the
 * wire cannot drift apart silently. (The dispatcher-level proof that the
 * LIVE resolved reference rides every engine-routed move is pinned in
 * SessionLiteralInputDispatcherTest.)
 *
 * Expected display coordinates (host stream config 1920×1080 in every row;
 * legacy rows read the position in that stream space, carried rows read it
 * in their reference frame and map proportionally onto the display):
 *
 *   payload                                   display        → final input point
 *   ────────────────────────────────────────────────────────
 *   x=960,  y=540,  ref 1920×1080  → 3840×2160  → (1920, 1080)   center
 *   x=480,  y=270,  ref 1920×1080  → 3840×2160  → (960, 540)     quarter
 *   x=1919, y=1079, ref 1920×1080  → 3840×2160  → (3838, 2158)   far edge
 *   x=960,  y=540,  ref 1920×1080  → 1280×720   → (640, 360)     center
 *   x=480,  y=270,  ref 1920×1080  → 1280×720   → (320, 180)     quarter
 *   x=1919, y=1079, ref 1920×1080  → 1280×720   → (1279, 719)    far edge
 *   x=1280, y=720,  ref 2560×1440  → 2560×1440  → (1280, 720)    identity center
 *   x=640,  y=360,  ref 2560×1440  → 2560×1440  → (640, 360)     identity quarter
 *   x=2559, y=1439, ref 2560×1440  → 2560×1440  → (2559, 1439)   identity edge
 *   x=1920, y=540,  ref 3840×2160  → 3840×2160  → (1920, 540)    reviewer repro:
 *                                                                 legacy reads 1920 in the
 *                                                                 1920-wide stream → clamps
 *                                                                 to the far-right edge
 *   x=2880, y=540,  ref 3840×2160  → 3840×2160  → (2880, 540)    reviewer repro: legacy
 *                                                                 drops it — 2880 is outside
 *                                                                 the 1920-wide content rect
 *   x=960,  y=540,  legacy          → 3840×2160  → (1920, 1080)   fallback = stream space
 *   x=1919, y=1079, legacy          → 3840×2160  → (3838, 2158)   fallback = stream space
 *   x=2880, y=540,  legacy          → 3840×2160  → ignored        outside stream content
 */
class SessionInputCoordinateContractTest {
    private val serializer = RustBridgeSerializer()

    /** The wire payload one mapper-emitted absolute move serializes to. */
    private fun wire(event: InputEvent.MouseMove): String = serializer.input(event)

    @Test fun mapperOutputSerializesByteEqualToTheGoldenVectors() {
        // ── 1920×1080 reference frame ────────────────────────────────────────
        val fullHd = SessionLiteralInputMapper(referenceWidth = 1920, referenceHeight = 1080)
        assertEquals(
            """{"type":"mouse_move","x":960,"y":540,"ref_width":1920,"ref_height":1080}""",
            wire(fullHd.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)) as InputEvent.MouseMove),
            "center touch in a 1920×1080 reference",
        )
        assertEquals(
            """{"type":"mouse_move","x":480,"y":270,"ref_width":1920,"ref_height":1080}""",
            wire(fullHd.apply(SunshineInputEvent.MoveAbsolute(0.25f, 0.25f)) as InputEvent.MouseMove),
            "quarter touch in a 1920×1080 reference",
        )
        assertEquals(
            """{"type":"mouse_move","x":1919,"y":1079,"ref_width":1920,"ref_height":1080}""",
            wire(fullHd.apply(SunshineInputEvent.MoveAbsolute(1f, 1f)) as InputEvent.MouseMove),
            "far-edge touch in a 1920×1080 reference clamps to ref-1",
        )

        // ── 2560×1440 reference frame (identity target display) ──────────────
        val qhd = SessionLiteralInputMapper(referenceWidth = 2560, referenceHeight = 1440)
        assertEquals(
            """{"type":"mouse_move","x":1280,"y":720,"ref_width":2560,"ref_height":1440}""",
            wire(qhd.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.5f)) as InputEvent.MouseMove),
            "center touch in a 2560×1440 reference",
        )
        assertEquals(
            """{"type":"mouse_move","x":640,"y":360,"ref_width":2560,"ref_height":1440}""",
            wire(qhd.apply(SunshineInputEvent.MoveAbsolute(0.25f, 0.25f)) as InputEvent.MouseMove),
            "quarter touch in a 2560×1440 reference",
        )
        assertEquals(
            """{"type":"mouse_move","x":2559,"y":1439,"ref_width":2560,"ref_height":1440}""",
            wire(qhd.apply(SunshineInputEvent.MoveAbsolute(1f, 1f)) as InputEvent.MouseMove),
            "far-edge touch in a 2560×1440 reference",
        )

        // ── 3840×2160 reference frame (the reviewer's misalignment repro) ────
        val uhd = SessionLiteralInputMapper(referenceWidth = 3840, referenceHeight = 2160)
        assertEquals(
            """{"type":"mouse_move","x":1920,"y":540,"ref_width":3840,"ref_height":2160}""",
            wire(uhd.apply(SunshineInputEvent.MoveAbsolute(0.5f, 0.25f)) as InputEvent.MouseMove),
            "center-x touch against a display-sized 3840×2160 reference",
        )
        assertEquals(
            """{"type":"mouse_move","x":2880,"y":540,"ref_width":3840,"ref_height":2160}""",
            wire(uhd.apply(SunshineInputEvent.MoveAbsolute(0.75f, 0.25f)) as InputEvent.MouseMove),
            "three-quarter touch against a display-sized 3840×2160 reference",
        )
    }

    @Test fun relativeMovesCarryTheLiveReferenceToo() {
        val mapper = SessionLiteralInputMapper(referenceWidth = 3840, referenceHeight = 2160)
        val move = mapper.apply(SunshineInputEvent.MoveRelative(0f, 0f)) as InputEvent.MouseMove
        assertEquals(
            """{"type":"mouse_move","x":1920,"y":1080,"ref_width":3840,"ref_height":2160}""",
            wire(move),
            "a trackpad-relative move still lands as absolute-with-reference on this wire",
        )
    }

    @Test fun legacyMovesSerializeWithoutReferenceFields() {
        val legacyCenter = wire(InputEvent.MouseMove(960, 540))
        assertEquals("""{"type":"mouse_move","x":960,"y":540}""", legacyCenter)
        assertEquals(
            """{"type":"mouse_move","x":1919,"y":1079}""",
            wire(InputEvent.MouseMove(1919, 1079)),
        )
        assertEquals(
            """{"type":"mouse_move","x":2880,"y":540}""",
            wire(InputEvent.MouseMove(2880, 540)),
        )
        assertFalse(legacyCenter.contains("ref_width"), "legacy payloads must not carry reference fields")
    }
}
