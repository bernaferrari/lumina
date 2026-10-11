package com.lumina.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.navigation3.runtime.NavKey
import com.lumina.ui.screens.AddressBookScreen
import com.lumina.ui.screens.SettingsPage
import com.lumina.ui.screens.SettingsScreen
import com.lumina.ui.viewmodel.HomeViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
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
    /** A session covers the window: the system bar steps aside, and comes back after. */
    val onImmersiveChange: (Boolean) -> Unit = {},
    /** Home's occasional buttons, shown in the system toolbar only when they have a use. */
    val onHomeExtras: (receivedFiles: Boolean, invitation: Boolean) -> Unit = { _, _ -> },
    /** Taps on Home's toolbar buttons: see [HomeToolbarCommand]. */
    val homeCommands: Flow<String> = emptyFlow(),
)

/** What the system toolbar on Home asks Compose to do. */
object HomeToolbarCommand {
    const val ADD = "add"
    const val SETTINGS = "settings"
    const val RECEIVED_FILES = "receivedFiles"
    const val INVITATION = "invitation"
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

/** One page on its own, hosted by the system's navigation stack. */
@Composable
internal fun LuminaNativePage(route: NavKey, native: NativeNavigation) {
    val viewModel: HomeViewModel = koinInject()
    DisposableEffect(viewModel) { onDispose(viewModel::close) }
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
