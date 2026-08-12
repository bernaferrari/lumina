package com.luminaflex.ui.navigation

/** Pure route policy used by Nav3 and covered without a Compose runtime. */
internal object LuminaNavigationPolicy {
    fun shouldOpenSession(current: Any?, hostId: String): Boolean = current !is LuminaSessionRoute || current.hostId != hostId

    /** Escape belongs to the remote host while a session is active. */
    fun desktopEscapeNavigatesBack(current: Any?): Boolean = current !is LuminaSessionRoute

    /** Only popping a session is a session lifecycle return. */
    fun returnsFromSession(current: Any?): Boolean = current is LuminaSessionRoute
}
