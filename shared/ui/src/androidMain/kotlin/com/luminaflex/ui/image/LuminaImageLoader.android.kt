package com.luminaflex.ui.image

import coil3.network.okhttp.OkHttpNetworkFetcherFactory

internal actual fun coil3.ComponentRegistry.Builder.registerNetworkFetcher() {
    add(OkHttpNetworkFetcherFactory())
}
