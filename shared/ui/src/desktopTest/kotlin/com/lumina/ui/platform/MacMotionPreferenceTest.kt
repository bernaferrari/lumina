package com.lumina.ui.platform

import org.junit.Assume.assumeTrue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals

class MacMotionPreferenceTest {
    @Test fun documentedAppKitPreferenceCanBeReadWithoutChangingSettings() {
        assumeTrue(System.getProperty("os.name").startsWith("Mac", ignoreCase = true))
        val observed = MacMotionPreference.readStrict()
        val process = ProcessBuilder("/usr/bin/defaults", "read", "com.apple.universalaccess", "reduceMotion")
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("System preference read timed out")
        }
        val stored = process.inputStream.bufferedReader().readText().trim()
        if (process.exitValue() == 0) {
            assertEquals(stored.lowercase() in setOf("1", "true", "yes"), observed)
        }
        assertEquals(observed, MacMotionPreference.read())
    }
}
