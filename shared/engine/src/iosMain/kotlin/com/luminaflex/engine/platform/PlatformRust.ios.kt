package com.luminaflex.engine.platform

import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.engine.rust.IosPlatformRustBridge

actual object PlatformRust {
    actual fun mdnsDiscoverHosts(timeoutMs: Long): List<RustDiscoveredHost> =
        IosPlatformRustBridge.mdnsDiscoverHosts(timeoutMs)

    actual fun mdnsAdvertise(hostId: String, name: String, port: Int, platform: String) {
        IosPlatformRustBridge.mdnsAdvertise(hostId, name, port, platform)
    }

    actual fun mdnsStopAdvertising() {
        IosPlatformRustBridge.mdnsStopAdvertising()
    }

    actual fun vncConnect(endpoint: String, password: String?) {
        IosPlatformRustBridge.vncConnect(endpoint, password)
    }

    actual fun vncDisconnect() {
        IosPlatformRustBridge.vncDisconnect()
    }

    actual fun vncWidth(): Int = IosPlatformRustBridge.vncWidth()

    actual fun vncHeight(): Int = IosPlatformRustBridge.vncHeight()

    actual fun vncDesktopName(): String = IosPlatformRustBridge.vncDesktopName()

    actual fun vncRequestFrame() {
        IosPlatformRustBridge.vncRequestFrame()
    }

    actual fun vncPoll(onClipboard: (String) -> Unit): VideoFrame? =
        IosPlatformRustBridge.vncPoll(onClipboard)

    actual fun vncSendPointer(x: Int, y: Int, buttonMask: Int) {
        IosPlatformRustBridge.vncSendPointer(x, y, buttonMask)
    }

    actual fun vncSendKey(keySym: Int, pressed: Boolean) {
        IosPlatformRustBridge.vncSendKey(keySym, pressed)
    }

    actual fun vncSendClipboard(text: String) {
        IosPlatformRustBridge.vncSendClipboard(text)
    }
}