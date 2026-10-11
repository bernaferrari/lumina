package com.lumina.ui.security

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigStorage
import com.lumina.domain.repository.PersistentConfigRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LoadedConfigTest {
    @Test
    fun protectedNavigationNeverObservesDefaultsBeforeTheStoredPin() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val persisted = LuminaConfig().let { it.copy(security = it.security.copy(requirePin = true, pinHash = "stored-pin")) }
        val repository = PersistentConfigRepository(object : ConfigStorage {
            override suspend fun read(): String {
                started.complete(Unit)
                release.await()
                return Json.encodeToString(persisted)
            }
            override suspend fun write(content: String) = error("Opening a page must not change stored settings")
        })
        val firstConfig = async(start = CoroutineStart.UNDISPATCHED) { repository.loadedConfiguration().first() }
        started.await()
        assertFalse(firstConfig.isCompleted, "An initial unlocked default must never escape into navigation")
        release.complete(Unit)
        val loaded = firstConfig.await()
        assertTrue(loaded.security.requirePin)
        assertEquals("stored-pin", loaded.security.pinHash)
    }
}
