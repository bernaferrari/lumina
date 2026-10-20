package com.lumina.ui.navigation

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.navigation3.runtime.NavKey
import com.lumina.ui.res.Res
import com.lumina.ui.res.home_lumina
import com.lumina.ui.res.ui_saved_computers_206ac1
import com.lumina.ui.screens.SettingsPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class NativeNavigationTest {
    @Test
    fun onlySettingsAndSavedComputersArePagesOfTheirOwn() {
        assertTrue(isNativePage(LuminaSettingsRoute))
        assertTrue(isNativePage(LuminaSettingsDetailRoute("network")))
        assertTrue(isNativePage(LuminaAddressBookRoute))
        assertFalse(isNativePage(LuminaHomeRoute), "Home is the root, drawn by Compose")
        assertFalse(isNativePage(LuminaSessionRoute("office")), "A session stays in Compose over Home")
    }

    @Test
    fun pageTitlesNameEachPage() {
        assertEquals(SettingsPage.Overview.title, luminaPageTitle(LuminaSettingsRoute))
        assertEquals(SettingsPage.fromRoute("network").title, luminaPageTitle(LuminaSettingsDetailRoute("network")))
        assertEquals(Res.string.ui_saved_computers_206ac1, luminaPageTitle(LuminaAddressBookRoute))
        assertEquals(Res.string.home_lumina, luminaPageTitle(LuminaHomeRoute))
        assertEquals(Res.string.home_lumina, luminaPageTitle(Any()))
    }

    @Test
    fun onlySavedComputersHasItsOwnToolbarButton() {
        assertEquals(PageToolbarCommand.ADD_COMPUTER, pageToolbarCommand(LuminaAddressBookRoute))
        assertNull(pageToolbarCommand(LuminaSettingsRoute))
        assertNull(pageToolbarCommand(LuminaSettingsDetailRoute("network")))
        assertNull(pageToolbarCommand(LuminaHomeRoute))
    }

    @Test
    fun aPageToolbarTapIsDeliveredOnce() = runBlocking {
        val queue = PageCommandQueue()
        queue.send(PageToolbarCommand.ADD_COMPUTER)
        assertEquals(PageToolbarCommand.ADD_COMPUTER, withTimeout(1_000) { queue.commands.first() })
        assertNull(withTimeoutOrNull(100) { queue.commands.first() })
    }

    @Test
    fun pagesAddedInComposeMoveToTheSystemStack() {
        val pushed = mutableListOf<NavKey>()
        val immersive = mutableListOf<Boolean>()
        val native = NativeNavigation(push = { pushed += it }, pop = {}, onImmersiveChange = { immersive += it })
        val backStack = mutableStateListOf<NavKey>(LuminaHomeRoute)
        var time = 0L
        val scene = ImageComposeScene(10, 10, Density(1f)) { NativePageHandOff(backStack, native) }
        fun frame() = repeat(3) {
            Snapshot.sendApplyNotifications()
            time += 16_000_000L
            scene.render(time)
        }
        try {
            frame()
            assertEquals(listOf(false), immersive.distinct())

            backStack.add(LuminaSettingsRoute)
            frame()
            assertEquals(listOf<NavKey>(LuminaSettingsRoute), pushed, "Settings goes to the system stack")
            assertEquals(listOf<NavKey>(LuminaHomeRoute), backStack.toList(), "and leaves the Compose back stack")

            // Several pages at once keep their order.
            backStack.add(LuminaSettingsDetailRoute("network"))
            backStack.add(LuminaAddressBookRoute)
            frame()
            assertEquals(
                listOf(LuminaSettingsRoute, LuminaSettingsDetailRoute("network"), LuminaAddressBookRoute),
                pushed,
            )
            assertEquals(listOf<NavKey>(LuminaHomeRoute), backStack.toList())

            // A session stays in Compose; the system bar steps aside, then returns.
            backStack.add(LuminaSessionRoute("office"))
            frame()
            assertEquals(listOf<NavKey>(LuminaHomeRoute, LuminaSessionRoute("office")), backStack.toList())
            assertEquals(true, immersive.last())
            backStack.removeAt(backStack.lastIndex)
            frame()
            assertEquals(false, immersive.last())
            assertEquals(3, pushed.size, "Sessions are never pushed natively")
        } finally {
            scene.close()
        }
    }

    @Test
    fun everyToolbarCommandHasItsOwnHandler() {
        val handled = mutableListOf<String>()
        val actions = HomeToolbarActions(
            add = { handled += "add" },
            settings = { handled += "settings" },
            receivedFiles = { handled += "receivedFiles" },
            invitation = { handled += "invitation" },
        )
        for (command in HomeToolbarCommand.entries) {
            val before = handled.size
            actions.handle(command)
            assertEquals(before + 1, handled.size, "$command must reach exactly one handler")
        }
        assertEquals(HomeToolbarCommand.entries.size, handled.toSet().size, "No two commands may share a handler")
    }

    @Test
    fun aToolbarTapBeforeHomeCollectsIsDeliveredOnceWhenItDoes() = runBlocking {
        val queue = HomeCommandQueue()
        // Home is still loading (or behind the lock screen): nobody collects yet.
        queue.send(HomeToolbarCommand.SETTINGS)
        assertEquals(HomeToolbarCommand.SETTINGS, withTimeout(1_000) { queue.commands.first() })
        // Consumed: a Home composed later does not replay it.
        assertNull(withTimeoutOrNull(100) { queue.commands.first() })

        // While Home collects, each tap arrives once and in order.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val received = scope.async { queue.commands.take(2).toList() }
            delay(50)
            queue.send(HomeToolbarCommand.ADD)
            delay(20)
            queue.send(HomeToolbarCommand.INVITATION)
            assertEquals(
                listOf(HomeToolbarCommand.ADD, HomeToolbarCommand.INVITATION),
                withTimeout(1_000) { received.await() },
            )
        } finally {
            scope.cancel()
        }
    }
}
