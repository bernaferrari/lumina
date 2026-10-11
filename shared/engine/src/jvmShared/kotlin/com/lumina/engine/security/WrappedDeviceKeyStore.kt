package com.lumina.engine.security

import java.io.File
import java.io.FileOutputStream
import java.security.SecureRandom

internal class UnreadableDeviceKey(cause: Exception) : Exception(cause)

/** Only permanent authentication/key failures permit replacement; I/O failures propagate. */
internal class WrappedDeviceKeyStore(
    private val file: File,
    private val unwrap: (ByteArray) -> ByteArray,
    private val wrap: (ByteArray) -> ByteArray,
    private val onRecovery: (Exception) -> Unit,
) {
    fun loadOrCreate(): ByteArray {
        if (file.isFile) {
            try {
                return unwrap(file.readBytes()).also {
                    if (it.size != 32) throw UnreadableDeviceKey(IllegalArgumentException("Invalid key size"))
                }
            } catch (failure: UnreadableDeviceKey) {
                val retained = File(file.parentFile, "${file.name}.unreadable-${System.nanoTime()}")
                check(file.renameTo(retained)) { "Unable to preserve the unreadable credential key" }
                onRecovery(failure.cause as Exception)
            }
        }
        val fresh = ByteArray(32).also(SecureRandom()::nextBytes)
        val sealed = wrap(fresh)
        val temporary = File(file.parentFile, "${file.name}.tmp")
        FileOutputStream(temporary).use { output ->
            output.write(sealed)
            output.fd.sync()
        }
        check(temporary.renameTo(file)) { "Unable to persist the wrapped credential key" }
        return fresh
    }
}
