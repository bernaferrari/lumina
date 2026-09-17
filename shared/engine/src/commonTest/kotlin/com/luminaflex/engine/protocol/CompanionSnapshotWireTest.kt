package com.luminaflex.engine.protocol

import kotlinx.serialization.json.Json
import kotlin.test.*

class CompanionSnapshotWireTest {
    @Test fun readsHostSnakeCasePreviewAndAddress() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>("""{"schema":1,"supported":true,"video_enabled":false,"focused_preview":{"status":"ready","window_address":"0xabc","asset":{"kind":"visible_window_crop","mime_type":"image/png","data_base64":"AAAA","width":512,"height":288}}}""")
        assertEquals("ready", snapshot.focusedPreview?.status)
        assertEquals("0xabc", snapshot.focusedPreview?.windowAddress)
        assertEquals(512, snapshot.focusedPreview?.asset?.width)
    }

    @Test fun olderHostWithoutAssetsStillDecodes() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>("""{"schema":1,"supported":true,"video_enabled":false}""")
        assertNull(snapshot.focusedPreview)
    }
}
