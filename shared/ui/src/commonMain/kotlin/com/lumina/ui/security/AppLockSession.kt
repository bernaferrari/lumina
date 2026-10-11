package com.lumina.ui.security

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.koin.core.annotation.Single

/** Process-local unlock, shared by every native page. Never persisted or restored. */
@Single
class AppLockSession {
    private var unlockedFor by mutableStateOf<String?>(null)

    fun isUnlocked(pinHash: String?): Boolean = !pinHash.isNullOrBlank() && unlockedFor == pinHash

    fun unlock(pinHash: String?) {
        unlockedFor = pinHash?.takeIf { it.isNotBlank() }
    }

    fun lock() {
        unlockedFor = null
    }
}
