package com.lumina.domain.repository

import com.lumina.domain.config.LuminaConfigDefaults
import com.lumina.domain.model.LuminaConfig
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PersistentConfigRepositoryTest {
    private class FakeStorage(initial: String? = null) :
        ConfigStorage,
        CorruptConfigQuarantine {
        var content: String? = initial
        var quarantined = 0

        override suspend fun read(): String? = content

        override suspend fun write(content: String) {
            this.content = content
        }

        override suspend fun quarantineCorrupt() {
            quarantined += 1
            content = null
        }
    }

    @Test
    fun observeConfigReturnsOneStableFlow() {
        val repository = PersistentConfigRepository(FakeStorage())
        // A fresh wrapper per call made every `observeConfig().collectAsState()`
        // restart its collector on each recomposition.
        assertSame(repository.observeConfig(), repository.observeConfig())
    }

    @Test
    fun corruptPersistedConfigKeepsCompiledDefaultsAndQuarantinesTheFile() = runBlocking {
        val storage = FakeStorage(initial = "{not-json")
        val repository = PersistentConfigRepository(storage)

        val config = repository.getConfig()

        assertEquals(LuminaConfigDefaults.apply(LuminaConfig()), config)
        assertEquals(1, storage.quarantined)
    }

    @Test
    fun updateConfigPersistsAReloadableConfig() = runBlocking {
        val storage = FakeStorage()
        val repository = PersistentConfigRepository(storage)

        repository.updateConfig { it.copy(app = it.app.copy(theme = "dark")) }

        assertEquals("dark", repository.getConfig().app.theme)
        val reloaded = PersistentConfigRepository(FakeStorage(initial = storage.content))
        assertEquals("dark", reloaded.getConfig().app.theme)
    }

    @Test
    fun concurrentUpdatesLeaveThePersistedConfigConsistent() = runBlocking {
        val storage = FakeStorage()
        val repository = PersistentConfigRepository(storage)

        coroutineScope {
            repeat(50) { index ->
                launch {
                    repository.updateConfig { it.copy(app = it.app.copy(theme = "theme-$index")) }
                }
            }
        }

        val reloaded = PersistentConfigRepository(FakeStorage(initial = storage.content))
        assertTrue(reloaded.getConfig().app.theme.startsWith("theme-"))
    }
}
