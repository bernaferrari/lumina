package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize


/** Live picture dimensions eligible for admission to Android picture-in-picture. */
internal fun sessionPictureInPictureSize(
    overHome: Boolean,
    connected: Boolean,
    privacyLocked: Boolean,
    nativeVideoSession: Boolean,
    nativeVideoEnabled: Boolean,
    sunshinePicture: Boolean,
    sunshineVideoEnabled: Boolean,
    sunshineStreaming: Boolean,
    decodedPictureSize: IntSize?,
    sunshinePictureSize: IntSize?,
): IntSize? {
    if (overHome || !connected || privacyLocked) return null
    return when {
        nativeVideoSession -> decodedPictureSize.takeIf { nativeVideoEnabled }
        sunshinePicture -> sunshinePictureSize.takeIf { sunshineVideoEnabled && sunshineStreaming }
        else -> decodedPictureSize
    }?.takeIf { it.width > 0 && it.height > 0 }
}

internal const val SESSION_PICTURE_ONLY_TAG = "session-picture-only"
internal const val SESSION_PICTURE_NATIVE_TAG = "session-picture-native"
internal const val SESSION_PICTURE_SUNSHINE_TAG = "session-picture-sunshine"

/**
 * The whole pinned session surface: black outside the fitted picture and no
 * chrome, controls, input, dialogs, or empty-state illustration inside it.
 */
@Composable
internal fun SessionPictureOnlySurface(
    sunshinePicture: Boolean,
    videoMounted: Boolean,
    pictureSize: IntSize,
    nativeVideo: @Composable (Modifier) -> Unit,
    sunshineVideo: @Composable (Modifier, SunshineViewportTransform, IntSize) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.fillMaxSize().background(Color.Black).testTag(SESSION_PICTURE_ONLY_TAG),
        contentAlignment = Alignment.Center,
    ) {
        if (videoMounted && pictureSize.width > 0 && pictureSize.height > 0) {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                val ratio = pictureSize.width.toFloat() / pictureSize.height.toFloat()
                val fittedWidth = minOf(maxWidth, maxHeight * ratio)
                val fittedHeight = fittedWidth / ratio
                val pictureTag = if (sunshinePicture) SESSION_PICTURE_SUNSHINE_TAG else SESSION_PICTURE_NATIVE_TAG
                Box(Modifier.size(fittedWidth, fittedHeight).testTag(pictureTag)) {
                    if (sunshinePicture) {
                        sunshineVideo(Modifier.fillMaxSize(), SunshineViewportTransform(), pictureSize)
                    } else {
                        nativeVideo(Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}
