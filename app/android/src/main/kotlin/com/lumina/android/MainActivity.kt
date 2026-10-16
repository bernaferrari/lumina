package com.lumina.android

import android.app.AlertDialog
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.lumina.engine.platform.initPlatformContext
import com.lumina.engine.security.CredentialRecovery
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
import kotlinx.coroutines.launch
import org.koin.core.context.GlobalContext

class MainActivity : FragmentActivity() {
    private val autoPictureInPicture = AutoPictureInPicturePolicy()
    private var launchLink by mutableStateOf(LaunchLink(link = null, revision = 0))
    private var credentialRecoveryDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchLink = LaunchLink.atCreate(restoringState = savedInstanceState != null, data = intent?.dataString)
        if (launchLink.link != null) {
            // Consume the VIEW intent once so a later recreation cannot replay it.
            setIntent(intent.setData(null))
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
            LuminaApp(initialDeepLink = launchLink.link, deepLinkRevision = launchLink.revision)
            InterruptedReceivedSavesRecovery()
        }
        explainLostPairingsOnce()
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

    override fun onDestroy() {
        credentialRecoveryDialog?.dismiss()
        credentialRecoveryDialog = null
        super.onDestroy()
    }

    /**
     * A restored backup or reset Keystore replaces the device credential key, and pairings sealed
     * with the old key can no longer be opened. Say so once rather than letting them vanish.
     */
    private fun explainLostPairingsOnce() {
        val notice = CredentialRecovery.notice(this)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                notice.pending.collect { pending ->
                    if (pending && credentialRecoveryDialog == null) {
                        credentialRecoveryDialog =
                            AlertDialog
                                .Builder(this@MainActivity)
                                .setTitle(R.string.lumina_credentials_reset_title)
                                .setMessage(R.string.lumina_credentials_reset_message)
                                .setPositiveButton(android.R.string.ok, null)
                                .setOnDismissListener {
                                    credentialRecoveryDialog = null
                                    notice.acknowledge()
                                }.show()
                    }
                }
            }
        }
    }
}
