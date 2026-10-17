package com.lumina.engine.access

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.lumina_ffi.ComputerAccessRequest
import uniffi.lumina_ffi.LuminaFfiException

private fun LuminaFfiException.say(): String = when (this) {
    is LuminaFfiException.Timeout -> v1
    is LuminaFfiException.InvalidInput -> v1
    else -> "Couldn't reach that computer. Check that it's on and sharing."
}

actual suspend fun askComputerAccess(address: String, deviceName: String): PendingComputerAccess = withContext(Dispatchers.IO) {
    val request = try {
        ComputerAccessRequest.ask(address, deviceName)
    } catch (error: LuminaFfiException) {
        throw IllegalStateException(error.say(), error)
    }
    object : PendingComputerAccess {
        override val securityCode: String? = request.securityCode().ifEmpty { null }

        override suspend fun answer(): AccessAnswer = withContext(Dispatchers.IO) {
            try {
                request.wait().let {
                    AccessAnswer(
                        it.granted,
                        it.message,
                        it.hostName,
                        it.address,
                        it.fingerprintHex,
                        it.credential,
                        it.deviceId,
                        it.scopes,
                    )
                }
            } catch (error: LuminaFfiException) {
                throw IllegalStateException(error.say(), error)
            } finally {
                request.close()
            }
        }

        override fun cancel() = request.cancel()
    }
}
