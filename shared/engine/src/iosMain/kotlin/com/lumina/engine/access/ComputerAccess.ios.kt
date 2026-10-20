@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.engine.access

import com.lumina.engine.rust.IosFfiInterop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import lumina_ffi.LuminaComputerAccess

actual suspend fun askComputerAccess(address: String, deviceName: String): PendingComputerAccess {
    var acquired: PendingComputerAccess? = null
    try {
        return withContext(Dispatchers.IO) {
            val request = try {
                IosFfiInterop.runResult("askComputerAccess") { error ->
                    LuminaComputerAccess.askWithAddress(address, deviceName, error)
                }
            } catch (error: Exception) {
                throw IllegalStateException(error.message ?: "Couldn't reach that computer.", error)
            }
            object : PendingComputerAccess {
                private val withdrawal = ComputerAccessWithdrawal({ request.cancel() })
                override val securityCode: String? = request.securityCode.ifEmpty { null }

                override suspend fun answer(): AccessAnswer = withContext(Dispatchers.IO) {
                    val fields = try {
                        IosFfiInterop.runResult("computerAccessAnswer") { error -> request.waitAndReturnError(error) }
                    } catch (error: Exception) {
                        throw IllegalStateException(error.message ?: "No answer from that computer.", error)
                    }
                    fun text(key: String) = (fields[key] as? String).orEmpty()
                    AccessAnswer(
                        granted = fields["granted"] as? Boolean ?: false,
                        message = text("message").ifEmpty { null },
                        hostName = text("hostName"),
                        address = text("address"),
                        fingerprintHex = text("fingerprintHex"),
                        credential = text("credential").ifEmpty { null },
                        deviceId = text("deviceId").ifEmpty { null },
                        scopes = (fields["scopes"] as? List<*>).orEmpty().filterIsInstance<String>(),
                    )
                }

                override fun cancel() = withdrawal.cancel()
            }.also { acquired = it }
        }
    } catch (error: Throwable) {
        // A cancelled dispatcher return must withdraw the native prompt even
        // when the controller never received the pending request.
        runCatching { acquired?.cancel() }
        throw error
    }
}
