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

    @Test
    fun pagesBorrowRootHomeInsteadOfStartingTheirOwnModel() = runBlocking {
        val (root, release) = HomeNativeSessionRoutingTest().navigationFixture()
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
                        error("A native page must not build a HomeViewModel of its own")
                    }
                    single<com.lumina.eventlog.InteractionLogger> { logger }
                    single { com.lumina.ui.security.AppLockSession() }
                    single<com.lumina.domain.repository.ConfigRepository> {
                        com.lumina.ui.viewmodel.session.FakeConfigRepository(com.lumina.domain.model.LuminaConfig())
                    }
                },
            )
        }
        val home = NativeHomeModel().apply { attach(root) }
        val route = mutableStateOf<androidx.navigation3.runtime.NavKey?>(null)
        var time = 0L
        val scene = ImageComposeScene(800, 600, Density(1f)) {
            KoinIsolatedContext(koin) {
                LuminaTheme {
                    route.value?.let { LuminaNativePage(it, NativeNavigation(push = {}, pop = { route.value = null }, home = home)) }
                }
            }
        }
        fun frames() = repeat(4) {
            Snapshot.sendApplyNotifications()
            time += 16_000_000L
            scene.render(time).close()
        }
        try {
            // Push and pop every page a few times, as a user browsing Settings would.
            repeat(3) {
                for (page in listOf(LuminaSettingsRoute, LuminaSettingsDetailRoute("network"), LuminaAddressBookRoute)) {
                    route.value = page
                    frames()
                    route.value = null
                    frames()
                }
            }
            assertTrue(created == 0, "Every page must use root Home's model; $created were built")
            assertFalse(root.openSettings().also { it.join() }.isCancelled, "Popping a page must not close root Home's model")
        } finally {
            scene.close()
            koin.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
            java.nio.file.Files.deleteIfExists(logFile)
            release()
        }
    }
}
