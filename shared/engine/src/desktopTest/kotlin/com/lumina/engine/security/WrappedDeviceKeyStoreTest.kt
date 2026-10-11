package com.lumina.engine.security

import java.io.IOException
import java.nio.file.Files
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class WrappedDeviceKeyStoreTest {
    @Test
    fun restoredBlobWithoutKeystoreKeyRecoversOnceAndRetainsEvidence() {
        val root = Files.createTempDirectory("lumina-key-test").toFile()
        try {
            val file = root.resolve("credential-key.enc")
            val old = byteArrayOf(1, 2, 3)
            file.writeBytes(old)
            var recoveries = 0
            val store = WrappedDeviceKeyStore(file, unwrap = {
                if (it.contentEquals(old)) throw UnreadableDeviceKey(AEADBadTagException())
                it
            }, wrap = { it }, onRecovery = { recoveries++ })
            val fresh = store.loadOrCreate()
            assertEquals(32, fresh.size)
            assertContentEquals(fresh, store.loadOrCreate())
            assertEquals(1, recoveries)
            assertContentEquals(old, root.listFiles()!!.single { it.name.contains("unreadable") }.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun transientProviderFailureDoesNotReplacePairingKey() {
        val root = Files.createTempDirectory("lumina-key-test").toFile()
        try {
            val file = root.resolve("credential-key.enc")
            val retained = byteArrayOf(9, 8, 7)
            file.writeBytes(retained)
            val store = WrappedDeviceKeyStore(
                file,
                unwrap = { throw IOException("Provider unavailable") },
                wrap = { error("Replacement must not run") },
                onRecovery = { error("Recovery must not run") },
            )
            assertFailsWith<IOException> { store.loadOrCreate() }
            assertContentEquals(retained, file.readBytes())
            assertEquals(1, root.listFiles()!!.size)
        } finally {
            root.deleteRecursively()
        }
    }
}
