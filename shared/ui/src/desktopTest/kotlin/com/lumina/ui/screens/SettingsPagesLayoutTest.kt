package com.lumina.ui.screens

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.settings.SettingsAdvancedPage
import com.lumina.ui.components.settings.SettingsAppPage
import com.lumina.ui.components.settings.SettingsNetworkPage
import com.lumina.ui.components.settings.SettingsOverviewPage
import com.lumina.ui.components.settings.SettingsSecurityPage
import com.lumina.ui.components.settings.SettingsStreamingPage
import com.lumina.ui.components.settings.SettingsTrustedDevicesPage
import com.lumina.ui.res.Res
import com.lumina.ui.res.aui_picture_quality_summary
import com.lumina.ui.res.settings_resolution_cap
import com.lumina.ui.res.ui_optional_ceiling_for_slower_connections__3d618d
import com.lumina.ui.res.ui_soften_a_resized_picture_turn_off_for_pi_fe9b3c
import com.lumina.ui.res.ux_advanced_video
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.HomeSettingsState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Every settings page renders inside its column at phone and desktop widths. */
@OptIn(ExperimentalComposeUiApi::class)
class SettingsPagesLayoutTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun pictureSettingsExplainNextConnectionAndImmediateScaling() {
        val scene = ImageComposeScene(1100, 1800, Density(1f)) {
            LuminaTheme {
                Column(Modifier.widthIn(max = 680.dp)) {
                    settingsPage(SettingsPage.Streaming, HomeSettingsState())
                }
            }
        }
        try {
            Snapshot.sendApplyNotifications()
            scene.render().close()
            val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue(l10n(Res.string.aui_picture_quality_summary, "Adjusts automatically") in texts)
            assertFalse(l10n(Res.string.settings_resolution_cap) in texts, "Optional ceilings do not compete with picture choices")
            val advanced = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .single { node ->
                    node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == l10n(Res.string.ux_advanced_video) } &&
                        node.config.getOrNull(SemanticsActions.OnClick) != null
                }
            advanced.config[SemanticsActions.OnClick].action!!.invoke()
            Snapshot.sendApplyNotifications()
            scene.render().close()
            val expandedTexts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
            assertTrue(l10n(Res.string.ui_optional_ceiling_for_slower_connections__3d618d) in expandedTexts)
            assertTrue(l10n(Res.string.ui_soften_a_resized_picture_turn_off_for_pi_fe9b3c) in texts)
        } finally {
            scene.close()
        }
    }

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
                            Column(
                                Modifier.widthIn(max = 680.dp).fillMaxHeight().verticalScroll(ScrollState(0))
                                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 40.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                settingsPage(page, settings)
                            }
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

    /** The router itself needs the live view model, so the layout pin renders each page directly. */
    @Composable
    private fun settingsPage(page: SettingsPage, settings: HomeSettingsState) {
        when (page) {
            SettingsPage.Updates -> com.lumina.ui.platform.PlatformUpdateSettings()
            SettingsPage.Overview -> SettingsOverviewPage(
                settings = settings,
                onPageChanged = {},
                onOpenSavedComputers = null,
                onAutoFindDevicesChanged = {},
                updateSetting = {},
            )

            SettingsPage.Streaming -> SettingsStreamingPage(
                settings = settings,
                updateSetting = {},
                onStreamQualityChanged = {},
                onHighQualityColorChanged = {},
                onSmoothScalingChanged = {},
            )

            SettingsPage.Network -> SettingsNetworkPage(
                settings = settings,
                savedRelayUrl = settings.relayUrl,
                relayError = null,
                onRelayUrlChanged = {},
                onRelayUrlApplied = {},
                onRelayUrlRemoved = {},
                onTailscaleChanged = {},
                onTransportPreferenceChanged = {},
                updateSetting = {},
            )

            SettingsPage.Security -> SettingsSecurityPage(
                settings = settings,
                updateSetting = {},
                onAllowCidrListChanged = {},
                onAllowCidrListApplied = {},
                onRequirePinChanged = {},
                onSetPinRequested = {},
            )

            SettingsPage.TrustedDevices -> SettingsTrustedDevicesPage(
                settings = settings,
                onTrustLastConnectedHost = {},
                onRemoveTrustedHost = {},
            )

            SettingsPage.App -> SettingsAppPage(
                settings = settings,
                updateSetting = {},
                showHostNotificationToggle = true,
            )

            SettingsPage.Advanced -> SettingsAdvancedPage(
                settings = settings,
                updateSetting = {},
                onExportConfigYaml = {},
            )
        }
    }
}
