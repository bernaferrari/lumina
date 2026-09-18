package com.luminaflex.ui.viewmodel.home

/**
 * Shared defaults for opening a saved/discovered host.
 *
 * Paired Omarchy hosts are identified by the certificate-backed id produced by
 * pairing import. They use the companion session surface by default, regardless
 * of which home entry point initiated the connection.
 */
object HomeConnectionPolicy {
    fun sessionRouteForHost(hostId: String): SessionRoute =
        if (hostId.startsWith("cert_")) SessionRoute.COMPANION else SessionRoute.STREAM

    fun companionModeForHost(hostId: String): Boolean =
        sessionRouteForHost(hostId) == SessionRoute.COMPANION

    enum class SessionRoute {
        COMPANION,
        STREAM,
    }
}
