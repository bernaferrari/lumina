package com.luminaflex.engine.rust

import com.luminaflex.domain.model.RemoteDisplay
import com.luminaflex.engine.host.HostStreamRuntimeConfig
import com.luminaflex.engine.protocol.RemoteDirectoryListing
import com.luminaflex.engine.protocol.RemoteDirShortcut
import com.luminaflex.engine.protocol.RemoteFileEntry
import uniffi.lumina_ffi.AudioCallback
import uniffi.lumina_ffi.ClipboardCallback
import uniffi.lumina_ffi.CollabCallback
import uniffi.lumina_ffi.FileTransferCallback
import uniffi.lumina_ffi.LuminaDisplay
import uniffi.lumina_ffi.LuminaEncodedPacket
import uniffi.lumina_ffi.MetricsCallback

internal object UniffiBridgeCore {
    fun initialize(sessionId: String, relayEndpoint: String?, capabilitiesJson: String) {
        uniffi.lumina_ffi.initialize(sessionId, relayEndpoint, capabilitiesJson)
    }

    fun connect() = ffiJvmCall { uniffi.lumina_ffi.connect() }

    fun disconnect() = ffiJvmCall { uniffi.lumina_ffi.disconnect() }

    fun startMetricsPump(callback: (RustStreamMetrics) -> Unit) {
        uniffi.lumina_ffi.startMetricsPump(
            object : MetricsCallback {
                override fun onMetrics(metrics: uniffi.lumina_ffi.LuminaStreamMetrics) {
                    callback(
                        RustStreamMetrics(
                            latencyMs = metrics.latencyMs,
                            fps = metrics.fps,
                            bitrateKbps = metrics.bitrateKbps,
                            packetLoss = metrics.packetLoss,
                            jitterMs = metrics.jitterMs,
                        ),
                    )
                }
            },
        )
    }

    fun startControlPump(
        clipboardCallback: (String) -> Unit,
        fileProgressCallback: (String, Long, Long) -> Unit,
        collabCursorCallback: (String, String, Float, Float, Boolean) -> Unit,
        collabParticipantCallback: (String, String, Boolean) -> Unit,
        audioCallback: (Long, Int, Int, ByteArray) -> Unit,
    ) {
        uniffi.lumina_ffi.startControlPump(
            object : ClipboardCallback {
                override fun onClipboard(text: String) {
                    clipboardCallback(text)
                }
            },
            object : FileTransferCallback {
                override fun onProgress(
                    transferId: String,
                    bytesTransferred: ULong,
                    totalBytes: ULong,
                ) {
                    fileProgressCallback(
                        transferId,
                        bytesTransferred.toLong(),
                        totalBytes.toLong(),
                    )
                }
            },
            object : CollabCallback {
                override fun onCursor(
                    participantId: String,
                    name: String,
                    x: Float,
                    y: Float,
                    active: Boolean,
                ) {
                    collabCursorCallback(participantId, name, x, y, active)
                }

                override fun onParticipant(participantId: String, name: String, joined: Boolean) {
                    collabParticipantCallback(participantId, name, joined)
                }
            },
            object : AudioCallback {
                override fun onAudioFrame(
                    timestampUs: ULong,
                    sampleRate: UInt,
                    channels: UByte,
                    samples: ByteArray,
                ) {
                    audioCallback(
                        timestampUs.toLong(),
                        sampleRate.toInt(),
                        channels.toInt(),
                        samples,
                    )
                }
            },
        )
    }

    fun sendInput(serialized: String) = ffiJvmCall { uniffi.lumina_ffi.sendInput(serialized) }

    fun sendTextInput(text: String) = ffiJvmCall { uniffi.lumina_ffi.sendTextInput(text) }

    fun sendCurtain(enabled: Boolean) = ffiJvmCall { uniffi.lumina_ffi.sendCurtain(enabled) }

    fun sendStreamConfig(
        maxWidth: Int,
        maxHeight: Int,
        bitrateKbps: Int,
        maxFps: Int,
        colorSpace: String,
    ) = ffiJvmCall {
        uniffi.lumina_ffi.sendStreamConfig(
            maxWidth.toUInt(),
            maxHeight.toUInt(),
            bitrateKbps.toUInt(),
            maxFps.toUInt(),
            colorSpace,
        )
    }

    fun sendClipboard(text: String) = ffiJvmCall { uniffi.lumina_ffi.sendClipboard(text) }

    fun sendCollabCursor(participantId: String, name: String, x: Float, y: Float, active: Boolean) =
        ffiJvmCall {
            uniffi.lumina_ffi.sendCollabCursor(participantId, name, x, y, active)
        }

    fun setIncomingDirectory(path: String) {
        uniffi.lumina_ffi.setIncomingDirectory(path)
    }

    fun startFileTransfer(path: String, direction: String): String =
        ffiJvmCall { uniffi.lumina_ffi.startFileTransfer(path, direction) }

    fun startFileTransferTo(path: String, direction: String, remotePath: String?): String =
        ffiJvmCall { uniffi.lumina_ffi.startFileTransferTo(path, direction, remotePath) }

    fun fetchRemoteDirectory(path: String): RemoteDirectoryListing =
        ffiJvmCall { toRemoteDirectoryListing(uniffi.lumina_ffi.fetchRemoteDirectory(path)) }

    fun requestRemoteFileDownload(path: String): String =
        ffiJvmCall { uniffi.lumina_ffi.requestRemoteFileDownload(path) }

    fun getDisplays(): List<RemoteDisplay> =
        uniffi.lumina_ffi.getDisplays().map(::toRemoteDisplay)

    fun fetchDisplays(): List<RemoteDisplay> =
        ffiJvmCall { uniffi.lumina_ffi.fetchDisplays().map(::toRemoteDisplay) }

    fun selectDisplay(index: Int) = ffiJvmCall { uniffi.lumina_ffi.selectDisplay(index.toUInt()) }

    fun startAudio() {
        uniffi.lumina_ffi.startAudio()
    }

    fun stopAudio() {
        uniffi.lumina_ffi.stopAudio()
    }

    fun sendAudio(samples: ByteArray) = ffiJvmCall { uniffi.lumina_ffi.sendAudio(samples) }

    fun startHost(bindAddr: String, certPath: String, fps: Int) =
        ffiJvmCall { uniffi.lumina_ffi.startHost(bindAddr, certPath, fps.toUInt()) }

    fun stopHost() = ffiJvmCall { uniffi.lumina_ffi.stopHost() }

    fun hostIsViewerConnected(): Boolean = uniffi.lumina_ffi.hostIsViewerConnected()

    fun hostCurtainEnabled(): Boolean = uniffi.lumina_ffi.hostCurtainEnabled()

    fun hostStreamConfig(): HostStreamRuntimeConfig {
        val config = uniffi.lumina_ffi.hostStreamConfig()
        return HostStreamRuntimeConfig(
            maxWidth = config.maxWidth.toInt(),
            maxHeight = config.maxHeight.toInt(),
            bitrateKbps = config.bitrateKbps.toInt(),
            maxFps = config.maxFps.toInt(),
        )
    }

    fun hostSendVideoPacket(packet: LuminaEncodedPacket) =
        ffiJvmCall { uniffi.lumina_ffi.hostSendVideoPacket(packet) }

    fun toRemoteDisplay(display: LuminaDisplay): RemoteDisplay =
        RemoteDisplay(
            index = display.index.toInt(),
            width = display.width.toInt(),
            height = display.height.toInt(),
            name = display.name,
            primary = display.primary,
        )

    private fun toRemoteDirectoryListing(
        listing: uniffi.lumina_ffi.LuminaRemoteDirListing,
    ): RemoteDirectoryListing =
        RemoteDirectoryListing(
            currentPath = listing.currentPath,
            parentPath = listing.parentPath,
            entries = listing.entries.map { entry ->
                RemoteFileEntry(
                    name = entry.name,
                    path = entry.path,
                    isDirectory = entry.isDir,
                    sizeBytes = entry.sizeBytes.toLong(),
                )
            },
            shortcuts = listing.shortcuts.map { shortcut ->
                RemoteDirShortcut(
                    id = shortcut.id,
                    label = shortcut.label,
                    path = shortcut.path,
                )
            },
            error = listing.error,
        )
}