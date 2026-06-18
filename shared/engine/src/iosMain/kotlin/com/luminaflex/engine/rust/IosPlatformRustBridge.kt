package com.luminaflex.engine.rust

import com.luminaflex.engine.platform.RustDiscoveredHost
import com.luminaflex.engine.platform.RustVncDisplay
import com.luminaflex.engine.platform.VncConnectOptions
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import lumina_ffi.LuminaFfiBridge
import lumina_ffi.LuminaFileTransferDelegateProtocol
import lumina_ffi.LuminaVncClipboardDelegateProtocol
import platform.Foundation.NSData
import platform.Foundation.NSDictionary
import platform.darwin.NSObject
import platform.posix.memcpy

@OptIn(ExperimentalForeignApi::class)
internal object IosPlatformRustBridge {
    private val bridge = LuminaFfiBridge.shared()

    fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> =
        IosFfiInterop.runResult("mdnsDiscoverHosts") { errorPtr ->
            bridge.mdnsDiscoverHostsWithTimeoutMs(timeoutMs.toULong(), errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.map(::toDiscoveredHost)
        }

    fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosFfiInterop.runBool("mdnsAdvertise") { errorPtr ->
            bridge.mdnsAdvertiseWithHostId(hostId, name, port.toUShort(), platform, errorPtr)
        }
    }

    fun mdnsStopAdvertising() {
        IosFfiInterop.runBool("mdnsStopAdvertising") { errorPtr ->
            bridge.mdnsStopAdvertisingAndReturnError(errorPtr)
        }
    }

    fun vncConnect(endpoint: String, password: String?) {
        IosFfiInterop.runBool("vncConnect") { errorPtr ->
            bridge.vncConnectWithEndpoint(endpoint, password, errorPtr)
        }
    }

    fun vncConnectConfig(options: VncConnectOptions) {
        IosFfiInterop.runBool("vncConnectConfig") { errorPtr ->
            bridge.vncConnectWithConfig(
                endpoint = options.endpoint,
                password = options.password,
                username = options.username,
                authMode = options.authMode,
                sshHost = options.sshTunnel?.host,
                sshPort = options.sshTunnel?.port?.toUShort(),
                sshUsername = options.sshTunnel?.username,
                sshPassword = options.sshTunnel?.password,
                sshPrivateKeyPath = options.sshTunnel?.privateKeyPath,
                sshRemoteHost = options.sshTunnel?.remoteHost,
                sshRemotePort = options.sshTunnel?.remotePort?.toUShort(),
                errorPtr,
            )
        }
    }

    fun vncDisconnect() {
        bridge.vncDisconnect()
    }

    fun vncWidth(): Int =
        IosFfiInterop.runResult("vncWidth") { errorPtr ->
            bridge.vncWidthAndReturnError(errorPtr)?.intValue
        }

    fun vncHeight(): Int =
        IosFfiInterop.runResult("vncHeight") { errorPtr ->
            bridge.vncHeightAndReturnError(errorPtr)?.intValue
        }

    fun vncDesktopName(): String =
        IosFfiInterop.runResult("vncDesktopName") { errorPtr ->
            bridge.vncDesktopNameAndReturnError(errorPtr)
        }

    fun vncListDisplays(): List<RustVncDisplay> =
        IosFfiInterop.runResult("vncListDisplays") { errorPtr ->
            bridge.vncListDisplaysAndReturnError(errorPtr)
                ?.filterIsInstance<NSDictionary>()
                ?.mapIndexed { index, dict ->
                    RustVncDisplay(
                        index = (dict["index"] as? platform.Foundation.NSNumber)?.intValue ?: index,
                        width = (dict["width"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        height = (dict["height"] as? platform.Foundation.NSNumber)?.intValue ?: 0,
                        name = dict["name"] as? String ?: "Display",
                        primary = (dict["primary"] as? platform.Foundation.NSNumber)?.boolValue ?: false,
                    )
                }
        } ?: emptyList()

    fun vncSelectDisplay(index: Int) {
        IosFfiInterop.runBool("vncSelectDisplay") { errorPtr ->
            bridge.vncSelectDisplayWithIndex(index.toUInt(), errorPtr)
        }
    }

    fun vncRequestFrame() {
        IosFfiInterop.runBool("vncRequestFrame") { errorPtr ->
            bridge.vncRequestFrameAndReturnError(errorPtr)
        }
    }

    fun vncPoll(onClipboard: (String) -> Unit): VideoFrame? =
        IosFfiInterop.runResult("vncPoll") { errorPtr ->
            bridge.vncPollWithClipboardDelegateWithClipboardDelegate(
                clipboardDelegate = object : NSObject(), LuminaVncClipboardDelegateProtocol {
                    override fun onClipboardWithText(text: String) {
                        onClipboard(text)
                    }
                },
                errorPtr,
            )?.let { toVideoFrame(it as NSDictionary) }
        }

    fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosFfiInterop.runBool("vncSendPointer") { errorPtr ->
            bridge.vncSendPointerWithX(x.toUShort(), y.toUShort(), buttonMask.toUByte(), errorPtr)
        }
    }

    fun vncSendKey(keySym: Int, pressed: Boolean) {
        IosFfiInterop.runBool("vncSendKey") { errorPtr ->
            bridge.vncSendKeyWithKeySym(keySym.toUInt(), pressed, errorPtr)
        }
    }

    fun vncSendClipboard(text: String) {
        IosFfiInterop.runBool("vncSendClipboard") { errorPtr ->
            bridge.vncSendClipboardWithText(text, errorPtr)
        }
    }

    fun vncFileChannelOpen(hostAddr: String, certPath: String) {
        IosFfiInterop.runBool("vncFileChannelOpen") { errorPtr ->
            bridge.vncFileChannelOpenWithHostAddr(hostAddr, certPath, errorPtr)
        }
    }

    fun vncFileChannelClose() {
        bridge.vncFileChannelClose()
    }

    fun vncFileChannelIsOpen(): Boolean = bridge.vncFileChannelIsOpen()

    fun vncFileChannelSetIncomingDirectory(path: String) {
        bridge.vncFileChannelSetIncomingDirectoryWithPath(path)
    }

    fun vncFileChannelStartProgressPump(onProgress: (String, Long, Long) -> Unit) {
        bridge.vncFileChannelStartProgressPumpWithDelegate(
            object : NSObject(), LuminaFileTransferDelegateProtocol {
                override fun onProgressWithTransferId(
                    transferId: String,
                    bytesTransferred: ULong,
                    totalBytes: ULong,
                ) {
                    onProgress(transferId, bytesTransferred.toLong(), totalBytes.toLong())
                }
            },
        )
    }

    fun vncFileChannelStartTransfer(path: String, direction: String): String =
        IosFfiInterop.runResult("vncFileChannelStartTransfer") { errorPtr ->
            bridge.vncFileChannelStartTransferWithPath(path, direction, errorPtr)
        }

    fun vncFileChannelRequestDownload(remotePath: String): String =
        IosFfiInterop.runResult("vncFileChannelRequestDownload") { errorPtr ->
            bridge.vncFileChannelRequestDownloadWithPath(remotePath, errorPtr)
        }

    private fun toDiscoveredHost(dict: NSDictionary): RustDiscoveredHost =
        RustDiscoveredHost(
            id = dict.objectForKey("id") as? String ?: "",
            name = dict.objectForKey("name") as? String ?: "",
            address = dict.objectForKey("address") as? String ?: "",
            port = (dict.objectForKey("port") as? Number)?.toInt() ?: 0,
            platform = dict.objectForKey("platform") as? String ?: "ios",
        )

    private fun toVideoFrame(dict: NSDictionary): VideoFrame {
        val data = dict.objectForKey("data") as NSData
        return VideoFrame(
            width = (dict.objectForKey("width") as? Number)?.toInt() ?: 0,
            height = (dict.objectForKey("height") as? Number)?.toInt() ?: 0,
            timestampUs = (dict.objectForKey("timestampUs") as? Number)?.toLong() ?: 0L,
            data = data.toByteArray(),
            stride = (dict.objectForKey("stride") as? Number)?.toInt() ?: 0,
        )
    }

    private fun NSData.toByteArray(): ByteArray {
        val length = this.length.toInt()
        if (length == 0) return ByteArray(0)
        return ByteArray(length).also { bytes ->
            bytes.usePinned { pinned ->
                memcpy(pinned.addressOf(0), this.bytes, length.toULong())
            }
        }
    }
}