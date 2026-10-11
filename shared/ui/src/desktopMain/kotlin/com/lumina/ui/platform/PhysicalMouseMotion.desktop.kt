package com.lumina.ui.platform

import androidx.compose.ui.input.pointer.PointerEvent
import java.awt.event.MouseEvent

internal actual fun isPhysicalMouseEnter(event: PointerEvent): Boolean {
    // Compose turns the first native Move over a surface into Enter. A dialog's
    // dismissal can also synthesize Enter, backed by Release or no native event.
    val native = event.nativeEvent as? MouseEvent ?: return false
    return native.id == MouseEvent.MOUSE_MOVED || native.id == MouseEvent.MOUSE_DRAGGED
}
