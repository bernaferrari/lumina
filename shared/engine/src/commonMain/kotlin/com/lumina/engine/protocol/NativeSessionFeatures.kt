package com.lumina.engine.protocol

import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext

/** One authenticated viewer's feature commands. No application-global bridge is consulted. */
internal class NativeSessionFeatures(
    private val backend: NativeSessionFeatureBackend,
    private val generation: () -> Long,
    private val connected: () -> Boolean,
    private val checkPermission: suspend (String) -> Unit,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    suspend fun <T> execute(operation: String, send: NativeSessionFeatureBackend.() -> T): Result<T> = try {
        val owner = generation()
        fun requireOwner() {
            if (!connected() || generation() != owner) {
                throw UnavailableProtocolOperation("The session connection changed. Try again.")
            }
        }
        requireOwner()
        checkPermission(operation)
        val value = withContext(dispatcher) {
            requireOwner()
            backend.send()
        }
        requireOwner()
        Result.success(value)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}

internal interface NativeSessionFeatureBackend {
    fun sendChat(text: String)
    fun captureScreenshot(): VideoFrame
    fun sendWhiteboard(pathsJson: String)
    fun requestSwitchSides()
    fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?)
    fun startVpnTunnel(configJson: String)
    fun stopVpnTunnel()
    fun openTcpTunnel(localPort: Int): String
    fun closeTcpTunnel(tunnelId: String)
    fun listTcpTunnels(): List<String>
}

internal class BridgeNativeSessionFeatureBackend(private val bridge: RustEngineBridge) : NativeSessionFeatureBackend {
    override fun sendChat(text: String) = bridge.sendChat(text)
    override fun captureScreenshot(): VideoFrame = bridge.captureScreenshot().let {
        VideoFrame(
            it.width,
            it.height,
            it.timestampUs,
            it.data,
            it.stride,
            nativeSessionGeneration = it.nativeSessionGeneration,
            kind = it.kind,
        )
    }
    override fun sendWhiteboard(pathsJson: String) = bridge.sendWhiteboard(pathsJson)
    override fun requestSwitchSides() = bridge.requestSwitchSides()
    override fun sendSessionTransfer(transferId: String, fromDevice: String, toDevice: String, message: String?) =
        bridge.sendSessionTransfer(transferId, fromDevice, toDevice, message)
    override fun startVpnTunnel(configJson: String) = bridge.startVpnTunnel(configJson)
    override fun stopVpnTunnel() = bridge.stopVpnTunnel()
    override fun openTcpTunnel(localPort: Int): String = bridge.tcpTunnelOpen(localPort)
    override fun closeTcpTunnel(tunnelId: String) = bridge.tcpTunnelClose(tunnelId)
    override fun listTcpTunnels(): List<String> = bridge.tcpTunnelList()
}
