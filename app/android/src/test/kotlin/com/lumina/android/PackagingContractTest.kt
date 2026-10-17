package com.lumina.android

import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards packaging decisions that compile fine when broken but fail on devices:
 * backup of device-bound credentials and the R8 rules that keep the native boundary intact.
 */
class PackagingContractTest {
    private val module = File(System.getProperty("user.dir"))
    private val android = "http://schemas.android.com/apk/res/android"

    private fun xml(path: String): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(module.resolve(path)).documentElement
    }

    private fun Element.children(name: String): List<Element> {
        val nodes = getElementsByTagName(name)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    @Test
    fun applicationDoesNotBackUpKeystoreBoundCredentials() {
        val application = xml("src/main/AndroidManifest.xml").children("application").single()
        assertEquals("false", application.getAttributeNS(android, "allowBackup"))
        assertEquals("@xml/lumina_data_extraction_rules", application.getAttributeNS(android, "dataExtractionRules"))
        assertEquals("@xml/lumina_backup_rules", application.getAttributeNS(android, "fullBackupContent"))
    }

    @Test
    fun cloudBackupAndDeviceTransferExcludeEveryDomain() {
        val domains = setOf("root", "file", "database", "sharedpref", "external")
        val rules = xml("src/main/res/xml/lumina_data_extraction_rules.xml")
        for (section in listOf("cloud-backup", "device-transfer")) {
            val excluded =
                rules
                    .children(section)
                    .single()
                    .children("exclude")
                    .filter { it.getAttribute("path") == "." }
                    .map { it.getAttribute("domain") }
                    .toSet()
            assertEquals(domains, excluded, "$section must exclude the credential key and every store")
            assertTrue(rules.children(section).single().children("include").isEmpty())
        }
        val legacy = xml("src/main/res/xml/lumina_backup_rules.xml")
        assertEquals(domains, legacy.children("exclude").map { it.getAttribute("domain") }.toSet())
        assertTrue(legacy.children("include").isEmpty())
    }

    @Test
    fun releaseShrinkingKeepsTheUniffiAndJnaBoundary() {
        val rules =
            module
                .resolve("proguard-rules.pro")
                .readLines()
                .map { it.trim() }
                .filterNot { it.startsWith("#") }
        for (required in listOf(
            "-keep class uniffi.lumina_ffi.** { *; }",
            "-keep class com.sun.jna.** { *; }",
            "-keep class * extends com.sun.jna.Structure { *; }",
            "-keep class * implements com.sun.jna.Callback { *; }",
        )) {
            assertTrue(required in rules, "missing R8 rule: $required")
        }
    }
}
