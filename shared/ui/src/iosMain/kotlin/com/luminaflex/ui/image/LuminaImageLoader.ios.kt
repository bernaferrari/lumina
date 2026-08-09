package com.luminaflex.ui.image

import coil3.network.ktor3.KtorNetworkFetcherFactory

internal actual fun coil3.ComponentRegistry.Builder.registerNetworkFetcher() {
    add(KtorNetworkFetcherFactory())
}
