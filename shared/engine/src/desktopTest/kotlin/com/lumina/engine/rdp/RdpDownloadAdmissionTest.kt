package com.lumina.engine.rdp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class RdpDownloadAdmissionTest {
    @Test
    fun downloadNameUsesPortableLeafAfterProtocolPrefix() {
        assertEquals("report.pdf", rdpDownloadFileName("windows:docs/report.pdf"))
        assertEquals("notes.txt", rdpDownloadFileName("share:notes.txt"))
    }

    @Test
    fun downloadNameRejectsTraversalBlankDotControlAndColonNames() {
        listOf(
            "windows:..",
            "share:.",
            "windows:dir/",
            "share:bad\u0000.txt",
            "windows:a:b",
        ).forEach { path ->
            assertFailsWith<IllegalArgumentException>("Unsafe download path: $path") {
                rdpDownloadFileName(path)
            }
        }
    }
}
