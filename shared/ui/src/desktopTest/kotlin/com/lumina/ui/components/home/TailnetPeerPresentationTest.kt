package com.lumina.ui.components.home

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.ui.res.Res
import com.lumina.ui.res.home_computer
import com.lumina.ui.res.home_device_kind
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.resolve
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class TailnetPeerPresentationTest {
    private val peer = RemoteHost(
        id = "unverified-phone",
        displayName = "S25 de Bernardo",
        // The probe requires a platform value but has no OS metadata.
        platform = Platform.LINUX,
        address = "100.64.0.2",
        path = ConnectivityPath.TAILSCALE,
        presence = HostPresence.discovered(DiscoverySighting.TAILNET_PEER, HostRouteKind.TAILNET_UNKNOWN),
    )
    private val computer = peer.copy(
        id = "paired-computer",
        displayName = "Omarchy",
        presence = peer.presence.verifiedReachable(1_700_000_000_000L, HostRouteKind.TAILNET_DIRECT),
    )

    private fun RemoteHost.searchEntry(onConnect: () -> Unit) = runBlocking {
        computerSearchEntry(friendlyPlatformLabel(this@searchEntry).resolve(), getString(Res.string.home_device_kind), onConnect)
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.unmergedRootSemanticsNode) }
    private fun SemanticsNode.hasText(text: String) = config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        render(System.nanoTime())
    }

    @Test
    fun homeDoesNotInventAComputerForTailnetPresenceAndKeepsVerifiedHostsVisible() {
        val connected = mutableListOf<String>()
        val scene = ImageComposeScene(900, 600, Density(1f)) {
            LuminaTheme {
                OmarchyHome(listOf(peer, computer), onAdd = {}, onConnect = { connected.add(it.id) }, desktopLayout = true)
            }
        }
        try {
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText("Tailscale device · On your tailnet") })
            assertTrue(scene.nodes().any { it.hasText("Linux PC · Tailscale") })
            for (host in listOf(peer, computer)) {
                val row = scene.nodes().first {
                    it.config.getOrNull(SemanticsActions.OnClick) != null && descendants(it).any { node -> node.hasText(host.displayName) }
                }
                row.config[SemanticsActions.OnClick].action!!.invoke()
            }
            assertEquals(listOf(peer.id, computer.id), connected, "Presentation must keep the existing explicit-address handoff")
            assertSame(OmarchyHomeIcons.Route, peer.homeDeviceIcon())
            // A verified host shows its platform: a Linux machine named "Omarchy" gets the Omarchy mark.
            assertSame(OmarchyHomeIcons.OmarchyMark, computer.homeDeviceIcon())
        } finally {
            scene.close()
        }
    }

    @Test
    fun searchUsesTheSameGenericDevicePresentationAndRetainsTheConnectionAction() {
        val calls = mutableListOf<String>()
        val entry = peer.searchEntry { calls.add(peer.id) }
        assertEquals("Tailscale device · 100.64.0.2", entry.detail)
        assertSame(OmarchyHomeIcons.Route, entry.icon)
        val scene = ImageComposeScene(900, 650, Density(1f)) {
            LuminaTheme {
                ComputerSearchDialog(listOf(entry), onDismiss = { calls.add("dismiss") }, onAdd = {})
            }
        }
        try {
            scene.draw()
            scene.draw()
            assertTrue(scene.nodes().any { it.hasText(l10n(Res.string.home_device_kind)) })
            assertFalse(scene.nodes().any { it.hasText(l10n(Res.string.home_computer)) })
            assertTrue(scene.nodes().any { it.hasText(entry.detail) })
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp))
            scene.draw()
            assertEquals(listOf("dismiss", peer.id), calls)
        } finally {
            scene.close()
        }
    }

    @Test
    fun previouslyVerifiedOfflinePeerKeepsItsKnownDeviceKind() {
        val phone = peer.copy(platform = Platform.ANDROID, presence = peer.presence.verifiedOffline(1_700_000_000_000L))
        val entry = phone.searchEntry {}
        assertEquals("Android phone · 100.64.0.2", entry.detail)
        assertEquals(null, entry.kindLabel)
        assertSame(OmarchyHomeIcons.Phone, entry.icon)
    }

    @Test
    fun offlineUnverifiedPeerStillUsesTheGenericNetworkPresentation() {
        val offline = peer.copy(presence = peer.presence.copy(discoverySighting = DiscoverySighting.NOT_SIGHTED))
        assertEquals("Tailscale device · 100.64.0.2", offline.searchEntry {}.detail)
        assertSame(OmarchyHomeIcons.Route, offline.homeDeviceIcon())
    }
}
