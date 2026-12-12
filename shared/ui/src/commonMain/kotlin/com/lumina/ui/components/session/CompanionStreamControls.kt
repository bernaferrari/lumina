package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.*

/** The remote input for a gesture, or null for gestures Lumina handles itself (workspace swipes). */
internal fun SunshineGestureEvent.toSunshineInput(): SunshineInputEvent? = when (this) {
    is SunshineGestureEvent.MoveAbsolute -> SunshineInputEvent.MoveAbsolute(x, y)
    is SunshineGestureEvent.MoveRelative -> SunshineInputEvent.MoveRelative(dx, dy)
    is SunshineGestureEvent.Button -> SunshineInputEvent.Button(button, pressed)
    is SunshineGestureEvent.Scroll -> SunshineInputEvent.Scroll(dx, dy)
    is SunshineGestureEvent.WorkspaceSwipe -> null
}
