package com.lumina.android

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Bundle
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import com.lumina.ui.LuminaApp
import com.lumina.ui.platform.bindSessionPictureInPictureHandler

class MainActivity : FragmentActivity() {
    private val autoPictureInPicture = AutoPictureInPicturePolicy()
    private var launchLink by mutableStateOf(LaunchLink(link = null, revision = 0))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchLink = LaunchLink.atCreate(restoringState = savedInstanceState != null, data = intent?.dataString)
        if (launchLink.link != null) {
            // Consume the VIEW intent once so a later recreation cannot replay it.
            setIntent(intent.setData(null))
        }
        enableEdgeToEdge()
        bindSessionPictureInPictureHandler { active -> setSessionPictureInPictureActive(active) }

        setContent {
            LuminaApp(initialDeepLink = launchLink.link, deepLinkRevision = launchLink.revision)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        launchLink = launchLink.onNewIntent(intent.dataString)
        setIntent(intent)
    }

    fun setSessionPictureInPictureActive(active: Boolean) {
        autoPictureInPicture.sessionActive = active
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (autoPictureInPicture.onUserLeaveHint()) {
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
        autoPictureInPicture.onPictureInPictureModeChanged(isInPictureInPictureMode)
    }
}
