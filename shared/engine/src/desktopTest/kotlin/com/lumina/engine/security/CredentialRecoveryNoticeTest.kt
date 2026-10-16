package com.lumina.engine.security

import java.nio.file.Files
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CredentialRecoveryNoticeTest {
    @Test
    fun recoveredKeyLeavesOneNoticeThatSurvivesRestartUntilAcknowledged() {
        val root = Files.createTempDirectory("lumina-notice-test").toFile()
        try {
            val file = root.resolve("credential-key.enc")
            file.writeBytes(byteArrayOf(1, 2, 3))
            val notice = CredentialRecoveryNotice.inDirectory(root)
            assertFalse(notice.pending.value)

            WrappedDeviceKeyStore(
                file,
                unwrap = { throw UnreadableDeviceKey(AEADBadTagException()) },
                wrap = { it },
                onRecovery = { notice.record() },
            ).loadOrCreate()
            assertTrue(notice.pending.value)

            // A new process reads the marker: the explanation is still owed.
            val afterRestart = CredentialRecoveryNotice.inDirectory(root)
            assertTrue(afterRestart.pending.value)

            afterRestart.acknowledge()
            assertFalse(afterRestart.pending.value)
            assertFalse(CredentialRecoveryNotice.inDirectory(root).pending.value)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readableKeyNeverRaisesTheNotice() {
        val root = Files.createTempDirectory("lumina-notice-test").toFile()
        try {
            val file = root.resolve("credential-key.enc")
            val key = ByteArray(32) { it.toByte() }
            file.writeBytes(key)
            val notice = CredentialRecoveryNotice.inDirectory(root)
            WrappedDeviceKeyStore(file, unwrap = { it }, wrap = { it }, onRecovery = { notice.record() }).loadOrCreate()
            assertFalse(notice.pending.value)
            assertEquals(listOf("credential-key.enc"), root.list()!!.toList())
        } finally {
            root.deleteRecursively()
        }
    }
}
