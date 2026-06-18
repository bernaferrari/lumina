package com.luminaflex.engine.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Accessibility-based remote control for Android host mode (Screens-style control of shared device).
 * Enable in system Settings → Accessibility → LuminaFlex Remote Control.
 */
class AndroidRemoteInputInjector : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    fun injectInputJson(json: String) {
        val root = runCatching { Json.parseToJsonElement(json) as? JsonObject }.getOrNull() ?: return
        val type = root["type"]?.jsonPrimitive?.content ?: return
        when (type) {
            "mouse_move" -> {
                val x = root["x"]?.jsonPrimitive?.intOrNull ?: return
                val y = root["y"]?.jsonPrimitive?.intOrNull ?: return
                lastX = x
                lastY = y
            }
            "mouse_button" -> {
                val pressed = root["pressed"]?.jsonPrimitive?.booleanOrNull ?: return
                if (pressed) tap(lastX, lastY)
            }
            "touch" -> {
                val x = ((root["x"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0f) * screenWidth()).toInt()
                val y = ((root["y"]?.jsonPrimitive?.content?.toFloatOrNull() ?: 0f) * screenHeight()).toInt()
                val action = root["action"]?.jsonPrimitive?.content
                if (action == "DOWN" || action == "UP") tap(x, y)
            }
        }
    }

    private fun tap(x: Int, y: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    private fun screenWidth(): Int = resources.displayMetrics.widthPixels
    private fun screenHeight(): Int = resources.displayMetrics.heightPixels

    companion object {
        @Volatile
        var instance: AndroidRemoteInputInjector? = null
        private var lastX = 0
        private var lastY = 0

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