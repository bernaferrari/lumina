package com.lumina.ios

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import com.lumina.ui.LuminaApp
import com.lumina.ui.di.startLuminaKoin
import com.lumina.ui.navigation.HomeCommandQueue
import com.lumina.ui.navigation.HomeToolbarCommand
import com.lumina.ui.navigation.NativeHomeModel
import com.lumina.ui.navigation.NativeNavigation
import com.lumina.ui.navigation.PageCommandQueue
import com.lumina.ui.navigation.PageToolbarCommand
import com.lumina.ui.navigation.luminaPageTitleText
import com.lumina.ui.navigation.pageToolbarCommand
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import platform.UIKit.UIViewController

private var koinStarted = false
private data class InvitationLink(val uri: String? = null, val revision: Int = 0)
private val invitationLinks = MutableStateFlow(InvitationLink())

/** Links opened from outside: invitations, and pairing codes scanned with the Camera app. */
fun openInvitation(raw: String) {
    val accepted = listOf("lumina://connect?", "lumina://pair?", "lumina://host?").any { raw.startsWith(it, ignoreCase = true) }
    if (accepted) {
        invitationLinks.update { InvitationLink(raw, it.revision + 1) }
    }
}

private fun ensureKoin() {
    if (!koinStarted) {
        startLuminaKoin()
        koinStarted = true
    }
}

/** Before iOS 26: Compose draws everything, navigation included. */
@Suppress("ktlint:standard:function-naming")
fun MainViewController(): UIViewController = ComposeUIViewController {
    ensureKoin()
    val link by invitationLinks.collectAsState()
    LuminaApp(initialDeepLink = link.uri, deepLinkRevision = link.revision)
}

private val homeCommands = HomeCommandQueue()
private val pageCommands = PageCommandQueue()

/** Root Home's model, lent to every page Swift pushes over it. */
private val nativeHome = NativeHomeModel()

/**
 * Home's system toolbar buttons, the only names Swift may send. Each is exactly one
 * [HomeToolbarCommand], which Home handles exhaustively; Swift writes `.add`, `.settings`, ...
 */
enum class HomeToolbarButton(internal val command: HomeToolbarCommand) {
    ADD(HomeToolbarCommand.ADD),
    SETTINGS(HomeToolbarCommand.SETTINGS),
    RECEIVED_FILES(HomeToolbarCommand.RECEIVED_FILES),
    INVITATION(HomeToolbarCommand.INVITATION),
}

/** A tap on one of Home's system toolbar buttons; kept until Home can take it. */
fun homeCommand(button: HomeToolbarButton) {
    homeCommands.send(button.command)
}

/** The title the system bar shows for a page, in the app's language. */
fun pageTitle(route: Any): String = luminaPageTitleText(route)

/**
 * A page's own system toolbar button, the only names Swift may send for it. Each is exactly
 * one [PageToolbarCommand], which its page handles; Swift writes `.addComputer`.
 */
enum class PageToolbarButton(internal val command: PageToolbarCommand) {
    ADD_COMPUTER(PageToolbarCommand.ADD_COMPUTER),
}

/** The button the system toolbar shows on [route]'s page, or null when it has none. */
fun pageToolbarButton(route: Any): PageToolbarButton? =
    pageToolbarCommand(route)?.let { command -> PageToolbarButton.entries.first { it.command == command } }

/** A tap on a page's system toolbar button; kept until the page can take it. */
fun pageCommand(button: PageToolbarButton) {
    pageCommands.send(button.command)
}

/**
 * iOS 26 root: Home (and any session over it) in Compose, inside the system's navigation
 * stack. Pages Compose opens are handed to [onPush]; Swift pushes them natively.
 */
@Suppress("ktlint:standard:function-naming")
fun NativeRootViewController(
    onPush: (Any) -> Unit,
    onPop: () -> Unit,
    onPopToRoot: () -> Unit,
    onImmersive: (Boolean) -> Unit,
    onHomeExtras: (Boolean, Boolean) -> Unit,
    onAppearance: (Long, Boolean) -> Unit,
): UIViewController = ComposeUIViewController {
    ensureKoin()
    val link by invitationLinks.collectAsState()
    LuminaApp(
        initialDeepLink = link.uri,
        deepLinkRevision = link.revision,
        nativeNavigation = NativeNavigation(
            push = { onPush(it) },
            pop = onPop,
            popToRoot = onPopToRoot,
            onImmersiveChange = onImmersive,
            onHomeExtras = onHomeExtras,
            homeCommands = homeCommands.commands,
            home = nativeHome,
        ),
        onAppearance = onAppearance,
    )
}

/** One page pushed on the system's navigation stack, drawn by Compose. */
@Suppress("ktlint:standard:function-naming")
fun PageViewController(route: Any, onPush: (Any) -> Unit, onPop: () -> Unit, onToolbarVisible: (Boolean) -> Unit): UIViewController =
    ComposeUIViewController {
        ensureKoin()
        LuminaApp(
            nativeNavigation = NativeNavigation(
                push = { onPush(it) },
                pop = onPop,
                pageCommands = pageCommands.commands,
                onPageToolbarVisible = onToolbarVisible,
                home = nativeHome,
            ),
            page = route,
        )
    }
