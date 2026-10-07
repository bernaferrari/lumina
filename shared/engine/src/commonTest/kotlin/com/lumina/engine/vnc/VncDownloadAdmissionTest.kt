package com.lumina.engine.vnc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VncDownloadAdmissionTest {
    @Test
    fun actualDownloadNamePolicyUsesOnlyTheLastPortableLeaf() {
        assertEquals("report.txt", vncDownloadFileName("/home/ber/report.txt"))
        assertEquals("outside.txt", vncDownloadFileName("/home/ber/..\\outside.txt"))
        assertEquals("report.txt", vncDownloadFileName("C:\\Users\\ber\\report.txt"))
        assertEquals("report.txt", vncDownloadFileName("/home/ber/..\\folder\\report.txt"))
    }

    @Test
    fun actualDownloadNamePolicyRejectsDirectoryAndEmptyNames() {
        listOf("", "/", "/home/ber/", "/home/ber/.", "/home/ber/..", "C:\\Users\\ber\\", "..\\..").forEach { path ->
            assertFailsWith<IllegalArgumentException>("Unsafe download path: $path") {
                vncDownloadFileName(path)
            }
        }
    }
}
