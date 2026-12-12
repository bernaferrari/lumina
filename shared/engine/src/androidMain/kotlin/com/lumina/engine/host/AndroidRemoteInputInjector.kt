package com.lumina.engine.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility-based remote control for Android host mode (Screens-style control of shared device).
 * Enable in system Settings → Accessibility → Lumina Remote Control.
 */
class AndroidRemoteInputInjector : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    private var pointer: Pair<Int, Int>? = null
    private var touchOrigin: Pair<Int, Int>? = null

    private fun inject(command: RemoteInputCommand, geometry: HostCaptureInputGeometry) {
        when (command) {
            is RemoteInputCommand.PointerMove -> pointer = geometry.pointer(command.x, command.y)
            is RemoteInputCommand.PointerButton -> {
                val (x, y) = pointer ?: return
                if (command.pressed) {
                    if (command.button == 1) longPress(x, y) else tap(x, y)
                }
            }
            is RemoteInputCommand.Scroll -> pointer?.let { (x, y) -> scroll(x, y, command.dy, geometry.displayHeight) }
            is RemoteInputCommand.Key -> performMappedKey(command)
            is RemoteInputCommand.Touch -> {
                val (x, y) = geometry.touch(command.x, command.y)
                when (command.action) {
                    "DOWN" -> touchOrigin = x to y
                    "MOVE" -> pointer = x to y
                    "UP" -> {
                        val (startX, startY) = touchOrigin ?: return
                        touchOrigin = null
                        if (kotlin.math.hypot((startX - x).toDouble(), (startY - y).toDouble()) < 24) {
                            tap(x, y)
                        } else {
                            swipe(startX, startY, x, y)
                        }
                    }
                    "CANCEL" -> touchOrigin = null
                }
            }
        }
    }

    private fun tap(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatchGesture(
            GestureDescription
                .Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                .build(),
            null,
            null,
        )
    }

    private fun longPress(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        dispatchGesture(
            GestureDescription
                .Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 450))
                .build(),
            null,
            null,
        )
    }

    private fun scroll(x: Int, y: Int, dy: Int, displayHeight: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || dy == 0) return
        val startY = y.toFloat()
        val endY = (y - dy.toLong() * 8).toFloat().coerceIn(0f, (displayHeight - 1).toFloat())
        val path =
            Path().apply {
                moveTo(x.toFloat(), startY)
                lineTo(x.toFloat(), endY)
            }
        dispatchGesture(
            GestureDescription
                .Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 180))
                .build(),
            null,
            null,
        )
    }

    private fun swipe(x1: Int, y1: Int, x2: Int, y2: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val path =
            Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
        dispatchGesture(
            GestureDescription
                .Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 220))
                .build(),
            null,
            null,
        )
    }

    private fun performMappedKey(key: RemoteInputCommand.Key) {
        val action =
            when (key.androidNavigation()) {
                AndroidNavigation.BACK -> GLOBAL_ACTION_BACK
                AndroidNavigation.HOME -> GLOBAL_ACTION_HOME
                AndroidNavigation.RECENTS -> GLOBAL_ACTION_RECENTS
                null -> return
            }
        performGlobalAction(action)
    }

    companion object {
        private val geometryLock = Any()
        private var geometry: HostCaptureInputGeometry? = null

        @Volatile
        var instance: AndroidRemoteInputInjector? = null
            private set

        internal fun updateCaptureGeometry(geometry: HostCaptureInputGeometry?) = synchronized(geometryLock) {
            this.geometry = geometry
            instance?.pointer = null
            instance?.touchOrigin = null
        }

        internal fun inject(command: RemoteInputCommand, timestampUs: Long?, isCurrent: () -> Boolean) = synchronized(geometryLock) {
            val current = geometry ?: return@synchronized
            if (current.accepts(timestampUs) && isCurrent()) instance?.inject(command, current)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }
}
