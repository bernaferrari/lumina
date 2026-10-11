package com.lumina.ui.platform

import androidx.compose.ui.input.pointer.PointerEvent

/** Whether an Enter delivered by Compose originated from physical mouse motion. */
internal expect fun isPhysicalMouseEnter(event: PointerEvent): Boolean
