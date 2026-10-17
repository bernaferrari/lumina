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

    fun injectInputJson(json: String) {
        when (val command = parseRemoteInput(json) ?: return) {
            is RemoteInputCommand.PointerMove -> {
                lastX = (command.x.toDouble() * screenWidth() / captureWidth.coerceAtLeast(1)).toInt().coerceIn(0, screenWidth() - 1)
                lastY = (command.y.toDouble() * screenHeight() / captureHeight.coerceAtLeast(1)).toInt().coerceIn(0, screenHeight() - 1)
            }
            is RemoteInputCommand.PointerButton -> {
                if (command.pressed) {
                    when (command.button) {
                        1 -> longPress(lastX, lastY)
                        else -> tap(lastX, lastY)
                    }
                }
            }
            is RemoteInputCommand.Scroll -> scroll(lastX, lastY, command.dy)
            is RemoteInputCommand.Key -> if (command.pressed) performMappedKey(command.code)
            is RemoteInputCommand.Touch -> {
                val x = (command.x * screenWidth()).toInt()
                val y = (command.y * screenHeight()).toInt()
                when (command.action) {
                    "DOWN" -> {
                        touchDownX = x
                        touchDownY = y
                    }
                    "MOVE" -> {
                        lastX = x
                        lastY = y
                    }
                    "UP" -> {
                        val distance = hypot(touchDownX - x, touchDownY - y)
                        if (distance < 24) tap(x, y) else swipe(touchDownX, touchDownY, x, y)
                    }
                    else -> tap(x, y)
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

    private fun scroll(x: Int, y: Int, dy: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || dy == 0) return
        val startY = y.toFloat()
        val endY = (y - dy * 8).toFloat().coerceIn(0f, screenHeight().toFloat())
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

    private fun performMappedKey(code: Int) {
        val action =
            when (code) {
                4, 27 -> GLOBAL_ACTION_BACK
                3, 36 -> GLOBAL_ACTION_HOME
                187, 91, 93 -> GLOBAL_ACTION_RECENTS
                else -> return
            }
        performGlobalAction(action)
    }

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels

    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    private fun hypot(dx: Int, dy: Int): Double {
        val x = dx.toDouble()
        val y = dy.toDouble()
        return kotlin.math.sqrt(x * x + y * y)
    }

    companion object {
        @Volatile
        var instance: AndroidRemoteInputInjector? = null
        private var lastX = 0
        private var lastY = 0
        private var touchDownX = 0
        private var touchDownY = 0

        @Volatile
        private var captureWidth = 1

        @Volatile
        private var captureHeight = 1

        fun setCaptureSize(width: Int, height: Int) {
            captureWidth = width.coerceAtLeast(1)
            captureHeight = height.coerceAtLeast(1)
        }

        fun inject(json: String) {
            instance?.injectInputJson(json)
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
