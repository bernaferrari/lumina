package com.lumina.engine.host

import kotlin.concurrent.Volatile

/** Android delivers start IDs on Main. Capture workers only read the admitted owner. */
internal class HostServiceStarts {
    private var latestDelivery = 0

    @Volatile
    var owner: Int = 0
        private set

    fun delivered(startId: Int) {
        latestDelivery = startId
    }

    fun accept(startId: Int) {
        owner = startId
    }

    fun acceptStop(startId: Int, previousOwner: Int): Boolean {
        if (owner != previousOwner) return false
        accept(startId)
        return true
    }

    fun finishIfCurrent(startId: Int, stopService: (Int) -> Boolean): Boolean {
        if (owner != startId || !stopService(latestDelivery)) return false
        owner = 0
        return true
    }
}
