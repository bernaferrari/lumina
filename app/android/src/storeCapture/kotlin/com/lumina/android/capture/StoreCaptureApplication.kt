package com.lumina.android.capture

import android.app.Application
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.platform.initPlatformContext
import com.lumina.eventlog.initEventLogContext
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.platform.initLuminaConfigStorage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext
import java.io.File
import java.security.MessageDigest

/**
 * Store-capture build only (its own application ID). Starts the app's normal dependency graph,
 * then on first start saves two fictional computers through the app's own pairing import (the
 * path a scanned QR code takes) so Home has a believable list beside the real, paired Omarchy
 * host the screenshots are taken from. It writes a marker the capture script waits for.
 * MainActivity sees Koin already running and leaves it alone.
 */
class StoreCaptureApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        initPlatformContext(this)
        initEventLogContext(this)
        initLuminaConfigStorage(this)
        startLuminaKoin { androidContext(this@StoreCaptureApplication) }
        val marker = File(filesDir, "storecapture-seeded")
        if (!marker.exists()) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                runCatching { seed() }
                    .onSuccess { marker.writeText("ok") }
                    .onFailure { Log.e("StoreCapture", "Seeding failed", it) }
            }
        }
    }

    private suspend fun seed() {
        val koin = GlobalContext.get()
        val pairing = koin.get<PairingImportCoordinator>()
        val ids = listOf(
            Triple("Travel Laptop", "192.168.1.52:4433", "view,input,clipboard,file_transfer"),
            Triple("Homelab", "100.92.14.7:4433", "view,input"),
        ).map { (name, address, scopes) ->
            // A fixed, fictional identity per computer: the SHA-256 a host would put in its QR code.
            val fingerprint = MessageDigest.getInstance("SHA-256").digest("lumina-store-capture:$name".toByteArray())
            val f = Base64.encodeToString(fingerprint, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val credential = "capture-${name.lowercase().replace(' ', '-')}"
            pairing.importPairing("lumina://pair?n=${Uri.encode(name)}&a=$address&f=$f&c=$credential&d=pixel-studio&p=$scopes").getOrThrow().id
        }
        val now = System.currentTimeMillis()
        koin.get<ConfigRepository>().updateConfig { config ->
            config.copy(
                app = config.app.copy(onboardingCompleted = true),
                viewer = config.viewer.copy(
                    liftHintSeen = true,
                    // A believable history for Home's Recent list: the laptop this morning, the homelab last week.
                    lastConnectedAt = config.viewer.lastConnectedAt + mapOf(ids[0] to now - 5 * HOUR, ids[1] to now - 6 * DAY),
                ),
                // Only the paired computers: nothing else on the capture machine's network shows up.
                connectivity = config.connectivity.copy(mdnsDiscovery = false),
            )
        }
    }
}

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR
