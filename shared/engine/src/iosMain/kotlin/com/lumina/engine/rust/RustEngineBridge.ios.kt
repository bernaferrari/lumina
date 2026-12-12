@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package com.lumina.engine.rust

import com.lumina.domain.model.Capability
import com.lumina.domain.model.RemoteDisplay
import com.lumina.engine.decode.SurfaceDecoderOwners
import com.lumina.engine.decode.VideoDecoderSurface
import com.lumina.engine.host.HostStreamRuntimeConfig
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.quality.QualityLock
import com.lumina.engine.runtime.RuntimeIdentityGate
import com.lumina.engine.runtime.RuntimeIdentityProvider
import com.lumina.engine.security.bindSecretCipherBackend
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaAudioDelegateProtocol
import lumina_ffi.LuminaChatDelegateProtocol
import lumina_ffi.LuminaClipboardDelegateProtocol
import lumina_ffi.LuminaCollabDelegateProtocol
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaFileTransferDelegateProtocol
import lumina_ffi.LuminaFrameDelegateProtocol
import lumina_ffi.LuminaMetricsDelegateProtocol
import lumina_ffi.cancelFileTransferWithId
import lumina_ffi.captureScreenshotAndReturnError
import lumina_ffi.companionRequestWithActionJson
import lumina_ffi.configureHostVideoWithCodec
import lumina_ffi.createHostInvitationWithLifetimeSeconds
import lumina_ffi.fetchDisplayListAndReturnError
import lumina_ffi.fetchRemoteDirectoryWithPath
import lumina_ffi.fileTransfersAndReturnError
import lumina_ffi.getDisplayListAndReturnError
import lumina_ffi.hostIsViewerConnected
import lumina_ffi.hostRelayAuthorizationWithSessionToken
import lumina_ffi.hostSendAudioWithSamples
import lumina_ffi.hostSendVideoPacketWithWidth
import lumina_ffi.hostStreamConfigDictionary
import lumina_ffi.hostTakeKeyframeRequest
import lumina_ffi.requestRemoteFileDownloadWithPath
import lumina_ffi.requestRemoteFolderDownloadWithPath
import lumina_ffi.requestSwitchSidesAndReturnError
import lumina_ffi.revokeHostInvitationAndReturnError
import lumina_ffi.selectDisplayConfirmedWithIndex
import lumina_ffi.selectDisplayWithIndex
import lumina_ffi.sendAudioWithSamples
import lumina_ffi.sendChatWithText
import lumina_ffi.sendClipboardPayloadWithText
import lumina_ffi.sendClipboardWithText
import lumina_ffi.sendCollabCursorWithParticipantId
import lumina_ffi.sendInputWithSerialized
import lumina_ffi.sendPowerActionWithAction
import lumina_ffi.sendSessionTransferWithTransferId
import lumina_ffi.sendStreamConfigWithMaxWidth
import lumina_ffi.setIncomingDirectoryWithPath
import lumina_ffi.setReverseScrollWithEnabled
import lumina_ffi.startAudioStreamAndReturnError
import lumina_ffi.startControlPumpWithClipboardDelegate
import lumina_ffi.startCursorPumpWithDelegate
import lumina_ffi.startDecodedFramePumpWithDelegate
import lumina_ffi.startFileTransferToWithPath
import lumina_ffi.startFileTransferWithPath
import lumina_ffi.startHostWithBindAddr
import lumina_ffi.startMetricsPumpWithDelegate
import lumina_ffi.startWebrtcControlPumpWithClipboardDelegate
import lumina_ffi.startWebrtcFramePumpWithFrameDelegate
import lumina_ffi.stopAudioStreamAndReturnError
import lumina_ffi.stopHostAndReturnError
import lumina_ffi.tcpTunnelCloseWithTunnelId
import lumina_ffi.tcpTunnelListAndReturnError
import lumina_ffi.tcpTunnelOpenWithLocalPort
import lumina_ffi.uploadFolderWithPath
import lumina_ffi.webrtcConnectHostWithSignalingUrl
import lumina_ffi.webrtcConnectViewerWithSignalingUrl
import lumina_ffi.webrtcDisconnectViewerAndReturnError
import lumina_ffi.webrtcIsConnected
import lumina_ffi.webrtcSendInputWithSerialized
import org.koin.core.annotation.Singleton
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.Foundation.create
import platform.darwin.NSObject
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
@Singleton
actual class RustEngineBridge actual constructor(private val expectedRuntimeIdentityProvider: RuntimeIdentityProvider) :
    NativeViewerTransport,
    NativeWebRtcBridge,
    NativeHostBridge,
    NativeFileBridge,
    NativeTunnelBridge,
    NativeSecretCipher {
    actual fun newViewerBridge(): RustEngineBridge = RustEngineBridge(expectedRuntimeIdentityProvider)

    private val serializer = RustBridgeSerializer()
    private val bridge = LuminaFfiBridge.newViewerBridge()
    private var presentation: VideoDecoderSurface.Registration? = null
    private val lifecycleLock = QualityLock()

    init {
        // Register the Rust credential AEAD as the domain's cipher the moment
        // the bridge exists. iOS has no fallback cipher: sealing or opening
        // before this point fails closed (see docs/UNIFFI_CREDENTIAL_AEAD.md).
        bindSecretCipherBackend(this::secretSeal, this::secretOpen)
    }

    actual override fun runtimeIdentity(): String = bridge.runtimeIdentity()

    actual override fun connectedEndpoint(): String? = bridge.connectedEndpoint()

    actual override fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String) = lifecycleLock.withLock {
        RuntimeIdentityGate.initialize(
            provider = expectedRuntimeIdentityProvider,
            nativeIdentity = { runtimeIdentity() },
            initializeNative = {
                presentation?.close()
                presentation = null
                IosFfiInterop.runBool("initialize") { errorPtr ->
                    bridge.initializeWithSessionId(sessionId, relayEndpoint, capabilitiesJson, errorPtr)
                }
                presentation = VideoDecoderSurface.register(
                    SurfaceDecoderOwners.next(),
                    attach = { surface, _, _ -> (surface as? lumina_ffi.LuminaGpuVideoView)?.let { bridge.attachGpuPresentView(it) } },
                    detach = { bridge.detachGpuPresentView() },
                )
            },
        )
    }

    actual override fun connect() {
        IosFfiInterop.runBool("connect") { errorPtr ->
            bridge.connectViewerAndReturnError(errorPtr)
        }
    }

    actual override fun disconnect() = lifecycleLock.withLock {
        presentation?.close()
        presentation = null
        IosFfiInterop.runBool("disconnect") { errorPtr ->
            bridge.disconnectViewerAndReturnError(errorPtr)
        }
    }

    actual override fun startCursorPump(callback: (RustRemoteCursor) -> Unit) {
        IosFfiInterop.runBool("startCursorPump") { errorPtr ->
            bridge.startCursorPumpWithDelegate(
                object : NSObject(), lumina_ffi.LuminaCursorDelegateProtocol {
                    override fun onRemoteCursorWithDisplayIndex(
                        displayIndex: UInt,
                        visible: Boolean,
                        x: Float,
                        y: Float,
                        width: UInt,
                        height: UInt,
                        hotspotX: UInt,
                        hotspotY: UInt,
                        rgba: NSData,
                        reset: Boolean,
                    ) {
                        callback(
                            RustRemoteCursor(
                                displayIndex.toInt(), visible, x, y, width.toInt(), height.toInt(),
                                hotspotX.toInt(), hotspotY.toInt(), rgba.toByteArray(), reset,
                            ),
                        )
                    }
                },
                error = errorPtr,
            )
        }
    }

    actual override fun startFramePump(callback: (RustVideoFrame) -> Unit) {
        val presentationId = lifecycleLock.withLock { checkNotNull(presentation).generation }
        IosFfiInterop.runBool("startFramePump") { errorPtr ->
            bridge.startDecodedFramePumpWithDelegate(
                object : NSObject(), LuminaFrameDelegateProtocol {
                    override fun onFrameWithWidth(width: UInt, height: UInt, timestampUs: ULong, rgba: NSData, stride: UInt) {
                        callback(
                            RustVideoFrame(
                                width = width.toInt(),
                                height = height.toInt(),
                                timestampUs = timestampUs.toLong(),
                                data = frameStaging.copyOf(rgba),
                                stride = stride.toInt(),
                                nativeSessionGeneration = presentationId,
                            ),
                        )
                    }
                },
                error = errorPtr,
            )
        }
    }

    /**
     * Single remaining per-frame copy on the iOS software-decode path.
     *
     * The Swift decoder hands each frame's `NSData` back as a zero-copy view
     * over decoder-owned staging memory (see `LuminaVideoDecoder.swift`): the
     * view is overwritten when the frame after next permutes into the same
     * buffer. This staging pool copies the bytes once into one of two
     * reusable Kotlin-owned buffers that alternate per frame, so frame N stays
     * readable while frame N+1 decodes into the other buffer — matching the
     * decoder's two-deep rotation. Downstream only ever needs the newest
     * frame (the frame sink is a conflated StateFlow and the Skia renderer
     * uploads synchronously during the draw phase), which is what keeps the
     * two-deep rotation safe. Buffers grow on dimension changes and are never
     * re-allocated frame-to-frame.
     */
    private val frameStaging = ReusableFrameStaging()

    actual override fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        IosFfiInterop.runBool("startMetricsPump") { errorPtr ->
            bridge.startMetricsPumpWithDelegate(
                object : NSObject(), LuminaMetricsDelegateProtocol {
                    override fun onMetricsWithLatencyMs(
                        latencyMs: Double,
                        fps: Double,
                        bitrateKbps: Double,
                        packetLoss: Double,
                        jitterMs: Double,
                    ) {
                        callback(
                            RustStreamMetrics(
                                latencyMs = latencyMs,
                                fps = fps,
                                bitrateKbps = bitrateKbps,
                                packetLoss = packetLoss,
                                jitterMs = jitterMs,
                            ),
                        )
                    }
                },
                error = errorPtr,
            )
        }
    }

    actual override fun startControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        IosFfiInterop.runBool("startControlPump") { errorPtr ->
            bridge.startControlPumpWithClipboardDelegate(
                clipboardDelegate =
                object : NSObject(), LuminaClipboardDelegateProtocol {
                    override fun onClipboardWithText(text: String) {
                        clipboardTextCallback(text)
                    }

                    override fun onClipboardImageWithMimeType(mimeType: String, data: NSData) {
                        clipboardImageCallback(mimeType, data.toByteArray())
                    }
                },
                fileDelegate =
                object : NSObject(), LuminaFileTransferDelegateProtocol {
                    override fun onTransfersChangedWithTransfers(transfers: List<*>) {
                        fileProgressCallback(transfers.filterIsInstance<NSDictionary>().map(::toFileTransferProgress))
                    }
                },
                collabDelegate =
                object : NSObject(), LuminaCollabDelegateProtocol {
                    override fun onCursorWithParticipantId(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                        collabCursorCallback(participantId, name, x, y, active)
                    }

                    override fun onParticipantWithParticipantId(participantId: String, name: String, joined: Boolean) {
                        collabParticipantCallback(participantId, name, joined)
                    }
                },
                audioDelegate =
                object : NSObject(), LuminaAudioDelegateProtocol {
                    override fun onAudioFrameWithTimestampUs(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: NSData) {
                        audioCallback(
                            timestampUs.toLong(),
                            sampleRate.toInt(),
                            channels.toInt(),
                            samples.toByteArray(),
                        )
                    }
                },
                chatDelegate =
                object : NSObject(), LuminaChatDelegateProtocol {
                    override fun onChatWithText(text: String, fromHost: Boolean, timestampUs: ULong) {
                        chatCallback(text, fromHost, timestampUs.toLong())
                    }
                },
                error = errorPtr,
            )
        }
    }

    actual override fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
        IosFfiInterop.runBool("sendCollabCursor") { errorPtr ->
            bridge.sendCollabCursorWithParticipantId(participantId, name, x, y, active, errorPtr)
        }
    }

    actual override fun sendChat(text: String) {
        IosFfiInterop.runBool("sendChat") { errorPtr ->
            bridge.sendChatWithText(text, errorPtr)
        }
    }

    actual override fun captureScreenshot(): RustVideoFrame {
        val dict =
            IosFfiInterop.runResult("captureScreenshot") { errorPtr ->
                bridge.captureScreenshotAndReturnError(errorPtr) as NSDictionary
            }
        return RustVideoFrame(
            width = (dict.objectForKey("width") as? Number)?.toInt() ?: 0,
            height = (dict.objectForKey("height") as? Number)?.toInt() ?: 0,
            timestampUs = (dict.objectForKey("timestampUs") as? Number)?.toLong() ?: 0L,
            data = (dict.objectForKey("data") as? NSData)?.toByteArray() ?: ByteArray(0),
            stride = (dict.objectForKey("stride") as? Number)?.toInt() ?: 0,
        )
    }

    actual override fun secretSeal(key: ByteArray, plaintext: ByteArray): ByteArray = IosFfiInterop
        .runResult("secretSeal") { errorPtr ->
            bridge.secretSealKey(key.toNSData(), plaintext.toNSData(), errorPtr)
        }.toByteArray()

    actual override fun secretOpen(key: ByteArray, ciphertext: ByteArray): ByteArray = IosFfiInterop
        .runResult("secretOpen") { errorPtr ->
            bridge.secretOpenKey(key.toNSData(), ciphertext.toNSData(), errorPtr)
        }.toByteArray()

    actual override fun requestSwitchSides() {
        IosFfiInterop.runBool("requestSwitchSides") { errorPtr ->
            bridge.requestSwitchSidesAndReturnError(errorPtr)
        }
    }

    actual override fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) {
        IosFfiInterop.runBool("sendSessionTransfer") { errorPtr ->
            bridge.sendSessionTransferWithTransferId(transferId, fromDevice, toDevice, message, errorPtr)
        }
    }

    actual override fun setReverseScroll(enabled: Boolean) {
        IosFfiInterop.runBool("setReverseScroll") { errorPtr ->
            bridge.setReverseScrollWithEnabled(enabled, errorPtr)
        }
    }

    actual override fun tcpTunnelOpen(localPort: Int): String = IosFfiInterop.runResult("tcpTunnelOpen") { errorPtr ->
        bridge.tcpTunnelOpenWithLocalPort(localPort.toUShort(), errorPtr)
    }

    actual override fun tcpTunnelClose(tunnelId: String) {
        IosFfiInterop.runBool("tcpTunnelClose") { errorPtr ->
            bridge.tcpTunnelCloseWithTunnelId(tunnelId, errorPtr)
        }
    }

    actual override fun tcpTunnelList(): List<String> = IosFfiInterop.runResult("tcpTunnelList") { errorPtr ->
        bridge.tcpTunnelListAndReturnError(errorPtr).filterIsInstance<String>()
    }

    actual override fun sendInput(serialized: String) {
        IosFfiInterop.runBool("sendInput") { errorPtr ->
            bridge.sendInputWithSerialized(serialized, errorPtr)
        }
    }

    actual override fun desktopCompanionRequest(actionJson: String): String =
        IosFfiInterop.runResult("desktopCompanionRequest") { errorPtr ->
            bridge.companionRequestWithActionJson(actionJson, errorPtr)
        }

    actual override fun sendPowerAction(action: String) {
        IosFfiInterop.runBool("sendPowerAction") { errorPtr ->
            bridge.sendPowerActionWithAction(action, errorPtr)
        }
    }

    actual override fun sendStreamConfig(maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int, colorSpace: String) {
        IosFfiInterop.runBool("sendStreamConfig") { errorPtr ->
            bridge.sendStreamConfigWithMaxWidth(
                maxWidth.toUInt(),
                maxHeight = maxHeight.toUInt(),
                bitrateKbps = bitrateKbps.toUInt(),
                maxFps = maxFps.toUInt(),
                colorSpace = colorSpace,
                error = errorPtr,
            )
        }
    }

    actual override fun sendClipboard(text: String) {
        IosFfiInterop.runBool("sendClipboard") { errorPtr ->
            bridge.sendClipboardWithText(text, errorPtr)
        }
    }

    actual override fun sendClipboardPayload(text: String?, mimeType: String?, imageData: ByteArray?) {
        val data =
            imageData?.let { bytes ->
                bytes.usePinned { pinned ->
                    NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
                }
            }
        IosFfiInterop.runBool("sendClipboardPayload") { errorPtr ->
            bridge.sendClipboardPayloadWithText(text, mimeType, data, errorPtr)
        }
    }

    actual override fun setIncomingDirectory(path: String) {
        bridge.setIncomingDirectoryWithPath(path)
    }

    actual override fun startFileTransfer(path: String, direction: String): String =
        IosFfiInterop.runResult("startFileTransfer") { errorPtr ->
            bridge.startFileTransferWithPath(path, direction, errorPtr)
        }

    actual override fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        IosFfiInterop.runResult("startFileTransferTo") { errorPtr ->
            bridge.startFileTransferToWithPath(path, direction, remotePath, errorPtr)
        }

    actual override fun fetchRemoteDirectory(path: String): RemoteDirectoryListing = toRemoteDirectoryListing(
        IosFfiInterop.runResult("fetchRemoteDirectory") { errorPtr ->
            bridge.fetchRemoteDirectoryWithPath(path, errorPtr) as NSDictionary
        },
    )

    actual override fun requestRemoteFileDownload(path: String): String = IosFfiInterop.runResult("requestRemoteFileDownload") { errorPtr ->
        bridge.requestRemoteFileDownloadWithPath(path, errorPtr)
    }

    actual override fun requestRemoteFolderDownload(path: String, cacheDirectory: String): String =
        IosFfiInterop.runResult("requestRemoteFolderDownload") { errorPtr ->
            bridge.requestRemoteFolderDownloadWithPath(path, cacheDirectory, errorPtr)
        }

    actual override fun uploadFolder(path: String, destination: String): String = IosFfiInterop.runResult("uploadFolder") { errorPtr ->
        bridge.uploadFolderWithPath(path, destination, errorPtr)
    }

    actual override fun fileTransfers(): List<FileTransferProgress> = IosFfiInterop
        .runResult("fileTransfers") { errorPtr -> bridge.fileTransfersAndReturnError(errorPtr) }.orEmpty()
        .filterIsInstance<NSDictionary>().map(::toFileTransferProgress)

    actual override fun cancelFileTransfer(transferId: String) {
        IosFfiInterop.runBool("cancelFileTransfer") { errorPtr -> bridge.cancelFileTransferWithId(transferId, errorPtr) }
    }

    actual override fun getDisplays(): List<RemoteDisplay> = IosFfiInterop
        .runResult("getDisplays") { errorPtr -> bridge.getDisplayListAndReturnError(errorPtr) }.orEmpty()
        .filterIsInstance<NSDictionary>()
        .map(::toRemoteDisplay)

    actual override fun fetchDisplays(): List<RemoteDisplay> = IosFfiInterop
        .runResult("fetchDisplays") { errorPtr ->
            bridge.fetchDisplayListAndReturnError(errorPtr)
        }.orEmpty()
        .filterIsInstance<NSDictionary>()
        .map(::toRemoteDisplay)

    actual override fun selectDisplay(index: Int) {
        IosFfiInterop.runBool("selectDisplay") { errorPtr ->
            bridge.selectDisplayWithIndex(index.toUInt(), errorPtr)
        }
    }

    actual override fun selectDisplayConfirmed(index: Int, name: String): Long =
        IosFfiInterop.runResult("selectDisplayConfirmed") { errorPtr ->
            bridge.selectDisplayConfirmedWithIndex(index.toUInt(), name, errorPtr)
        }.unsignedLongLongValue.toLong()

    actual override fun startAudio() {
        IosFfiInterop.runBool("startAudio") { errorPtr -> bridge.startAudioStreamAndReturnError(errorPtr) }
    }

    actual override fun stopAudio() {
        IosFfiInterop.runBool("stopAudio") { errorPtr -> bridge.stopAudioStreamAndReturnError(errorPtr) }
    }

    actual override fun sendAudio(samples: ByteArray) {
        IosFfiInterop.runBool("sendAudio") { errorPtr ->
            bridge.sendAudioWithSamples(samples.toNSData(), errorPtr)
        }
    }

    actual override fun configureHostVideo(codec: String, maxWidth: Int, maxHeight: Int, bitrateKbps: Int, maxFps: Int) {
        require(maxWidth > 0 && maxHeight > 0 && bitrateKbps > 0 && maxFps > 0)
        IosFfiInterop.runBool("configureHostVideo") { errorPtr ->
            bridge.configureHostVideoWithCodec(
                codec,
                maxWidth.toUInt(),
                maxHeight.toUInt(),
                bitrateKbps.toUInt(),
                maxFps.toUInt(),
                errorPtr,
            )
        }
    }

    actual override fun createHostInvitation(lifetimeSeconds: Int, permissions: List<String>): String {
        require(lifetimeSeconds in 1..3600)
        return IosFfiInterop.runResult("createHostInvitation") { errorPtr ->
            bridge.createHostInvitationWithLifetimeSeconds(lifetimeSeconds.toUInt(), permissions, errorPtr)
        }
    }

    actual override fun hostRelayAuthorization(sessionToken: String): String =
        IosFfiInterop.runResult("hostRelayAuthorization") { errorPtr ->
            bridge.hostRelayAuthorizationWithSessionToken(sessionToken, errorPtr)
        }

    actual override fun revokeHostInvitation() {
        IosFfiInterop.runBool("revokeHostInvitation") { errorPtr -> bridge.revokeHostInvitationAndReturnError(errorPtr) }
    }

    actual override fun setSessionCredential(credential: String?) {
        IosFfiInterop.runBool("setSessionCredential") { errorPtr -> bridge.setSessionCredential(credential, errorPtr) }
    }

    actual override fun startHost(bindAddr: String, certPath: String, fps: Int) {
        IosFfiInterop.runBool("startHost") { errorPtr ->
            bridge.startHostWithBindAddr(bindAddr, certPath, fps.toUInt(), errorPtr)
        }
    }

    actual override fun stopHost() {
        IosFfiInterop.runBool("stopHost") { errorPtr ->
            bridge.stopHostAndReturnError(errorPtr)
        }
    }

    actual override fun hostTakeKeyframeRequest(): Boolean = bridge.hostTakeKeyframeRequest()

    actual override fun hostIsViewerConnected(): Boolean = bridge.hostIsViewerConnected()

    actual override fun hostStreamConfig(): HostStreamRuntimeConfig {
        val config = bridge.hostStreamConfigDictionary() as Map<*, *>
        return HostStreamRuntimeConfig(
            maxWidth = (config["maxWidth"] as? Number)?.toInt() ?: 0,
            maxHeight = (config["maxHeight"] as? Number)?.toInt() ?: 0,
            bitrateKbps = (config["bitrateKbps"] as? Number)?.toInt() ?: 0,
            maxFps = (config["maxFps"] as? Number)?.toInt() ?: 0,
        )
    }

    actual override fun hostSendEncodedPacket(width: Int, height: Int, timestampUs: Long, keyframe: Boolean, payload: ByteArray) {
        IosFfiInterop.runBool("hostSendVideoPacket") { errorPtr ->
            bridge.hostSendVideoPacketWithWidth(
                width.toUInt(),
                height.toUInt(),
                timestampUs.toULong(),
                keyframe,
                payload.toNSData(),
                errorPtr,
            )
        }
    }

    actual override fun hostSendAudio(samples: ByteArray) {
        IosFfiInterop.runBool("hostSendAudio") { errorPtr ->
            bridge.hostSendAudioWithSamples(samples.toNSData(), errorPtr)
        }
    }

    actual override fun serializeCapabilities(capability: Capability, hostAddress: String?, certPath: String?): String =
        serializer.capabilities(capability, hostAddress, certPath)

    actual override fun serializeInput(event: InputEvent): String = serializer.input(event)

    actual override fun certFingerprint(certPath: String): String = IosFfiInterop.runResult("certFingerprint") { errorPtr ->
        bridge.certFingerprintFromPath(certPath, errorPtr)
    }

    actual override fun webrtcConnect(signalingUrl: String, sessionId: String, sessionToken: String?, certPath: String, stunUrl: String?) {
        IosFfiInterop.runBool("webrtcConnect") { errorPtr ->
            bridge.webrtcConnectViewerWithSignalingUrl(
                signalingUrl,
                sessionId,
                sessionToken,
                certPath,
                stunUrl,
                errorPtr,
            )
        }
    }

    actual override fun webrtcConnectHost(signalingUrl: String, sessionId: String, sessionToken: String?, stunUrl: String?) {
        IosFfiInterop.runBool("webrtcConnectHost") { errorPtr ->
            bridge.webrtcConnectHostWithSignalingUrl(
                signalingUrl,
                sessionId,
                sessionToken,
                stunUrl,
                errorPtr,
            )
        }
    }

    actual override fun webrtcDisconnect() {
        IosFfiInterop.runBool("webrtcDisconnect") { errorPtr ->
            bridge.webrtcDisconnectViewerAndReturnError(errorPtr)
        }
    }

    actual override fun webrtcIsConnected(): Boolean = bridge.webrtcIsConnected()

    actual override fun webrtcSendInput(serialized: String) {
        IosFfiInterop.runBool("webrtcSendInput") { errorPtr ->
            bridge.webrtcSendInputWithSerialized(serialized, errorPtr)
        }
    }

    actual override fun startWebrtcFramePump(frameCallback: (RustVideoFrame) -> Unit, metricsCallback: (RustStreamMetrics) -> Unit) {
        val presentationId = lifecycleLock.withLock { checkNotNull(presentation).generation }
        IosFfiInterop.runBool("startWebrtcFramePump") { errorPtr ->
            bridge.startWebrtcFramePumpWithFrameDelegate(
                object : NSObject(), LuminaFrameDelegateProtocol {
                    override fun onFrameWithWidth(width: UInt, height: UInt, timestampUs: ULong, rgba: NSData, stride: UInt) {
                        frameCallback(
                            RustVideoFrame(
                                width = width.toInt(),
                                height = height.toInt(),
                                timestampUs = timestampUs.toLong(),
                                data = webrtcFrameStaging.copyOf(rgba),
                                stride = stride.toInt(),
                                nativeSessionGeneration = presentationId,
                            ),
                        )
                    }
                },
                metricsDelegate =
                object : NSObject(), LuminaMetricsDelegateProtocol {
                    override fun onMetricsWithLatencyMs(
                        latencyMs: Double,
                        fps: Double,
                        bitrateKbps: Double,
                        packetLoss: Double,
                        jitterMs: Double,
                    ) {
                        metricsCallback(
                            RustStreamMetrics(
                                latencyMs = latencyMs,
                                fps = fps,
                                bitrateKbps = bitrateKbps,
                                packetLoss = packetLoss,
                                jitterMs = jitterMs,
                            ),
                        )
                    }
                },
                error = errorPtr,
            )
        }
    }

    private val webrtcFrameStaging = ReusableFrameStaging()

    actual override fun startWebrtcControlPump(
        clipboardTextCallback: (String) -> Unit,
        clipboardImageCallback: (String, ByteArray) -> Unit,
        fileProgressCallback: (List<FileTransferProgress>) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
        chatCallback: (String, Boolean, Long) -> Unit,
    ) {
        IosFfiInterop.runBool("startWebrtcControlPump") { errorPtr ->
            bridge.startWebrtcControlPumpWithClipboardDelegate(
                object : NSObject(), LuminaClipboardDelegateProtocol {
                    override fun onClipboardWithText(text: String) {
                        clipboardTextCallback(text)
                    }

                    override fun onClipboardImageWithMimeType(mimeType: String, data: NSData) {
                        clipboardImageCallback(mimeType, data.toByteArray())
                    }
                },
                fileDelegate =
                object : NSObject(), LuminaFileTransferDelegateProtocol {
                    override fun onTransfersChangedWithTransfers(transfers: List<*>) {
                        fileProgressCallback(transfers.filterIsInstance<NSDictionary>().map(::toFileTransferProgress))
                    }
                },
                collabDelegate =
                object : NSObject(), LuminaCollabDelegateProtocol {
                    override fun onCursorWithParticipantId(participantId: String, name: String, x: Float, y: Float, active: Boolean) {
                        collabCursorCallback(participantId, name, x, y, active)
                    }

                    override fun onParticipantWithParticipantId(participantId: String, name: String, joined: Boolean) {
                        collabParticipantCallback(participantId, name, joined)
                    }
                },
                audioDelegate =
                object : NSObject(), LuminaAudioDelegateProtocol {
                    override fun onAudioFrameWithTimestampUs(timestampUs: ULong, sampleRate: UInt, channels: UByte, samples: NSData) {
                        audioCallback(
                            timestampUs.toLong(),
                            sampleRate.toInt(),
                            channels.toInt(),
                            samples.toByteArray(),
                        )
                    }
                },
                chatDelegate =
                object : NSObject(), LuminaChatDelegateProtocol {
                    override fun onChatWithText(text: String, fromHost: Boolean, timestampUs: ULong) {
                        chatCallback(text, fromHost, timestampUs.toLong())
                    }
                },
                error = errorPtr,
            )
        }
    }
}

actual fun RustEngineBridge.sendTextInput(text: String) {
    sendInput(serializeInput(InputEvent.Text(text)))
}

@Suppress("UNCHECKED_CAST")
private fun toRemoteDirectoryListing(dict: NSDictionary): RemoteDirectoryListing {
    val entries = (dict.objectForKey("entries") as? List<NSDictionary>).orEmpty()
    val shortcuts = (dict.objectForKey("shortcuts") as? List<NSDictionary>).orEmpty()
    return RemoteDirectoryListing(
        currentPath = dict.objectForKey("currentPath") as? String ?: "",
        truncated = (dict.objectForKey("truncated") as? Number)?.toInt() == 1,
        folderTransfer = (dict.objectForKey("folderTransfer") as? NSDictionary)?.let { capability ->
            com.lumina.engine.protocol.FolderTransferCapability(
                (capability.objectForKey("version") as? Number)?.toInt() ?: 0,
                (capability.objectForKey("download") as? platform.Foundation.NSNumber)?.boolValue == true,
                (capability.objectForKey("upload") as? platform.Foundation.NSNumber)?.boolValue == true,
            )
        },
        parentPath = dict.objectForKey("parentPath") as? String,
        entries =
        entries.map { entry ->
            RemoteFileEntry(
                name = entry.objectForKey("name") as? String ?: "",
                path = entry.objectForKey("path") as? String ?: "",
                isDirectory = entry.objectForKey("isDirectory") as? Boolean ?: false,
                sizeBytes = (entry.objectForKey("sizeBytes") as? Number)?.toLong() ?: 0L,
            )
        },
        shortcuts =
        shortcuts.map { shortcut ->
            RemoteDirShortcut(
                id = shortcut.objectForKey("id") as? String ?: "",
                label = shortcut.objectForKey("label") as? String ?: "",
                path = shortcut.objectForKey("path") as? String ?: "",
            )
        },
        error = dict.objectForKey("error") as? String,
    )
}

private fun toRemoteDisplay(dict: NSDictionary): RemoteDisplay = RemoteDisplay(
    index = (dict.objectForKey("index") as? Number)?.toInt() ?: 0,
    width = (dict.objectForKey("width") as? Number)?.toInt() ?: 0,
    height = (dict.objectForKey("height") as? Number)?.toInt() ?: 0,
    name = dict.objectForKey("name") as? String ?: "",
    primary = dict.objectForKey("primary") as? Boolean ?: false,
)

/**
 * Rotating two-buffer staging for decoded RGBA frames crossing the FFI
 * boundary. The `NSData` the Swift delegate receives is a zero-copy view over
 * decoder-owned memory with a two-frame lifetime; [copyOf] performs the one
 * copy that gives the bytes a Kotlin-owned home and rotates buffers so the
 * previous frame stays readable. See `RustEngineBridge.frameStaging` for the
 * full lifetime contract.
 */
private class ReusableFrameStaging {
    private val buffers = arrayOfNulls<ByteArray>(2)
    private var next = 0

    fun copyOf(source: NSData): ByteArray {
        val length = source.length.toInt()
        if (length == 0) return ByteArray(0)
        val slot = next
        next = next xor 1
        val buffer = buffers[slot]?.takeIf { it.size == length } ?: ByteArray(length).also { buffers[slot] = it }
        buffer.usePinned { pinned ->
            memcpy(pinned.addressOf(0), source.bytes, length.toULong())
        }
        return buffer
    }
}

internal fun NSData.toByteArray(): ByteArray {
    require(this.length <= Int.MAX_VALUE.toULong()) { "NSData is too large to copy" }
    val length = this.length.toInt()
    if (length == 0) return ByteArray(0)
    return ByteArray(length).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length.toULong())
        }
    }
}

internal fun ByteArray.toNSData(): NSData = if (isEmpty()) {
    NSData.create(bytes = null, length = 0u)
} else {
    usePinned { pinned ->
        NSData.create(bytes = pinned.addressOf(0), length = size.toULong())
    }
}

private fun toFileTransferProgress(value: NSDictionary): FileTransferProgress = FileTransferProgress(
    transferId = value.objectForKey("transferId") as String,
    bytesTransferred = (
        value.objectForKey(
            "bytesTransferred",
        ) as platform.Foundation.NSNumber
        ).unsignedLongLongValue.coerceAtMost(Long.MAX_VALUE.toULong()).toLong(),
    totalBytes = (
        value.objectForKey(
            "totalBytes",
        ) as platform.Foundation.NSNumber
        ).unsignedLongLongValue.coerceAtMost(Long.MAX_VALUE.toULong()).toLong(),
    state = com.lumina.engine.protocol.FileTransferState.valueOf(value.objectForKey("state") as String),
    error = (value.objectForKey("error") as? String)?.let(com.lumina.engine.protocol.FileTransferFailure::valueOf),
    fileName = value.objectForKey("fileName") as String,
    direction = com.lumina.engine.protocol.TransferDirection.valueOf(value.objectForKey("direction") as String),
    canCancel = (value.objectForKey("canCancel") as platform.Foundation.NSNumber).boolValue,
    receivedFileToken = value.objectForKey("receivedFileToken") as? String,
    itemKind = com.lumina.engine.protocol.TransferItemKind.valueOf(value.objectForKey("itemKind") as String),
    receivedFolderToken = value.objectForKey("receivedFolderToken") as? String,
    folderConfirmation = (value.objectForKey("folderConfirmation") as? String)?.let(com.lumina.engine.protocol.FolderConfirmation::valueOf),
)
