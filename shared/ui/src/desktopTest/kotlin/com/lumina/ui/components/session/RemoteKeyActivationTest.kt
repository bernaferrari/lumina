package com.lumina.ui.components.session

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_enter
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class)
class RemoteKeyActivationTest {
    @Test
    fun explicitKeyActivationWorksBeforeWindowFocusArrives() {
        val batches = mutableListOf<List<SunshineInputEvent>>()
        val scene = ImageComposeScene(500, 300, Density(1f)) {
            CompositionLocalProvider(
                LocalWindowInfo provides object : WindowInfo {
                    override val isWindowFocused = false
                },
            ) {
                LuminaTheme(darkTheme = true) { RemoteKeyAccessory("desktop", true, batches::add) }
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        try {
            Snapshot.sendApplyNotifications()
            repeat(4) { scene.render() }
            val enter = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }.single {
                it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.session_enter)) == true &&
                    it.config.getOrNull(SemanticsActions.OnClick) != null
            }
            enter.config[SemanticsActions.OnClick].action!!.invoke()
            assertEquals<List<List<SunshineInputEvent>>>(
                listOf(listOf(SunshineInputEvent.Key(0x0D, true), SunshineInputEvent.Key(0x0D, false))),
                batches,
            )
        } finally {
            scene.close()
        }
    }
}
