package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_sign_in_required
import com.lumina.ui.testing.l10n
import com.lumina.ui.theme.LuminaTheme
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalComposeUiApi::class)
class SessionChromeTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

    @Test fun pendingSessionHasOnlyNavigationAndDetailsWithHonestAuthStatus() {
        for ((width, height) in listOf(390 to 780, 1100 to 720)) {
            var back = 0
            var details = 0
            val scene = ImageComposeScene(width, height, Density(1f)) {
                LuminaTheme {
                    Surface(color = MaterialTheme.colorScheme.background) {
                        Box(Modifier.fillMaxSize().padding(12.dp)) {
                            SessionHeaderBar(
                                title = "Bernardo’s MacBook Pro",
                                connectionStatus = ConnectionStatus.CONNECTING,
                                onBack = { back++ },
                                onToggleToolbar = { error("Unavailable during sign-in") },
                                toolbarVisible = true,
                                onConnectionDetails = { details++ },
                                awaitingAuthentication = true,
                                companionAvailable = false,
                            )
                            SessionConnectionStage(ConnectionStatus.CONNECTING, true, {}, Modifier.fillMaxSize().padding(top = 80.dp))
                        }
                    }
                }
            }
            try {
                val image = scene.render(System.nanoTime())
                val nodes = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
                val texts = nodes.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                assertTrue(l10n(Res.string.session_sign_in_required) in texts)
                assertFalse(texts.any { it.contains("0 ms") || it.contains("Unknown") })
                val buttons = nodes.filter { it.config.getOrNull(SemanticsActions.OnClick) != null }
                assertEquals(2, buttons.size)
                buttons.forEach { it.config[SemanticsActions.OnClick].action!!.invoke() }
                assertEquals(1, back)
                assertEquals(1, details)
                System.getenv("LUMINA_ONBOARDING_SCREENSHOTS")?.let { path ->
                    File(path).mkdirs()
                    File(path, "session-pending-$width.png").writeBytes(image.encodeToData()!!.bytes)
                }
            } finally {
                scene.close()
            }
        }
    }
}
