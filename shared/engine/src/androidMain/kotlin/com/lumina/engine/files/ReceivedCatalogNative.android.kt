package com.lumina.engine.files

internal actual fun prepareReceivedCatalogNative() {
    System.setProperty("jna.nounpack", "true")
    System.loadLibrary("lumina_ffi")
}

internal actual val supportsDurableReceivedCatalog: Boolean get() = true
