package com.lumina.ui.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Reservation and admission share one monitor, so check-then-connect cannot race an update. */
class DesktopUpdateActivity {
    private var sessions = 0
    private var updating = false
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    @Synchronized
    fun acquire(): UpdateSessionLease? {
        if (updating) return null
        sessions++
        _busy.value = true
        return object : UpdateSessionLease {
            private var closed = false

            override fun close() = synchronized(this@DesktopUpdateActivity) {
                if (!closed) {
                    closed = true
                    sessions--
                    _busy.value = sessions > 0 || updating
                }
            }
        }
    }

    @Synchronized
    fun beginUpdate(): Boolean {
        if (sessions > 0 || updating) return false
        updating = true
        _busy.value = true
        return true
    }

    @Synchronized
    fun endUpdate() {
        updating = false
        _busy.value = sessions > 0
    }
}

val desktopUpdateActivity = DesktopUpdateActivity()

actual fun acquireUpdateSession(): UpdateSessionLease? = desktopUpdateActivity.acquire()
