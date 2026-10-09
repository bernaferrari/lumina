package com.lumina.android

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import com.lumina.engine.platform.initPlatformContext
import com.lumina.eventlog.initEventLogContext
import com.lumina.ui.LuminaApp
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.platform.InterruptedReceivedSavesRecovery
import com.lumina.ui.platform.bindSessionPictureInPictureHandler
import com.lumina.ui.platform.initClipboardContext
import com.lumina.ui.platform.initHostPreviewContext
import com.lumina.ui.platform.initLuminaConfigStorage
import com.lumina.ui.security.bindBiometricActivity
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.GlobalContext

class MainActivity : FragmentActivity() {
    private var sessionActive = false

    /** Set when the user leaves PiP; consumed by the next [onUserLeaveHint] so an explicit exit isn't undone by auto-PiP. */
    private var suppressNextAutoPip = false
    private var deepLinkRevision by mutableStateOf(0)
    private var initialDeepLink by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            // Cold start only: consume the VIEW intent once — a recreation
            // re-delivers the original intent, which would re-route the app
            // through the deep link on every rotation or process restart.
            intent?.dataString?.let { link ->
                initialDeepLink = link
                setIntent(intent.setData(null))
            }
        }
        enableEdgeToEdge()
        bindBiometricActivity(this)
        initPlatformContext(this)
        initEventLogContext(this)
        initLuminaConfigStorage(this)
        initClipboardContext(this)
        initHostPreviewContext(this)
        bindSessionPictureInPictureHandler { active -> setSessionPictureInPictureActive(active) }

        if (GlobalContext.getOrNull() == null) {
            startLuminaKoin { androidContext(applicationContext) }
        }

        setContent {
            LuminaApp(initialDeepLink = initialDeepLink, deepLinkRevision = deepLinkRevision)
            InterruptedReceivedSavesRecovery()
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        deepLinkRevision++
        initialDeepLink = intent.dataString
        setIntent(intent)
    }

    fun setSessionPictureInPictureActive(active: Boolean) {
        sessionActive = active
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (suppressNextAutoPip) {
            // The user explicitly left PiP; honor that instead of bouncing
            // them straight back in.
            suppressNextAutoPip = false
            return
        }
        if (sessionActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val params =
                PictureInPictureParams
                    .Builder()
                    .setAspectRatio(Rational(16, 9))
                    .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        com.lumina.ui.platform.PictureInPicture.active = isInPictureInPictureMode
        if (!isInPictureInPictureMode) {
            suppressNextAutoPip = true
        }
    }
}
