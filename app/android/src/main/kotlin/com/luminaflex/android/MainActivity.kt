package com.luminaflex.android

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import org.koin.core.context.GlobalContext
import com.luminaflex.engine.platform.initPlatformContext
import com.luminaflex.eventlog.initEventLogContext
import com.luminaflex.ui.LuminaApp
import com.luminaflex.ui.di.startLuminaKoin
import com.luminaflex.ui.platform.bindSessionPictureInPictureHandler
import com.luminaflex.ui.platform.initClipboardContext
import com.luminaflex.ui.platform.initHostPreviewContext
import com.luminaflex.ui.platform.initLuminaConfigStorage
import com.luminaflex.ui.security.bindBiometricActivity
import org.koin.android.ext.koin.androidContext

class MainActivity : FragmentActivity() {
    private var sessionActive = false
    private var deepLinkRevision by mutableStateOf(0)
    private var initialDeepLink by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialDeepLink = intent?.dataString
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
    }
}
