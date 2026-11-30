package com.lumina.engine.vnc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VncDownloadAdmissionDesktopTest {
    @Test
    fun downloadNameUsesOnlyThePortableLeaf() {
        assertEquals("report.txt", vncDownloadFileName("/home/user/report.txt"))
        assertEquals("report.txt", vncDownloadFileName("C:\\Users\\user\\report.txt"))
    }

    @Test
    fun downloadNameRejectsDirectoryAndTraversalLeaves() {
        listOf("", "/", "/home/user/", "/home/user/.", "/home/user/..").forEach { path ->
            assertFailsWith<IllegalArgumentException>("Unsafe download path: $path") {
                vncDownloadFileName(path)
            }
        }
    }
}
