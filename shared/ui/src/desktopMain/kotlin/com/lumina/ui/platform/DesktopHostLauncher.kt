package com.lumina.ui.platform

import com.lumina.domain.model.ConnectivitySettings
import com.lumina.domain.model.StreamingSettings
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Owns the desktop sharing host agent: lifecycle, observable status, and
 * credential handling. This is a seam, not an implementation — shared/ui
 * renders sharing state but must not depend on `:host-agent`, so the desktop
 * app installs its implementation via [install] before the UI starts.
 */
interface DesktopHostLauncher {
    /** True when the host agent keeps running without the app process (Linux system daemon). */
    val continuesInBackground: Boolean
    val isRunning: StateFlow<Boolean>
    val nearbyEnabled: StateFlow<Boolean>
    val nearbyReady: StateFlow<Boolean>
    val port: StateFlow<Int>

    /** SHA-256 of the sharing certificate while sharing runs; viewers compare it on first connect. */
    val fingerprint: StateFlow<String?>
    val statusMessage: StateFlow<String?>

    /** Only advertise a route the running host was configured to poll. */
    fun sharingRelayId(settings: ConnectivitySettings): String?

    suspend fun refreshStatus()

    suspend fun setNearbyEnabled(enabled: Boolean)

    suspend fun startFromSettings(streaming: StreamingSettings)

    suspend fun exportPairing(address: String, output: File)

    suspend fun stopSharing()

    /** Fire-and-forget stop; quit paths use [stopSharingAndWait] instead. */
    fun stop()

    /**
     * Synchronous teardown for quit paths: waits (up to [timeoutMs]) for an
     * in-flight start to release the sharing mutex so the freshly launched
     * agent is destroyed too, then destroys it. Must complete before
     * exitApplication runs, or the agent is orphaned.
     */
    fun stopSharingAndWait(timeoutMs: Long = 5_000L)

    companion object {
        @Volatile
        private var installed: DesktopHostLauncher? = null

        /** Installs the desktop app's launcher; must run before the UI starts. */
        fun install(launcher: DesktopHostLauncher) {
            installed = launcher
        }

        /** The installed launcher; sharing UI fails fast when the app forgot to install one. */
        val current: DesktopHostLauncher
            get() = installed ?: error("DesktopHostLauncher is not installed; the desktop app must install it at startup.")
    }
}
