package com.lumina.engine.files

import com.lumina.engine.platform.resolveIncomingDirectory
import com.lumina.engine.platform.resolveReceivedCatalogRoot
import com.lumina.engine.runtime.GeneratedRuntimeIdentity
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.rust.NativeCallbackFailures
import com.lumina.engine.rust.NativeCallbackThreads
import com.lumina.engine.rust.ffiJvmCall
import com.lumina.engine.rust.guard
import com.lumina.engine.security.DeviceKey

internal expect fun prepareReceivedCatalogNative()

internal actual fun openPlatformReceivedCatalog(): ReceivedCatalogSource {
    prepareReceivedCatalogNative()
    return RuntimeIdentityGate.initialize(
        provider = GeneratedRuntimeIdentity.provider,
        // The normal identity probe is the only native call before the gate succeeds.
        nativeIdentity = { uniffi.lumina_ffi.runtimeIdentity() },
        initializeNative = {
            NativeCallbackThreads.ensureConfigured()
            val key = DeviceKey.get()
            try {
                val native = ffiJvmCall {
                    uniffi.lumina_ffi.openLocalReceivedCatalog(resolveReceivedCatalogRoot(), resolveIncomingDirectory(), key)
                }
                try {
                    ffiJvmCall { uniffi.lumina_ffi.activateLocalReceivedCatalog(native) }
                    object : ReceivedCatalogSource {
                        override fun setCallback(callback: (ReceivedCatalogSnapshot) -> Unit) = ffiJvmCall {
                            native.setCallback(object : uniffi.lumina_ffi.ReceivedCatalogCallback {
                                override fun onReceivedFiles(snapshot: uniffi.lumina_ffi.LuminaReceivedCatalogSnapshot) =
                                    NativeCallbackFailures.guard("ReceivedCatalogCallback.onReceivedFiles") {
                                        callback(snapshot.toCommon())
                                    }
                            })
                        }
                        override fun snapshot(): ReceivedCatalogSnapshot = ffiJvmCall { native.snapshot().toCommon() }
                        override fun retryPending() = ffiJvmCall { native.retryPending() }
                        override fun shutdown() {
                            try {
                                ffiJvmCall { native.shutdown() }
                            } finally {
                                native.close()
                            }
                        }
                    }
                } catch (failure: Throwable) {
                    try {
                        ffiJvmCall { native.shutdown() }
                    } finally {
                        native.close()
                    }
                    throw failure
                }
            } finally {
                key.fill(0)
            }
        },
    )
}

private fun uniffi.lumina_ffi.LuminaReceivedCatalogSnapshot.toCommon(): ReceivedCatalogSnapshot {
    check(pendingCount <= 8u && retryableCount <= pendingCount)
    return ReceivedCatalogSnapshot(
        revision,
        files.map { row ->
            check(row.size <= Long.MAX_VALUE.toULong()) { "Received file is too large" }
            ReceivedCatalogFile(row.completionToken, row.catalogId, row.name, row.size.toLong())
        },
        pendingCount.toInt(),
        retryableCount.toInt(),
    )
}
