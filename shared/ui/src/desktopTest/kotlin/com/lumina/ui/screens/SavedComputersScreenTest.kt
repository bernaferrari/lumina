package com.lumina.ui.screens

import androidx.compose.runtime.CompositionLocalProvider
import com.lumina.domain.model.Platform
import com.lumina.ui.navigation.LocalNativeNavigation
import com.lumina.ui.navigation.NativeNavigation
import com.lumina.ui.navigation.PageCommandQueue
import com.lumina.ui.navigation.PageToolbarCommand
import com.lumina.ui.platform.SavedComputersAddPlacement
import com.lumina.ui.res.Res
import com.lumina.ui.res.ab_no_saved
import com.lumina.ui.res.add_address_or_invite
import com.lumina.ui.res.ui_saved_computers_206ac1
import com.lumina.ui.testing.UiScene
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.home.HomeNativeSessionRoutingTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.compose.resources.getString
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SavedComputersScreenTest {
    private fun withHomeModel(saved: Int, block: (HomeViewModel) -> Unit) {
        val (vm, close) = runBlocking { HomeNativeSessionRoutingTest().navigationFixture() }
        try {
            repeat(saved) { vm.addSavedHost("computer-$it", "Computer $it", Platform.LINUX, "", null) }
            runBlocking { withTimeout(5_000) { vm.container.stateFlow.first { it.addressBook.size == saved } } }
            block(vm)
        } finally {
            runBlocking { close() }
        }
    }

    private fun text(resource: org.jetbrains.compose.resources.StringResource) = runBlocking { getString(resource) }

    @Test
    fun emptyShowsOnlyItsOwnAddOnEveryPlatform() = withHomeModel(saved = 0) { vm ->
        for (placement in SavedComputersAddPlacement.entries) {
            UiScene(390, 844, vm) { AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = placement) }.use { scene ->
                assertTrue(text(Res.string.ab_no_saved) in scene.texts(), "$placement: empty state")
                assertNotNull(scene.tagged(SAVED_COMPUTERS_EMPTY_ADD_TAG), "$placement: the empty state's Add")
                assertNull(scene.tagged(SAVED_COMPUTERS_ADD_TAG), "$placement: no second Add beside the empty state's")
                scene.click(SAVED_COMPUTERS_EMPTY_ADD_TAG)
                assertTrue(text(Res.string.add_address_or_invite) in scene.texts(), "$placement: Add opens Home's Add computer")
            }
        }
    }

    @Test
    fun aListKeepsAddWhereThePlatformPutsIt() = withHomeModel(saved = 2) { vm ->
        for (placement in SavedComputersAddPlacement.entries - SavedComputersAddPlacement.SystemToolbar) {
            UiScene(390, 844, vm) { AddressBookScreen(onBack = {}, viewModel = vm, addPlacement = placement) }.use { scene ->
                assertTrue(text(Res.string.ui_saved_computers_206ac1) in scene.texts(), "$placement: the page is called Saved computers")
                assertNull(scene.tagged(SAVED_COMPUTERS_EMPTY_ADD_TAG), "$placement: no empty state")
                scene.click(SAVED_COMPUTERS_ADD_TAG)
                assertTrue(text(Res.string.add_address_or_invite) in scene.texts(), "$placement: Add opens Home's Add computer")
            }
        }
    }

    @Test
    fun addingFromSavedComputersSavesWithoutConnecting() = withHomeModel(saved = 0) { vm ->
        vm.saveAddress("studio.local")
        val saved = runBlocking { withTimeout(5_000) { vm.container.stateFlow.first { it.addressBook.isNotEmpty() } } }
        val entry = saved.addressBook.single()
        assertTrue(entry.hostId == "studio.local" && entry.displayName == "Studio", "Saved by address, named as Lumina shows it: $entry")
        assertTrue(
            saved.connectionStatus == com.lumina.domain.model.ConnectionStatus.DISCONNECTED,
            "Saving opens no session",
        )
    }

    @Test
    fun underTheSystemBarTheToolbarsPlusOpensAdd() = withHomeModel(saved = 2) { vm ->
        val commands = PageCommandQueue()
        val native = NativeNavigation(push = {}, pop = {}, pageCommands = commands.commands)
        UiScene(390, 844, vm) {
            CompositionLocalProvider(LocalNativeNavigation provides native) { AddressBookScreen(onBack = {}, viewModel = vm) }
        }.use { scene ->
            assertNull(scene.tagged(SAVED_COMPUTERS_ADD_TAG), "The system toolbar holds Add; the page draws none")
            assertFalse(text(Res.string.ui_saved_computers_206ac1) in scene.texts(), "The system bar draws the title")
            commands.send(PageToolbarCommand.ADD_COMPUTER)
            Thread.sleep(100)
            scene.settle()
            assertTrue(text(Res.string.add_address_or_invite) in scene.texts(), "The toolbar's + opens Add computer")
        }
    }
}
