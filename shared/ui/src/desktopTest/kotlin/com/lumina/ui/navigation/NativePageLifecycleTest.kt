package com.lumina.ui.navigation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.home.HomeNativeSessionRoutingTest
import kotlinx.coroutines.runBlocking
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class NativePageLifecycleTest {
    @Test
    fun poppingEachNativePageCancelsItsActualFactoryViewModel() = runBlocking {
        for (route in listOf(LuminaSettingsDetailRoute("network"), LuminaAddressBookRoute)) {
            val (model, release) = HomeNativeSessionRoutingTest().navigationFixture()
            val shown = mutableStateOf(true)
            var created = 0
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
            val logFile = java.nio.file.Files.createTempFile("lumina-navigation", ".jsonl")
            val logger = com.lumina.eventlog.InteractionLogger(
                com.lumina.eventlog.JsonlEventLogWriter(logFile.toString()),
                com.lumina.ui.viewmodel.session.FakeConfigRepository(com.lumina.domain.model.LuminaConfig()),
                com.lumina.plugins.DefaultPluginEventBus(),
                scope,
            )
            val koin = koinApplication {
                modules(
                    module {
                        factory<HomeViewModel> {
                            created++
                            model
                        }
                        single<com.lumina.eventlog.InteractionLogger> { logger }
                        single<com.lumina.domain.repository.ConfigRepository> {
                            com.lumina.ui.viewmodel.session.FakeConfigRepository(com.lumina.domain.model.LuminaConfig())
                        }
                        single { com.lumina.ui.security.AppLockSession() }
                    },
                )
            }
            val scene = ImageComposeScene(800, 600, Density(1f)) {
                KoinIsolatedContext(koin) {
                    LuminaTheme {
                        if (shown.value) LuminaNativePage(route, NativeNavigation(push = {}, pop = { shown.value = false }))
                    }
                }
            }
            try {
                repeat(4) { scene.render(it * 16_000_000L).close() }
                assertTrue(created == 1)
                assertFalse(model.openSettings().also { it.join() }.isCancelled)
                shown.value = false
                Snapshot.sendApplyNotifications()
                repeat(4) { scene.render((it + 4) * 16_000_000L).close() }
                assertTrue(model.openSettings().also { it.join() }.isCancelled, "A popped page must retire its collectors and intents")
            } finally {
                scene.close()
                koin.close()
                scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                java.nio.file.Files.deleteIfExists(logFile)
                release()
            }
        }
    }
}
