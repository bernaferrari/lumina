package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class HostPowerAction {
    NONE,
    LOCK,
    SLEEP,
    SHUTDOWN,
}

@Serializable
enum class HotCornerAction {
    TOGGLE_TOOLBAR,
    TOGGLE_CURTAIN,
    TOGGLE_WATCH_ONLY,
    DISCONNECT,
}
