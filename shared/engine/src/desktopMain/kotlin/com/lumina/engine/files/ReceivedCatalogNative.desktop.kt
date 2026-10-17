package com.lumina.engine.files

internal fun prepareReceivedCatalogNative() = Unit

internal actual val supportsDurableReceivedCatalog: Boolean get() = !System.getProperty(
    "os.name",
).orEmpty().contains("Windows", ignoreCase = true)
