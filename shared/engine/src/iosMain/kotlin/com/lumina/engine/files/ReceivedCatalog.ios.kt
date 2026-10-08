@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.files

import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.platform.resolveReceivedCatalogRoot
import com.lumina.engine.runtime.GeneratedRuntimeIdentity
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.rust.IosFfiInterop
import com.lumina.engine.security.DeviceKey
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaLocalReceivedCatalog
import lumina_ffi.LuminaReceivedCatalogDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.Foundation.NSNumber
import platform.Foundation.NSObject

internal actual fun openPlatformReceivedCatalog(): ReceivedCatalogSource = RuntimeIdentityGate.initialize(
    provider = GeneratedRuntimeIdentity.provider,
    nativeIdentity = { LuminaLocalReceivedCatalog.runtimeIdentity() },
    initializeNative = {
        val key = DeviceKey.get()
        try {
            val native = IosFfiInterop.runResult("restoreReceivedFiles") { error ->
                LuminaLocalReceivedCatalog.openWithCatalogRoot(
                    resolveReceivedCatalogRoot(),
                    resolveIncomingDirectory(),
                    key.toData(),
                    error,
                )
            }
            object : ReceivedCatalogSource {
                override fun setCallback(callback: (ReceivedCatalogSnapshot) -> Unit) =
                    IosFfiInterop.runBool("observeReceivedFiles") { error ->
                        native.setDelegateWithDelegate(
                            object : NSObject(), LuminaReceivedCatalogDelegateProtocol {
                                override fun onReceivedFilesWithSnapshot(snapshot: NSDictionary) = callback(snapshot.toCommon())
                            },
                            error,
                        )
                    }
                override fun snapshot(): ReceivedCatalogSnapshot = IosFfiInterop.runResult("receivedFiles") {
                    native.snapshotAndReturnError(it)
                }.toCommon()
                override fun retryPending() = IosFfiInterop.runBool("finishReceivedFiles") { native.retryPendingAndReturnError(it) }
                override fun shutdown() = IosFfiInterop.runBool("closeReceivedFiles") { native.shutdownAndReturnError(it) }
            }
        } finally {
            key.fill(0)
        }
    },
)

private fun NSDictionary.toCommon(): ReceivedCatalogSnapshot {
    val pending = (objectForKey("pendingCount") as NSNumber).unsignedIntValue
    val retryable = (objectForKey("retryableCount") as NSNumber).unsignedIntValue
    check(pending <= 8u && retryable <= pending)
    return ReceivedCatalogSnapshot(
        (objectForKey("revision") as NSNumber).unsignedLongLongValue,
        (objectForKey("files") as List<*>).map { value ->
            val row = value as NSDictionary
            val size = (row.objectForKey("size") as NSNumber).unsignedLongLongValue
            check(size <= Long.MAX_VALUE.toULong()) { "Received file is too large" }
            ReceivedCatalogFile(
                row.objectForKey("completionToken") as String,
                row.objectForKey("catalogId") as String,
                row.objectForKey("name") as String,
                size.toLong(),
            )
        },
        pending.toInt(),
        retryable.toInt(),
    )
}

private fun ByteArray.toData(): NSData = if (isEmpty()) {
    NSData()
} else {
    usePinned { NSData.create(bytes = it.addressOf(0), length = size.toULong()) }
}

internal actual val supportsDurableReceivedCatalog: Boolean get() = true
