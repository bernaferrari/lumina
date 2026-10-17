package com.lumina.ui.config

import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalComposeUiApi::class)
class ConfigStateTest {
    /** Builds a new cold flow per call, as any ConfigRepository may. */
    private class CountingConfigRepository : ConfigRepository {
        val state = MutableStateFlow(LuminaConfig())
        val calls = AtomicInteger()
        val subscriptions = AtomicInteger()

        override fun observeConfig(): Flow<LuminaConfig> {
            calls.incrementAndGet()
            return flow {
                subscriptions.incrementAndGet()
                emitAll(state)
            }
        }

        override suspend fun getConfig(): LuminaConfig = state.value

        override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
            state.value = transform(state.value)
        }

        override suspend fun loadFromYaml(yaml: String): LuminaConfig = state.value

        override suspend fun exportToYaml(): String = ""
    }

    @Test
    fun recompositionKeepsOneConfigCollector() {
        val repository = CountingConfigRepository()
        val tick = mutableIntStateOf(0)
        var seenTheme = ""
        val scene = ImageComposeScene(200, 100, Density(1f)) {
            val config by repository.collectConfigAsState()
            seenTheme = config.app.theme
            Text("${tick.intValue} ${config.app.theme}")
        }
        try {
            var time = 0L
            fun frame() {
                Snapshot.sendApplyNotifications()
                time += 16_000_000L
                scene.render(time)
            }
            frame()
            repeat(6) {
                tick.intValue++
                frame()
            }
            repository.state.value = repository.state.value.let { it.copy(app = it.app.copy(theme = "dark")) }
            repeat(3) { frame() }

            assertEquals("dark", seenTheme, "Config updates still reach the screen")
            assertEquals(1, repository.calls.get(), "observeConfig() must be called once, not per recomposition")
            assertEquals(1, repository.subscriptions.get(), "Recomposition must not restart the config collector")
        } finally {
            scene.close()
        }
    }
}
