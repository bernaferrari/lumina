package com.lumina.android

/**
 * The `lumina://` link the UI should route, and a revision that changes on every new intent
 * so the same link delivered twice is still routed twice.
 */
internal data class LaunchLink(
    val link: String?,
    val revision: Int,
) {
    fun onNewIntent(data: String?): LaunchLink = LaunchLink(data, revision + 1)

    companion object {
        /**
         * Only a cold start consumes the launching link. Recreation (process restore) re-delivers
         * the original intent, which would otherwise re-route through an already handled invitation.
         */
        fun atCreate(
            restoringState: Boolean,
            data: String?,
        ): LaunchLink = LaunchLink(if (restoringState) null else data, revision = 0)
    }
}
