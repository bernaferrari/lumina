package com.lumina.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.HomeSettingsState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Every settings page renders inside its column at phone and desktop widths. */
@OptIn(ExperimentalComposeUiApi::class)
class SettingsPagesLayoutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun everyPageStaysWithinItsColumn() {
        for (page in SettingsPage.entries) {
            // Developer diagnostics read live services, so that one panel stays out of the render.
            val settings =
                HomeSettingsState(developerMode = page != SettingsPage.Advanced, hasPinSet = true, requirePin = true, frameRateLock = true)
            for ((width, height) in listOf(390 to 1400, 1100 to 1400)) {
                val scene = ImageComposeScene(width, height, Density(1f)) {
                    LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:miasma")!!.colorScheme()) {
                        Box(
                            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            SettingsBody(
                                page = page, onPageChanged = {}, settings = settings, showHostNotificationToggle = true,
                                onAutoFindDevicesChanged = {}, onAutoConnectChanged = {}, onTailscaleChanged = {},
                                onPhoneViewportChanged = {}, onHostNotificationChanged = {}, onThemeChanged = {}, onAccentChanged = {},
                                onStreamQualityChanged = {}, onHighQualityColorChanged = {}, onSmoothScalingChanged = {},
                                onFrameRateLockChanged = {}, onTargetFpsChanged = {}, onRequirePinChanged = {}, onSetPinRequested = {},
                                onBiometricUnlockChanged = {}, onAuditLoggingChanged = {}, onDeveloperModeChanged = {},
                                onMenuBarIconChanged = {}, onHideDockWhenBackgroundedChanged = {}, onTurnUrlChanged = {},
                                onTurnUsernameChanged = {}, onTurnCredentialChanged = {}, onCollaborationChanged = {},
                                onAiAssistChanged = {}, onPrintingChanged = {}, onHotCornersChanged = {},
                                onOnDisconnectActionChanged = {}, onTrustLastConnectedHost = {}, onRemoveTrustedHost = {},
                                modifier = Modifier.widthIn(max = 680.dp),
                            )
                        }
                    }
                }
                try {
                    Snapshot.sendApplyNotifications()
                    val image = scene.render(System.nanoTime())
                    System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { directory ->
                        File(directory).mkdirs()
                        File(directory, "settings-${page.route}-$width.png").writeBytes(image.encodeToData()!!.bytes)
                    }
                    val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                        .filter { it.config.getOrNull(SemanticsProperties.Text) != null }
                    assertTrue(texts.isNotEmpty(), "${page.route} renders content")
                    texts.forEach { node ->
                        assertTrue(
                            node.boundsInRoot.right <= width + 0.5f,
                            "${page.route} text stays inside $width: ${node.config[SemanticsProperties.Text]}",
                        )
                    }
                } finally {
                    scene.close()
                }
            }
        }
    }
}
