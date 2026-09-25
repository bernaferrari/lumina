package com.luminaflex.ui.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.luminaflex.connectivity.vnc.parseVncDeepLinkHost
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.ui.components.LuminaRdpPasswordDialog
import com.luminaflex.ui.components.LuminaVncPasswordDialog
import com.luminaflex.ui.platform.LuminaBackHandler
import com.luminaflex.ui.platform.luminaPlatformBackShortcuts
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.screens.AddressBookScreen
import com.luminaflex.ui.screens.HomeScreen
import com.luminaflex.ui.screens.SessionScreen
import com.luminaflex.ui.screens.SettingsScreen
import com.luminaflex.ui.viewmodel.HomeSideEffect
import com.luminaflex.ui.viewmodel.HomeViewModel
import com.luminaflex.ui.viewmodel.session.SessionConnectCoordinator
import com.luminaflex.ui.viewmodel.session.SessionCredentialKind
import com.luminaflex.ui.viewmodel.session.SessionLaunchCredential
import com.luminaflex.ui.viewmodel.session.requiredSessionCredential
import kotlinx.coroutines.CancellationException
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaNavHost(initialDeepLink: String? = null, deepLinkRevision: Int = 0, homeViewModel: HomeViewModel = koinInject()) {
    var homeResumeToken by remember { mutableIntStateOf(0) }
    var requestedSessionExit by remember { mutableStateOf<LuminaSessionRoute?>(null) }
    val backStack = rememberNavBackStack(luminaNavSavedStateConfig, LuminaHomeRoute)
    val snackbarHostState = remember { SnackbarHostState() }
    val sessionConnect: SessionConnectCoordinator = koinInject()
    val launchGate = remember { SessionLaunchGate() }
    var launchCredential by remember { mutableStateOf<SessionLaunchCredential?>(null) }
    // A session route stays "over home" until its first frame connects, so connecting,
    // identity checks, and failures are answered in context instead of on an empty screen.
    var establishedSession by remember { mutableStateOf<LuminaSessionRoute?>(null) }

    suspend fun requestSession(hostId: String, companionMode: Boolean = false) {
        if (!LuminaNavigationPolicy.shouldOpenSession(backStack.lastOrNull(), hostId) || !launchGate.begin()) return
        try {
            val profile = sessionConnect.resolveProfile(hostId)
            val kind = requiredSessionCredential(profile, hostId, sessionConnect.vncPassword(hostId), sessionConnect.rdpPassword(hostId))
            if (kind == null) {
                backStack.add(LuminaSessionRoute(hostId, companionMode))
            } else {
                launchGate.offer(PendingSessionLaunch(hostId, companionMode, profile, kind))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            homeViewModel.cancelSessionLaunch()
            snackbarHostState.showSnackbar("Could not read this computer's sign-in details. Try again.")
        } finally {
            launchGate.finishResolving()
        }
    }
    fun cancelLaunch() {
        launchGate.cancel()
        launchCredential = null
        homeViewModel.cancelSessionLaunch()
    }
    fun submitLaunch(pending: PendingSessionLaunch, profile: ConnectionProfile, password: String) {
        if (!launchGate.take(pending)) return
        launchCredential = SessionLaunchCredential(profile, password, pending.hostId)
        backStack.add(LuminaSessionRoute(pending.hostId, pending.companionMode))
    }

    val deepLinkHostId =
        remember(initialDeepLink) {
            initialDeepLink?.takeUnless { it.startsWith("lumina://", ignoreCase = true) }?.let(::parseVncDeepLinkHost)
        }
    val spatialSpec = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val detailTransitionMetadata =
        remember {
            val enterEasing = CubicBezierEasing(0f, 0f, 0f, 1f)
            val exitEasing = CubicBezierEasing(0.3f, 0f, 1f, 1f)
            NavDisplay.transitionSpec {
                ContentTransform(
                    targetContentEnter =
                    slideInHorizontally(
                        animationSpec = tween(durationMillis = 220, easing = enterEasing),
                        initialOffsetX = { width -> width },
                    ),
                    initialContentExit = ExitTransition.None,
                )
            } +
                NavDisplay.popTransitionSpec {
                    ContentTransform(
                        targetContentEnter = EnterTransition.None,
                        initialContentExit =
                        slideOutHorizontally(
                            animationSpec = tween(durationMillis = 180, easing = exitEasing),
                            targetOffsetX = { width -> width },
                        ),
                    )
                } +
                NavDisplay.predictivePopTransitionSpec {
                    ContentTransform(
                        targetContentEnter = EnterTransition.None,
                        initialContentExit =
                        slideOutHorizontally(
                            animationSpec = tween(durationMillis = 180, easing = exitEasing),
                            targetOffsetX = { width -> width },
                        ),
                    )
                }
        }

    // Entering a session is a cut (home is still drawn underneath); leaving one fades back to home.
    val sessionTransitionMetadata =
        remember {
            NavDisplay.transitionSpec {
                ContentTransform(targetContentEnter = EnterTransition.None, initialContentExit = ExitTransition.None)
            } +
                NavDisplay.popTransitionSpec {
                    ContentTransform(
                        targetContentEnter = EnterTransition.None,
                        initialContentExit = fadeOut(tween(durationMillis = 160)),
                    )
                } +
                NavDisplay.predictivePopTransitionSpec {
                    ContentTransform(
                        targetContentEnter = EnterTransition.None,
                        initialContentExit = fadeOut(tween(durationMillis = 160)),
                    )
                }
        }

    val popCurrentRoute: () -> Unit = {
        if (backStack.size > 1) {
            val current = backStack.lastOrNull()
            backStack.removeLastOrNull()
            if (LuminaNavigationPolicy.returnsFromSession(current)) homeResumeToken++
            if (establishedSession == current) establishedSession = null
            if (requestedSessionExit == current) requestedSessionExit = null
        }
    }
    val navigateBack: () -> Unit = {
        when (val current = backStack.lastOrNull()) {
            is LuminaSessionRoute -> requestedSessionExit = current
            else -> popCurrentRoute()
        }
    }

    LuminaBackHandler(enabled = backStack.size > 1, onBack = navigateBack)

    DisposableEffect(homeViewModel) {
        onDispose(homeViewModel::close)
    }

    LaunchedEffect(homeViewModel) {
        homeViewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is HomeSideEffect.NavigateToSession -> {
                    requestSession(effect.hostId, effect.companionMode)
                }
                is HomeSideEffect.CopyConfigYaml -> {
                    writeClipboardText(effect.yaml)
                    snackbarHostState.showSnackbar("Connectivity settings copied")
                }
                is HomeSideEffect.ShowMessage -> snackbarHostState.showSnackbar(effect.message)
            }
        }
    }

    LaunchedEffect(deepLinkHostId) {
        val hostId = deepLinkHostId ?: return@LaunchedEffect
        if (backStack.none { it is LuminaSessionRoute && it.hostId == hostId }) {
            requestSession(hostId)
        }
    }

    LaunchedEffect(initialDeepLink, deepLinkRevision) {
        val raw = initialDeepLink ?: return@LaunchedEffect
        if (raw.startsWith("lumina://host?", ignoreCase = true)) {
            while (backStack.size > 1) backStack.removeLastOrNull()
            homeViewModel.previewPairing(raw)
        }
    }

    Box(
        modifier =
        Modifier
            .fillMaxSize()
            .luminaPlatformBackShortcuts(
                enabled = backStack.size > 1,
                escapeNavigatesBack = LuminaNavigationPolicy.desktopEscapeNavigatesBack(backStack.lastOrNull()),
                onBack = navigateBack,
            ),
    ) {
        NavDisplay(
            backStack = backStack,
            onBack = navigateBack,
            transitionSpec = {
                slideInHorizontally(spatialSpec) { it / 3 } + fadeIn(effectsSpec) togetherWith
                    slideOutHorizontally(spatialSpec) { -it / 4 } + fadeOut(effectsSpec)
            },
            popTransitionSpec = {
                slideInHorizontally(spatialSpec) { -it / 3 } + fadeIn(effectsSpec) togetherWith
                    slideOutHorizontally(spatialSpec) { it / 4 } + fadeOut(effectsSpec)
            },
            predictivePopTransitionSpec = {
                slideInHorizontally(spatialSpec) { -it / 3 } + fadeIn(effectsSpec) togetherWith
                    slideOutHorizontally(spatialSpec) { it / 4 } + fadeOut(effectsSpec)
            },
            entryProvider =
            entryProvider {
                entry<LuminaHomeRoute> {
                    HomeScreen(
                        onOpenSettings = { backStack.add(LuminaSettingsRoute) },
                        homeResumeToken = homeResumeToken,
                        onShowMessage = { message ->
                            snackbarHostState.currentSnackbarData?.dismiss()
                            snackbarHostState.showSnackbar(message)
                        },
                        viewModel = homeViewModel,
                    )
                }
                entry<LuminaAddressBookRoute>(metadata = detailTransitionMetadata) {
                    AddressBookScreen(
                        onBack = navigateBack,
                        viewModel = homeViewModel,
                    )
                }
                entry<LuminaSettingsRoute>(metadata = detailTransitionMetadata) {
                    SettingsScreen(
                        onBack = navigateBack,
                        onOpenSavedComputers = { backStack.add(LuminaAddressBookRoute) },
                        onOpenSection = { section ->
                            backStack.add(LuminaSettingsDetailRoute(section))
                        },
                        viewModel = homeViewModel,
                    )
                }
                entry<LuminaSettingsDetailRoute>(metadata = detailTransitionMetadata) { route ->
                    SettingsScreen(
                        onBack = navigateBack,
                        section = route.section,
                        onOpenSection = { section ->
                            if (route.section != section) {
                                backStack.add(LuminaSettingsDetailRoute(section))
                            }
                        },
                        viewModel = homeViewModel,
                    )
                }
                entry<LuminaSessionRoute>(metadata = sessionTransitionMetadata) { route ->
                    val overHome = establishedSession != route && !route.companionMode
                    Box(Modifier.fillMaxSize()) {
                        if (overHome) {
                            // The same home, still visible behind the connection dialog.
                            HomeScreen(
                                homeResumeToken = homeResumeToken,
                                viewModel = homeViewModel,
                            )
                        }
                        SessionScreen(
                            hostId = route.hostId,
                            companionMode = route.companionMode,
                            launchCredential = launchCredential?.takeIf { it.hostId == route.hostId },
                            onLaunchCredentialConsumed = { launchCredential = null },
                            exitRequested = requestedSessionExit == route,
                            onExitRequestHandled = { requestedSessionExit = null },
                            onDisconnect = popCurrentRoute,
                            overHome = overHome,
                            onConnected = { establishedSession = route },
                        )
                    }
                }
            },
        )
        launchGate.pending?.let { pending ->
            when (pending.kind) {
                SessionCredentialKind.VNC -> LuminaVncPasswordDialog(
                    visible = true,
                    displayName = pending.profile.name.takeUnless { it == "Default" }.orEmpty().ifBlank { pending.hostId },
                    authMode = pending.profile.vncAuthMode,
                    initialUsername = pending.profile.vncUsername,
                    onDismiss = ::cancelLaunch,
                    onSubmit = { password, username ->
                        submitLaunch(pending, pending.profile.copy(vncUsername = username ?: pending.profile.vncUsername), password)
                    },
                )
                SessionCredentialKind.RDP -> LuminaRdpPasswordDialog(
                    visible = true,
                    displayName = pending.profile.name.takeUnless { it == "Default" }.orEmpty().ifBlank { pending.hostId },
                    initialUsername = pending.profile.rdpUsername,
                    initialDomain = pending.profile.rdpDomain,
                    onDismiss = ::cancelLaunch,
                    onSubmit = { password, username, domain ->
                        submitLaunch(pending, pending.profile.copy(rdpUsername = username, rdpDomain = domain), password)
                    },
                )
            }
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
        )
    }
}
