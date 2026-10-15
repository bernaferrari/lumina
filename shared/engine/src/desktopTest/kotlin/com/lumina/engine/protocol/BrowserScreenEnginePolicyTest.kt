package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.TransportType
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** Connected-state method admission fixtures only; no native connection, network or media claim. */
class BrowserScreenEnginePolicyTest {
    @Test
    fun connectedBrowserAuthorityRejectsEveryUnsupportedRemoteControlBeforeNativeDispatch() = runBlocking {
        val engine = WebRtcProtocolEngine(RustEngineBridge())
        // These fields model the post-connect state. Reflection avoids a public
        // test setter and deliberately does not pretend to negotiate a session.
        engine.javaClass.getDeclaredField("pairingAuthority").apply { isAccessible = true }
            .set(engine, PairingAuthorityKind.BROWSER_SCREEN)
        engine.javaClass.getDeclaredField("isConnected").apply { isAccessible = true }.setBoolean(engine, true)
        listOf(
            engine.sendInputEvent(InputEvent.MouseMove(1, 1)),
            engine.sendTextInput("text"),
            engine.sendPasteText("text"),
            engine.sendClipboard(ClipboardPayload(text = "text")),
            engine.requestFileTransfer(FileTransferRequest("local.txt", TransferDirection.UPLOAD)),
            engine.sendCollaboratorCursor("participant", "name", 0.5f, 0.5f, true),
            engine.sendPowerAction(PowerAction.LOCK),
            engine.selectDisplay(1),
            engine.sendStreamConfig(1920, 1080, 4_000, 60, "srgb"),
            engine.startAudio(),
            engine.stopAudio(),
            engine.sendAudioFrame(AudioFrame(ByteArray(0), 48_000, 2, 0)),
            engine.sendPermissionRequest("input", "elevate browser role"),
            engine.sendChat("chat"),
            engine.captureScreenshot(),
            engine.sendWhiteboard("[]"),
            engine.requestSwitchSides(),
            engine.sendSessionTransfer("transfer", "a", "b", null),
            engine.startVpnTunnel("{}"),
            engine.stopVpnTunnel(),
            engine.openTcpTunnel(8080),
            engine.closeTcpTunnel("tunnel"),
            engine.listTcpTunnels(),
            engine.setReverseScroll(true),
        ).forEach { result -> assertIs<UnsupportedProtocolOperation>(result.exceptionOrNull()) }
    }

    @Test
    fun browserAuthorityCannotBypassNativeCertificateHandlingWithElevatedOrInconsistentSessionCapabilities() = runBlocking {
        val viewOnly = Capability(
            transport = TransportType.WEBRTC,
            bidirectionalAudio = false,
            bidirectionalVideo = false,
            fileTransfer = false,
            clipboardFiles = false,
            collaboration = false,
            recording = false,
            printing = false,
        )
        val session = NegotiatedSession(
            sessionId = "fixture", role = SessionRole.VIEWER, hostCapabilities = viewOnly, clientCapabilities = viewOnly, agreed = viewOnly,
            relayEndpoint = "https://relay.example.test", relayToken = "routing-token", e2eeCredential = "independent-endpoint-key",
            pairingAuthority = PairingAuthorityKind.BROWSER_SCREEN,
        )
        val invalid = listOf(
            session.copy(role = SessionRole.HOST),
            session.copy(agreed = viewOnly.copy(transport = TransportType.QUIC)),
            session.copy(agreed = viewOnly.copy(e2ee = false)),
            session.copy(agreed = viewOnly.copy(bidirectionalAudio = true)),
            session.copy(agreed = viewOnly.copy(bidirectionalVideo = true)),
            session.copy(agreed = viewOnly.copy(fileTransfer = true)),
            session.copy(agreed = viewOnly.copy(clipboardFiles = true)),
            session.copy(agreed = viewOnly.copy(collaboration = true)),
            session.copy(agreed = viewOnly.copy(recording = true)),
            session.copy(agreed = viewOnly.copy(printing = true)),
            session.copy(e2eeCredential = session.relayToken),
            session.copy(e2eeCredential = null),
            session.copy(certPath = "native-host.der"),
            session.copy(hostCertB64 = "not-a-browser-certificate"),
            session.copy(hostAddress = "192.0.2.1:4433"),
        )
        invalid.forEach { candidate ->
            val engine = WebRtcProtocolEngine(RustEngineBridge())
            assertIs<IllegalArgumentException>(engine.connect(candidate).exceptionOrNull())
            assertFalse(engine.isConnected)
        }
    }
}
