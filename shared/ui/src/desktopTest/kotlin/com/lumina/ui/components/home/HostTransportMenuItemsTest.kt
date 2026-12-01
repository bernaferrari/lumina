package com.lumina.ui.components.home

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.TransportPreference
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@OptIn(ExperimentalComposeUiApi::class)
class HostTransportMenuItemsTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test
    fun exactlyOnePersistedPreferenceIsSelectedAndChangingItMovesTheCheck() {
        val selected = mutableStateOf(TransportPreference.WEBRTC)
        val developerMode = mutableStateOf(true)
        var requested: TransportPreference? = null
        val scene = ImageComposeScene(480, 400, Density(1f)) {
            LuminaTheme {
                Column {
                    HostTransportMenuItems(selected.value, developerMode.value) { requested = it }
                }
            }
        }
        try {
            fun render() {
                Snapshot.sendApplyNotifications()
                scene.render(System.nanoTime())
            }
            fun options() = scene.semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }
                .filter { it.config.getOrNull(SemanticsProperties.Selected) != null }
            fun assertSelection(expected: TransportPreference) {
                val checked = options().filter { it.config[SemanticsProperties.Selected] }
                assertEquals(1, checked.size)
                val text = descendants(checked.single()).flatMap {
                    it.config.getOrNull(SemanticsProperties.Text).orEmpty()
                }.map { it.text }
                assertEquals(listOf(l10n(expected.settingsLabel)), text)
            }
            render()
            assertEquals(TransportPreference.entries.size, options().size)
            assertSelection(TransportPreference.WEBRTC)
            val automatic = options().first()
            assertNotNull(automatic.config.getOrNull(SemanticsActions.OnClick)?.action).invoke()
            assertEquals(TransportPreference.AUTO, requested)
            // A click requests persistence; only confirmed state changes the indicator.
            render()
            assertSelection(TransportPreference.WEBRTC)
            selected.value = requested!!
            render()
            assertSelection(TransportPreference.AUTO)
            selected.value = TransportPreference.MOQ
            developerMode.value = false
            render()
            assertEquals(3, options().size)
            assertSelection(TransportPreference.AUTO)
        } finally {
            scene.close()
        }
    }
}
