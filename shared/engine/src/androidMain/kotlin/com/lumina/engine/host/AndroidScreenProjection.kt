package com.lumina.engine.host

import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.widget.Toast
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.encode.AndroidHardwareVideoEncoder
import com.lumina.engine.platform.resolveHostCertPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class DisplayExtent(val width: Int, val height: Int, val densityDpi: Int, val rotation: Int)

/** MediaProjection capture, encoder replacement, frame throttling, and input geometry publication. */
internal fun AndroidHostService.shouldEmitFrame(): Boolean {
    val now = SystemClock.elapsedRealtimeNanos()
    if (nextFrameDeadlineNs == 0L) {
        nextFrameDeadlineNs = now
    }
    if (now < nextFrameDeadlineNs) {
        return false
    }
    nextFrameDeadlineNs = now + frameIntervalNs
    return true
}

internal fun AndroidHostService.updateEstimatedFps(state: HostSessionState) {
    val now = SystemClock.elapsedRealtime()
    if (lastFpsSampleMs == 0L) {
        lastFpsSampleMs = now
        lastFrames = state.framesSent
        return
    }
    val elapsed = now - lastFpsSampleMs
    if (elapsed < 900) return
    val delta = state.framesSent - lastFrames
    estimatedFps = ((delta * 1000) / elapsed).toInt().coerceAtLeast(0)
    lastFrames = state.framesSent
    lastFpsSampleMs = now
}

internal fun AndroidHostService.startProjection(
    startId: Int,
    resultCode: Int,
    resultData: Intent,
    bindAddr: String,
    fps: Int,
    maxWidth: Int,
    maxHeight: Int,
    bitrateKbps: Int,
    audioSharing: HostAudioSharing,
    allowControl: Boolean,
    mdnsAdvertise: Boolean,
    advertiseHostName: String,
) {
    val manager = getSystemService(MediaProjectionManager::class.java)
    projection = manager.getMediaProjection(resultCode, resultData)

    val display = defaultDisplayExtent()
    val fallback = resources.displayMetrics
    sourceWidth = display?.width ?: fallback.widthPixels
    sourceHeight = display?.height ?: fallback.heightPixels
    densityDpi = display?.densityDpi ?: fallback.densityDpi
    requestedControl = allowControl
    inputDisplay = display.takeIf { allowControl && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE }
    invalidateInputGeometry()
    val limits = HostStreamRuntimeConfig(maxWidth, maxHeight, bitrateKbps, fps)
    val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, maxWidth, maxHeight)
    captureWidth = width
    captureHeight = height

    val certPath = resolveHostCertPath("host-cert.der")
    val advertise =
        if (mdnsAdvertise) {
            HostAdvertiseInfo(
                hostId = localHostId(),
                name = advertiseHostName,
                port = 4433,
                platform = "android",
            )
        } else {
            null
        }

    val thread = HandlerThread("LuminaHostCapture").apply { start() }
    captureThread = thread
    val handler = Handler(thread.looper)
    captureHandler = handler
    val capturedProjection = checkNotNull(projection)
    capturedProjection.registerCallback(
        object : MediaProjection.Callback() {
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (desiredStartId == startId &&
                    projection === capturedProjection &&
                    AndroidHostService.hostServiceOwner === this@startProjection
                ) {
                    refreshCapturedGeometry(width, height, startId)
                }
            }

            override fun onStop() {
                serviceScope.launch {
                    val stopped = withContext(Dispatchers.IO) {
                        lifecycle.serialized {
                            if (desiredStartId != startId || projection !== capturedProjection) {
                                false
                            } else {
                                stopStreamingLocked()
                                true
                            }
                        }
                    }
                    if (stopped) {
                        finishIfCurrent(startId)
                    }
                }
            }
        },
        handler,
    )

    encoder =
        AndroidHardwareVideoEncoder
            .create(
                width = width,
                height = height,
                fps = fps,
                bitrateBps = bitrateKbps * 1000,
                preferredCodec = VideoCodec.AV1,
            ).apply {
                start()
                // MediaCodec is single-threaded: runtime bitrate updates
                // from the config-sync loop ride this handler too.
                attachControlHandler(handler)
            }

    val activeEncoder = checkNotNull(encoder)
    actualCodec = activeEncoder.activeCodec
    hostManager.start(
        bindAddr,
        certPath,
        activeEncoder.activeCodec,
        limits,
        advertise,
        audioSharing,
    )

    imageReader = createCaptureReader(width, height, handler, startId)

    virtualDisplay =
        projection?.createVirtualDisplay(
            "LuminaHost",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            captureHandler,
        )

    handler.post {
        if (desiredStartId == startId && projection === capturedProjection && AndroidHostService.hostServiceOwner === this) {
            pendingCapturedExtent?.let { (width, height) ->
                pendingCapturedExtent = null
                refreshCapturedGeometry(width, height, startId)
            }
        }
    }

    if (audioSharing == HostAudioSharing.Starting) {
        runCatching {
            hostAudioCapture.start(
                projection = capturedProjection,
                onPcm = { pcm ->
                    if (desiredStartId == startId) hostManager.sendHostAudio(pcm)
                },
                onFailure = {
                    serviceScope.launch {
                        if (desiredStartId == startId) hostManager.updateAudioSharing(HostAudioSharing.Unavailable)
                    }
                },
            )
            hostManager.updateAudioSharing(HostAudioSharing.Active)
        }.onFailure { failure ->
            Log.w(AndroidHostService.TAG, "Device audio capture unavailable", failure)
            hostManager.updateAudioSharing(HostAudioSharing.Unavailable)
        }
    }
}

@Suppress("DEPRECATION") // Real display metrics exclude the hosting app's window bounds.
internal fun AndroidHostService.defaultDisplayExtent(): DisplayExtent? {
    val manager = getSystemService(DisplayManager::class.java)
    val display = manager.getDisplay(Display.DEFAULT_DISPLAY) ?: return null
    val metrics = DisplayMetrics()
    display.getRealMetrics(metrics)
    if (metrics.widthPixels <= 0 || metrics.heightPixels <= 0) return null
    return DisplayExtent(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi, display.rotation)
}

internal fun AndroidHostService.refreshCapturedGeometry(width: Int, height: Int, startId: Int) {
    if (width <= 0 || height <= 0) return
    if (virtualDisplay == null) {
        pendingCapturedExtent = width to height
        return
    }
    val display = defaultDisplayExtent()
    val controlDisplay = display?.takeIf { requestedControl && it.width == width && it.height == height }
    val nextDensity = display?.densityDpi ?: densityDpi
    if (width == sourceWidth && height == sourceHeight && nextDensity == densityDpi && inputDisplay == controlDisplay) return
    inputDisplay = controlDisplay
    invalidateInputGeometry()
    sourceWidth = width
    sourceHeight = height
    densityDpi = nextDensity
    try {
        applyCaptureProfile(hostManager.streamConfig(), startId)
        if (controlDisplay != null) encoder?.requestKeyframe()
    } catch (failure: Exception) {
        endCaptureAfterFailure(startId, failure)
    }
}

internal fun AndroidHostService.invalidateInputGeometry() {
    AndroidRemoteInputInjector.updateCaptureGeometry(null)
    firstInputFrameAfterUs = if (inputDisplay != null) SystemClock.elapsedRealtimeNanos() / 1_000 else null
}

internal fun AndroidHostService.publishInputGeometry(width: Int, height: Int, timestampUs: Long, startId: Int) {
    val earliest = firstInputFrameAfterUs ?: return
    val display = inputDisplay ?: return
    if (timestampUs < earliest || desiredStartId != startId || AndroidHostService.hostServiceOwner !== this) return
    if (!hostManager.state.value.viewerConnected || width != captureWidth || height != captureHeight) return
    AndroidRemoteInputInjector.updateCaptureGeometry(
        HostCaptureInputGeometry(width, height, display.width, display.height, timestampUs),
    )
    firstInputFrameAfterUs = null
}

internal fun AndroidHostService.createCaptureReader(width: Int, height: Int, handler: Handler, startId: Int): ImageReader =
    ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3).also { reader ->
        reader.setOnImageAvailableListener({ activeReader ->
            if (desiredStartId != startId || AndroidHostService.hostServiceOwner !== this || imageReader !== activeReader) {
                activeReader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            try {
                // Apply an authenticated profile before admitting its next encoded picture.
                applyCaptureProfile(hostManager.streamConfig(), startId)
            } catch (failure: Exception) {
                endCaptureAfterFailure(startId, failure)
                return@setOnImageAvailableListener
            }
            if (imageReader !== activeReader) return@setOnImageAvailableListener
            if (!shouldEmitFrame()) {
                activeReader.acquireLatestImage()?.close()
                return@setOnImageAvailableListener
            }
            val image = activeReader.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (hostManager.takeKeyframeRequest()) {
                    check(encoder?.requestKeyframe() == true) { "The screen encoder couldn't recover its picture." }
                }
                val packets = encoder?.encodeImage(image).orEmpty()
                packets.forEach { packet ->
                    hostManager.sendEncodedFrame(
                        width = packet.width.toInt(),
                        height = packet.height.toInt(),
                        timestampUs = packet.timestampUs.toLong(),
                        keyframe = packet.keyframe,
                        payload = packet.payload,
                    )
                    if (packet.keyframe) {
                        publishInputGeometry(packet.width.toInt(), packet.height.toInt(), packet.timestampUs.toLong(), startId)
                    }
                }
                hostManager.refresh()
            } catch (failure: Exception) {
                endCaptureAfterFailure(startId, failure)
            } finally {
                image.close()
            }
        }, handler)
    }

internal fun AndroidHostService.applyCaptureProfile(config: HostStreamRuntimeConfig, startId: Int) {
    val (width, height) = hostCaptureSize(sourceWidth, sourceHeight, config.maxWidth, config.maxHeight)
    lockedFps = config.maxFps.coerceIn(1, 120)
    frameIntervalNs = 1_000_000_000L / lockedFps
    if (width != captureWidth || height != captureHeight) {
        invalidateInputGeometry()
        val display = checkNotNull(virtualDisplay)
        val handler = checkNotNull(captureHandler)
        val replacement = AndroidHardwareVideoEncoder.create(width, height, lockedFps, config.bitrateKbps * 1000, actualCodec)
        var replacementReader: ImageReader? = null
        try {
            replacement.start()
            check(replacement.activeCodec == actualCodec) { "The selected screen encoder is no longer available" }
            replacement.attachControlHandler(handler)
            replacementReader = createCaptureReader(width, height, handler, startId)
            display.setSurface(null)
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
            encoder?.release()
            encoder = replacement
            imageReader = replacementReader
            captureWidth = width
            captureHeight = height
            nextFrameDeadlineNs = 0L
            display.resize(width, height, densityDpi)
            display.setSurface(replacementReader.surface)
        } catch (failure: Throwable) {
            if (encoder !== replacement) replacement.release()
            if (imageReader !== replacementReader) replacementReader?.close()
            throw failure
        }
    } else if (config.bitrateKbps != appliedBitrateKbps) {
        encoder?.updateBitrate(config.bitrateKbps * 1000)
    }
    appliedBitrateKbps = config.bitrateKbps
}

internal fun AndroidHostService.endCaptureAfterFailure(startId: Int, failure: Throwable) {
    val failedProjection = projection
    Log.e(AndroidHostService.TAG, "Screen capture ended", failure)
    serviceScope.launch {
        val stopped = withContext(Dispatchers.IO) {
            lifecycle.serialized {
                if (desiredStartId != startId || projection !== failedProjection) {
                    false
                } else {
                    stopStreamingLocked()
                    true
                }
            }
        }
        if (stopped && finishIfCurrent(startId)) {
            Toast.makeText(applicationContext, "Screen sharing ended. Start sharing again.", Toast.LENGTH_LONG).show()
        }
    }
}

/**
 * Start-path failure: tear down whatever partial state exists, then drop
 * the foreground notification and the service itself so sharing dies cleanly.
 * Runs under the [lifecycle] lock.
 */
internal fun AndroidHostService.abortStartup(startId: Int, failure: Throwable) {
    Log.e(AndroidHostService.TAG, "Host start failed; stopping service", failure)
    stopStreamingLocked()
    serviceScope.launch {
        if (finishIfCurrent(startId)) {
            Toast.makeText(applicationContext, "Screen sharing could not start.", Toast.LENGTH_LONG).show()
        }
    }
}

internal fun AndroidHostService.stopStreamingLocked() {
    if (AndroidHostService.hostServiceOwner === this) AndroidRemoteInputInjector.updateCaptureGeometry(null)
    requestedControl = false
    inputDisplay = null
    firstInputFrameAfterUs = null
    notificationJob?.cancel()
    notificationJob = null
    hostAudioCapture.stop()
    // Quiesce the capture pipeline before releasing it: detach the surface
    // and listener first, then drain the capture HandlerThread so no
    // in-flight encode can touch the encoder/reader we release below
    // (MediaCodec is not thread-safe; a concurrent release during a
    // blocking dequeue crashes the process).
    virtualDisplay?.setSurface(null)
    imageReader?.setOnImageAvailableListener(null, null)
    val thread = captureThread
    if (thread != null) {
        thread.quitSafely()
        runCatching { thread.join(2_000) }
    }
    virtualDisplay?.release()
    virtualDisplay = null
    imageReader?.close()
    imageReader = null
    encoder?.release()
    encoder = null
    projection?.stop()
    projection = null
    captureThread = null
    captureHandler = null
    pendingCapturedExtent = null
    if (AndroidHostService.hostServiceOwner === this) {
        hostManager.stop()
        AndroidHostService.hostServiceOwner = null
    }
    streamConfigJob?.cancel()
    streamConfigJob = null
    lastFrames = 0L
    lastFpsSampleMs = 0L
    estimatedFps = 0
    nextFrameDeadlineNs = 0L
    captureWidth = 0
    captureHeight = 0
}
