package com.luminaflex.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal actual suspend fun sendUdp(packet: ByteArray, host: String, port: Int) {
    withContext(Dispatchers.Default) {
        error("Wake-on-LAN is not available on iOS (broadcast UDP is restricted)")
    }
}
