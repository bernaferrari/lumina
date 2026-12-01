package com.lumina.android

import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.fragment.app.FragmentActivity
import com.lumina.ui.LuminaApp
import com.lumina.ui.platform.SessionWindowHostPolicy
import com.lumina.ui.security.AppLockSession
import org.koin.core.context.GlobalContext

class MainActivity :
    FragmentActivity(),
    SessionWindowHostPolicy {
    private val autoPictureInPicture = AutoPictureInPicturePolicy()
    private var protectedSessionVisible = false
    private var pipPictureWidth = 0
    private var pipPictureHeight = 0
    private var pipAspectWidth = 0
    private var pipAspectHeight = 0
    private var launchLink by mutableStateOf(LaunchLink(link = null, revision = 0))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchLink = LaunchLink.atCreate(restoringState = savedInstanceState != null, data = intent?.dataString)
        if (launchLink.link != null) {
            // Consume the VIEW intent once so a later recreation cannot replay it.
            setIntent(intent.setData(null))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            com.lumina.ui.platform.PictureInPicture.active = isInPictureInPictureMode
        }
        enableEdgeToEdge()
        setContent {
            LuminaApp(initialDeepLink = launchLink.link, deepLinkRevision = launchLink.revision)
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val incoming = intent.dataString
        launchLink = launchLink.onNewIntent(incoming)
        setIntent(if (incoming != null) android.content.Intent(intent).setData(null) else intent)
    }

    override fun updateSessionWindow(connected: Boolean, appLockRequired: Boolean, pictureSize: androidx.compose.ui.unit.IntSize?) {
        pipPictureWidth = pictureSize?.width ?: 0
        pipPictureHeight = pictureSize?.height ?: 0
        autoPictureInPicture.sessionActive = pictureInPictureEligible(connected, appLockRequired, pictureSize)
        protectedSessionVisible = connected && appLockRequired
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            isInPictureInPictureMode &&
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE) &&
            pictureInPictureEligible(connected, appLockRequired, pictureSize)
        ) {
            val aspect = clampedPictureInPictureAspect(pipPictureWidth, pipPictureHeight)
            if (aspect.width != pipAspectWidth || aspect.height != pipAspectHeight) {
                pipAspectWidth = aspect.width
                pipAspectHeight = aspect.height
                runCatching { setPictureInPictureParams(pictureParams(aspect)) }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity && protectedSessionVisible) GlobalContext.getOrNull()?.getOrNull<AppLockSession>()?.lock()
    }

    override fun onPause() {
        super.onPause()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && protectedSessionVisible) {
            GlobalContext.getOrNull()?.getOrNull<AppLockSession>()?.lock()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (autoPictureInPicture.onUserLeaveHint() &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            val aspect = clampedPictureInPictureAspect(pipPictureWidth, pipPictureHeight)
            pipAspectWidth = aspect.width
            pipAspectHeight = aspect.height
            val params = pictureParams(aspect)
            com.lumina.ui.platform.PictureInPicture.active = true
            val entered = runCatching { enterPictureInPictureMode(params) }.getOrElse { false }
            com.lumina.ui.platform.PictureInPicture.active = pictureInPictureActiveAfterAdmission(entered, isInPictureInPictureMode)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pictureParams(aspect: PictureInPictureAspect): PictureInPictureParams =
        PictureInPictureParams
            .Builder()
            .setAspectRatio(Rational(aspect.width, aspect.height))
            .build()

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        com.lumina.ui.platform.PictureInPicture.active = isInPictureInPictureMode
        autoPictureInPicture.onPictureInPictureModeChanged(isInPictureInPictureMode)
    }
}
