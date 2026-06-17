package com.luminaflex.ui.image

import androidx.compose.runtime.Composable
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.annotation.ExperimentalCoilApi
import coil3.compose.setSingletonImageLoaderFactory
import coil3.request.crossfade

@OptIn(ExperimentalCoilApi::class)
@Composable
fun ConfigureLuminaImageLoading() {
    setSingletonImageLoaderFactory { context ->
        buildLuminaImageLoader(context)
    }
}

@OptIn(ExperimentalCoilApi::class)
fun buildLuminaImageLoader(context: PlatformContext): ImageLoader {
    return ImageLoader.Builder(context)
        .components {
            registerNetworkFetcher()
        }
        .crossfade(true)
        .build()
}

internal expect fun coil3.ComponentRegistry.Builder.registerNetworkFetcher()