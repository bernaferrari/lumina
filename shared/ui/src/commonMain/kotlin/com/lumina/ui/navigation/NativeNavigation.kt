package com.lumina.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavKey
import com.lumina.ui.screens.AddressBookScreen
import com.lumina.ui.screens.SettingsPage
import com.lumina.ui.screens.SettingsScreen
import com.lumina.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.koin.compose.koinInject

/**
 * On iOS 26 the system owns the navigation bar and back stack, so they wear Liquid Glass
 * and behave like every other iPhone app (edge swipe back, long-press back history), while
 * Compose keeps drawing each page. Null everywhere else, where Compose navigates as before.
 *
 * Only Settings and Saved computers are pages of their own. A remote session stays in
 * Compose over Home: it needs every pixel and has its own controls.
 */
class NativeNavigation(
    /** Show [route] as a page on the system's stack. */
    val push: (NavKey) -> Unit,
    /** Leave the current page. */
    val pop: () -> Unit,
    /** Leave every page for Home, e.g. to show a session a page asked for. */
    val popToRoot: () -> Unit = {},
    /** A session covers the window: the system bar steps aside, and comes back after. */
    val onImmersiveChange: (Boolean) -> Unit = {},
    /** Home's occasional buttons, shown in the system toolbar only when they have a use. */
    val onHomeExtras: (receivedFiles: Boolean, invitation: Boolean) -> Unit = { _, _ -> },
    /** Taps on Home's toolbar buttons, each delivered once: see [HomeCommandQueue]. */
    val homeCommands: Flow<HomeToolbarCommand> = emptyFlow(),
    /** Root Home's model, shared by the root and every page pushed over it. */
    val home: NativeHomeModel = NativeHomeModel(),
)

/** What the system toolbar on Home asks Compose to do. */
enum class HomeToolbarCommand {
    ADD,
    SETTINGS,
    RECEIVED_FILES,
    INVITATION,
}

/** Home's handlers, one per [HomeToolbarCommand]. */
internal class HomeToolbarActions(
    val add: () -> Unit,
    val settings: () -> Unit,
    val receivedFiles: () -> Unit,
    val invitation: () -> Unit,
) {
    fun handle(command: HomeToolbarCommand) = when (command) {
        HomeToolbarCommand.ADD -> add()
        HomeToolbarCommand.SETTINGS -> settings()
        HomeToolbarCommand.RECEIVED_FILES -> receivedFiles()
        HomeToolbarCommand.INVITATION -> invitation()
    }
}

/**
 * Taps on Home's system toolbar. Each is delivered to exactly one collector, and a tap
 * made while no Home is collecting (still loading, behind the lock screen) waits for it
 * instead of being dropped. Only the latest waiting tap is kept.
 */
class HomeCommandQueue {
    private val pending = Channel<HomeToolbarCommand>(capacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val commands: Flow<HomeToolbarCommand> = pending.receiveAsFlow()

    fun send(command: HomeToolbarCommand) {
        pending.trySend(command)
    }
}

/**
 * Root Home's [HomeViewModel], lent to the pages pushed over it. Each page is a separate
 * Compose root; a model of its own per page ran its own discovery, auto-connect and
 * config collectors on the app scope and showed state different from Home's.
 */
class NativeHomeModel {
    internal var current: HomeViewModel? by mutableStateOf(null)
        private set

    internal fun attach(model: HomeViewModel) {
        current = model
    }

    internal fun detach(model: HomeViewModel) {
        if (current === model) current = null
    }
}

val LocalNativeNavigation = staticCompositionLocalOf<NativeNavigation?> { null }

/** Routes that become pages on the system's stack rather than Compose destinations. */
internal fun isNativePage(route: NavKey): Boolean =
    route is LuminaSettingsRoute || route is LuminaSettingsDetailRoute || route is LuminaAddressBookRoute

/** The title the system bar shows for a page (and in its long-press back history). */
fun luminaPageTitle(route: Any): String = when (route) {
    is LuminaSettingsRoute -> SettingsPage.Overview.title
    is LuminaSettingsDetailRoute -> SettingsPage.fromRoute(route.section).title
    is LuminaAddressBookRoute -> "Manage computers"
    else -> "Lumina"
}

/**
 * Moves every native page Compose adds to [backStack] onto the system's stack, and tells
 * the system bar whether a session covers the window.
 */
internal fun handOffNativePages(stack: List<NavKey>, backStack: MutableList<NavKey>, native: NativeNavigation) {
    val pages = stack.filter(::isNativePage)
    if (pages.isNotEmpty()) {
        pages.forEach(native.push)
        backStack.removeAll(pages)
    }
    native.onImmersiveChange(stack.any { it is LuminaSessionRoute })
}

/** iOS 26: pages go to the system's stack; Compose keeps Home and the session. */
@Composable
internal fun NativePageHandOff(backStack: MutableList<NavKey>, native: NativeNavigation?) {
    if (native == null) return
    LaunchedEffect(native, backStack) {
        snapshotFlow { backStack.toList() }.collect { stack -> handOffNativePages(stack, backStack, native) }
    }
}

/** One page on its own, hosted by the system's navigation stack. */
@Composable
internal fun LuminaNativePage(route: NavKey, native: NativeNavigation) {
    val shared = native.home.current
    if (shared != null) {
        NativePageContent(route, native, shared)
        return
    }
    // No root Home to borrow from (never the case on iOS): own a model for this page only.
    val viewModel: HomeViewModel = koinInject()
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
    NativePageContent(route, native, viewModel)
}

@Composable
private fun NativePageContent(route: NavKey, native: NativeNavigation, viewModel: HomeViewModel) {
    when (route) {
        is LuminaSettingsRoute -> SettingsScreen(
            viewModel = viewModel,
            onBack = native.pop,
            onOpenSavedComputers = { native.push(LuminaAddressBookRoute) },
            onOpenSection = { native.push(LuminaSettingsDetailRoute(it)) },
        )
        is LuminaSettingsDetailRoute -> SettingsScreen(
            viewModel = viewModel,
            onBack = native.pop,
            section = route.section,
            onOpenSection = { section -> if (section != route.section) native.push(LuminaSettingsDetailRoute(section)) },
        )
        is LuminaAddressBookRoute -> AddressBookScreen(onBack = native.pop, viewModel = viewModel)
        else -> Unit
    }
}
