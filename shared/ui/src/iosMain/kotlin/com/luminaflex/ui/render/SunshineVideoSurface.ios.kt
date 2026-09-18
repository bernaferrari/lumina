@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.luminaflex.ui.render

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.viewinterop.UIKitInteropProperties
import androidx.compose.ui.viewinterop.UIKitView
import com.luminaflex.engine.sunshine.SunshineStreamController
import lumina_ffi.LuminaGpuVideoView
import platform.CoreGraphics.CGAffineTransformConcat
import platform.CoreGraphics.CGAffineTransformMakeScale
import platform.CoreGraphics.CGAffineTransformMakeTranslation
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification

@Composable
actual fun SunshineVideoSurface(
    controller: SunshineStreamController,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    videoWidth: Int,
    videoHeight: Int,
) {
    val density = LocalDensity.current.density
    // Keep the native layer translucent so letterboxing reveals the themed
    // Compose parent instead of the native view's default black fill.
    val view = remember(controller) {
        LuminaGpuVideoView().apply {
            userInteractionEnabled = false
            opaque = false
            backgroundColor =
                platform.UIKit.UIColor.clearColor
        }
    }
    DisposableEffect(controller, view) {
        controller.attachSurface(view)
        val center = NSNotificationCenter.defaultCenter
        val background = center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) {
            controller.detachSurface(view)
        }
        val foreground = center.addObserverForName(UIApplicationDidBecomeActiveNotification, null, NSOperationQueue.mainQueue) {
            controller.attachSurface(view)
        }
        onDispose {
            center.removeObserver(background)
            center.removeObserver(foreground)
            controller.detachSurface(view)
        }
    }
    UIKitView(
        modifier = modifier,
        properties = UIKitInteropProperties(interactionMode = null),
        factory = { view },
        update = {
            it.transform = CGAffineTransformConcat(
                CGAffineTransformMakeScale(viewportZoom.toDouble(), viewportZoom.toDouble()),
                CGAffineTransformMakeTranslation((viewportPanX / density).toDouble(), (viewportPanY / density).toDouble()),
            )
        },
    )
}
