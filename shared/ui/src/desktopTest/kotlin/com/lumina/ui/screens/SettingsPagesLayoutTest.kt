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
import androidx.compose.runtime.mutableStateOf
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
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.TransportPreference
import com.lumina.ui.components.settings.SettingsAdvancedPage
import com.lumina.ui.components.settings.SettingsAppPage
import com.lumina.ui.components.settings.SettingsNetworkPage
import com.lumina.ui.components.settings.SettingsOverviewPage
import com.lumina.ui.components.settings.SettingsSecurityPage
import com.lumina.ui.components.settings.SettingsStreamingPage
import com.lumina.ui.components.settings.SettingsTrustedDevicesPage
import com.lumina.ui.res.Res
import com.lumina.ui.res.aui_picture_quality_summary
import com.lumina.ui.res.aui_transport_auto_summary
import com.lumina.ui.res.aui_transport_moq_summary
import com.lumina.ui.res.lumina_theme
import com.lumina.ui.res.settings_resolution_cap
import com.lumina.ui.res.ui_optional_ceiling_for_slower_connections__3d618d
import com.lumina.ui.res.ui_soften_a_resized_picture_turn_off_for_pi_fe9b3c
import com.lumina.ui.res.ux_advanced_transport
import com.lumina.ui.res.ux_advanced_video
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.HomeSettingsState
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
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

    @Test fun savedExperimentalTransportExplainsTheEffectiveChoice() {
        for (developerMode in listOf(false, true)) {
            val scene = ImageComposeScene(390, 1400, Density(1f)) {
                LuminaTheme {
                    Column {
                        settingsPage(
                            SettingsPage.Network,
                            HomeSettingsState(developerMode = developerMode, transportPreference = TransportPreference.MOQ),
                        )
                    }
                }
            }
            try {
                scene.render().close()
                val disclosure = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text ->
                        text.text ==
                            l10n(Res.string.ux_advanced_transport)
                    } &&
                        it.config.getOrNull(SemanticsActions.OnClick) != null
                }
                disclosure.config[SemanticsActions.OnClick].action!!.invoke()
                Snapshot.sendApplyNotifications()
                scene.render().close()
                val texts = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                    .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertTrue(
                    l10n(if (developerMode) Res.string.aui_transport_moq_summary else Res.string.aui_transport_auto_summary) in texts,
                )
            } finally {
                scene.close()
            }
        }
    }

    @Test fun appearanceOpensTheGalleryOnDemandAndSavesThePaletteAndModeTogether() {
        val config = mutableStateOf(LuminaConfig())
        var writes = 0
        val scene = ImageComposeScene(390, 844, Density(1f)) {
            LuminaTheme {
                Column {
                    SettingsAppPage(
                        settings = HomeSettingsState(accent = config.value.app.accent, theme = config.value.app.theme),
                        updateSetting = { change ->
                            config.value = change(config.value)
                            writes++
                        },
                    )
                }
            }
        }
        fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
        fun SemanticsNode.hasText(label: String) = this.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
        fun draw() {
            Snapshot.sendApplyNotifications()
            scene.render().close()
        }
        fun click(label: String) {
            nodes().first { it.config.getOrNull(SemanticsActions.OnClick) != null && descendants(it).any { node -> node.hasText(label) } }
                .config[SemanticsActions.OnClick].action!!.invoke()
            draw()
        }
        try {
            draw()
            assertFalse(nodes().any { it.hasText("Tokyo Night") })
            click(l10n(Res.string.lumina_theme))
            assertTrue(nodes().any { it.hasText("Gruvbox") })
            click("Tokyo Night")
            assertEquals(1, writes)
            assertEquals("omarchy:tokyo-night", config.value.app.accent)
            assertEquals("dark", config.value.app.theme)
            assertFalse(nodes().any { it.hasText("Gruvbox") })
            assertTrue(nodes().any { it.hasText("Tokyo Night") })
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
                onTrustHost = {},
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
