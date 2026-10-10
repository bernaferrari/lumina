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
import platform.Foundation.create
import platform.darwin.NSObject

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
                                override fun onReceivedFilesWithSnapshot(snapshot: Map<Any?, *>) = callback(snapshot.toCommon())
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

// Objective-C dictionaries arrive bridged as Kotlin maps; nested rows may still be NSDictionary.
private fun Any?.field(key: String): Any? = when (this) {
    is Map<*, *> -> this[key]
    is NSDictionary -> objectForKey(key)
    else -> null
}

private fun Any?.toCommon(): ReceivedCatalogSnapshot {
    val pending = (field("pendingCount") as NSNumber).unsignedIntValue
    val retryable = (field("retryableCount") as NSNumber).unsignedIntValue
    check(pending <= 8u && retryable <= pending)
    return ReceivedCatalogSnapshot(
        (field("revision") as NSNumber).unsignedLongLongValue,
        (field("files") as List<*>).map { row ->
            val size = (row.field("size") as NSNumber).unsignedLongLongValue
            check(size <= Long.MAX_VALUE.toULong()) { "Received file is too large" }
            ReceivedCatalogFile(
                row.field("completionToken") as String,
                row.field("catalogId") as String,
                row.field("name") as String,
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
