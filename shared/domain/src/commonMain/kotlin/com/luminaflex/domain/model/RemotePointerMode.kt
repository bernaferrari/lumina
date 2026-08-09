package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/** How touch on the viewer maps to the remote mouse. */
@Serializable
enum class RemotePointerMode {
    /** Drag moves the cursor relative to your finger — like a laptop trackpad. */
    TRACKPAD,

    /** Touch position maps directly to a point on the remote screen. */
    ABSOLUTE,
    ;

    companion object {
        fun fromId(id: String?): RemotePointerMode = when (id?.lowercase()) {
            "absolute", "direct" -> ABSOLUTE
            else -> TRACKPAD
        }
    }

    val id: String
        get() =
            when (this) {
                TRACKPAD -> "trackpad"
                ABSOLUTE -> "absolute"
            }

    val label: String
        get() =
            when (this) {
                TRACKPAD -> "Trackpad"
                ABSOLUTE -> "Tap to click"
            }
}
