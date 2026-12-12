package com.lumina.ui.navigation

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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.lumina.connectivity.vnc.parseVncDeepLinkHost
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.ConnectionProfile
import com.lumina.ui.components.LuminaRdpPasswordDialog
import com.lumina.ui.components.LuminaVncPasswordDialog
import com.lumina.ui.components.home.AddComputerFlow
import com.lumina.ui.components.home.AddComputerOutcome
import com.lumina.ui.components.home.rememberAddComputerFlowState
import com.lumina.ui.platform.LuminaBackHandler
import com.lumina.ui.platform.PictureInPicture
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.luminaPlatformBackShortcuts
import com.lumina.ui.platform.writeClipboardText
import com.lumina.ui.res.Res
import com.lumina.ui.res.app_connectivity_settings_copied
import com.lumina.ui.res.app_couldn_t_open_this_computer_try
import com.lumina.ui.screens.AddressBookScreen
import com.lumina.ui.screens.HomeScreen
import com.lumina.ui.screens.PendingRelayInvitation
import com.lumina.ui.screens.SessionScreen
import com.lumina.ui.screens.SettingsScreen
import com.lumina.ui.text.resolve
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.session.SessionConnectCoordinator
import com.lumina.ui.viewmodel.session.SessionCredentialKind
import com.lumina.ui.viewmodel.session.SessionLaunchCredential
import com.lumina.ui.viewmodel.session.requiredSessionCredential
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaNavHost(initialDeepLink: String? = null, deepLinkRevision: Int = 0, homeViewModel: HomeViewModel = koinInject()) {
    val l10nCouldnTOpenThis = stringResource(Res.string.app_couldn_t_open_this_computer_try)
    val l10nConnectivitySettingsCopied = stringResource(Res.string.app_connectivity_settings_copied)
    val pictureInPictureActive = PictureInPicture.active
    val homeResume = remember { HomeResumeSignal() }
    var requestedSessionExit by remember { mutableStateOf<LuminaSessionRoute?>(null) }
    val backStack = rememberNavBackStack(luminaNavSavedStateConfig, LuminaHomeRoute)
    // iOS 26: pages go to the system's stack; Compose keeps Home and the session.
    val native = LocalNativeNavigation.current
    NativePageHandOff(backStack, native)
    if (native != null) {
        // Pages pushed over Home show (and change) this Home's state, not a copy of their own.
        DisposableEffect(native, homeViewModel) {
            native.home.attach(homeViewModel)
            onDispose { native.home.detach(homeViewModel) }
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarClearance = remember { androidx.compose.runtime.mutableStateOf(0.dp) }
    val snackbarScope = rememberCoroutineScope()
    val receivedFilesHistory: ReceivedFilesHistory = koinInject()
    LaunchedEffect(receivedFilesHistory) {
        receivedFilesHistory.messages.collect { message ->
            snackbarScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                snackbarHostState.showSnackbar(message.resolve())
            }
        }
    }
    val sessionConnect: SessionConnectCoordinator = koinInject()
    val launchGate = remember { SessionLaunchGate() }
    val launchController = remember(sessionConnect, homeViewModel) {
        SessionLaunchController(
            shouldOpenSession = LuminaNavigationPolicy::shouldOpenSession,
            resolveProfile = sessionConnect::resolveProfile,
            requiredCredential = { profile, hostId ->
                requiredSessionCredential(profile, hostId) { kind ->
                    when (kind) {
                        SessionCredentialKind.VNC -> sessionConnect.vncPassword(profile)
                        SessionCredentialKind.RDP -> sessionConnect.rdpPassword(profile)
                    }
                }
            },
            openSession = { hostId, companionMode ->
                if (backStack.lastOrNull() is LuminaSessionRoute) backStack.removeLastOrNull()
                backStack.add(LuminaSessionRoute(hostId, companionMode))
            },
            onPreflightFailed = { failure ->
                // Messages/stacks may carry credentials or endpoints; only record the type.
                LuminaLog.warn("SessionLaunchPreflight", "Session launch preflight failed", failure)
                homeViewModel.cancelSessionLaunch()
                snackbarHostState.showSnackbar(l10nCouldnTOpenThis)
            },
        )
    }
    var launchCredential by remember { mutableStateOf<SessionLaunchCredential?>(null) }
    // A session route stays "over home" until its first frame connects, so connecting,
    // identity checks, and failures are answered in context instead of on an empty screen.
    var establishedSession by remember { mutableStateOf<LuminaSessionRoute?>(null) }

    suspend fun requestSession(hostId: String, companionMode: Boolean = false) {
        launchController.requestSession(launchGate, backStack.lastOrNull(), hostId, companionMode)
    }
    fun cancelLaunch() {
        launchGate.cancel()
        launchCredential = null
        homeViewModel.cancelSessionLaunch()
    }
    fun submitLaunch(pending: PendingSessionLaunch, profile: ConnectionProfile, password: String) {
        if (!launchGate.take(pending)) return
        launchCredential = SessionLaunchCredential(profile, password, pending.hostId)
        if (backStack.lastOrNull() is LuminaSessionRoute) backStack.removeLastOrNull()
        backStack.add(LuminaSessionRoute(pending.hostId, pending.companionMode))
    }

    val deepLinkHostId =
        remember(initialDeepLink, deepLinkRevision) {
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

    /** Per-route bookkeeping for anything leaving the back stack. */
    fun onRoutePopped(route: Any?) {
        if (LuminaNavigationPolicy.returnsFromSession(route)) {
            homeResume.raise()
            val hostId = (route as? LuminaSessionRoute)?.hostId
            if (hostId != null && launchCredential?.hostId == hostId) launchCredential = null
        }
        if (establishedSession == route) establishedSession = null
        if (requestedSessionExit == route) requestedSessionExit = null
    }

    fun popTopRoute() {
        if (backStack.size <= 1) return
        val current = backStack.removeLastOrNull() ?: return
        onRoutePopped(current)
    }

    /** Pops [expected] only while it is still the top route — a served exit cannot eat the route below. */
    fun popCurrentRoute(expected: Any?) {
        if (backStack.lastOrNull() != expected) return
        popTopRoute()
    }

    val navigateBack: () -> Unit = {
        when (val current = backStack.lastOrNull()) {
            is LuminaSessionRoute -> if (requestedSessionExit != current) requestedSessionExit = current
            else -> popCurrentRoute(current)
        }
    }

    LuminaBackHandler(
        enabled = !com.lumina.ui.security.LocalAppPrivacyLocked.current && backStack.size > 1,
        onBack = navigateBack,
    )

    DisposableEffect(homeViewModel) {
        onDispose(homeViewModel::close)
    }

    LaunchedEffect(homeViewModel) {
        homeViewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is HomeSideEffect.NavigateToSession -> {
                    // Pages share this model (Connect in saved computers): the session, and any
                    // password it asks for, are drawn here at the root.
                    native?.popToRoot()
                    requestSession(effect.hostId, effect.companionMode)
                }
                is HomeSideEffect.CopyConfigYaml -> {
                    writeClipboardText(effect.yaml)
                    snackbarScope.launch { snackbarHostState.showSnackbar(l10nConnectivitySettingsCopied) }
                }
                is HomeSideEffect.ShowMessage -> snackbarScope.launch { snackbarHostState.showSnackbar(effect.message.resolve()) }
            }
        }
    }

    // After process death the back stack comes back with its session route, which would
    // open the session without this process's launch gate and credential preflight.
    // Drop such routes and ask for that computer again through the gate.
    LaunchedEffect(Unit) {
        val restored = unadmittedSessionRoutes(backStack)
        if (restored.isEmpty()) return@LaunchedEffect
        backStack.removeAll(restored)
        val last = restored.last()
        requestSession(last.hostId, last.companionMode)
    }

    LaunchedEffect(deepLinkHostId, deepLinkRevision) {
        val hostId = deepLinkHostId ?: return@LaunchedEffect
        if (backStack.none { it is LuminaSessionRoute && it.hostId == hostId }) {
            requestSession(hostId)
        }
    }

    LaunchedEffect(initialDeepLink, deepLinkRevision) {
        val raw = initialDeepLink ?: return@LaunchedEffect
        if (raw.startsWith("lumina://host?", ignoreCase = true) ||
            raw.startsWith("lumina://pair?", ignoreCase = true) ||
            ((raw.startsWith("https://", true) || raw.startsWith("http://", true)) && '#' in raw)
        ) {
            homeViewModel.previewPairing(raw)
        } else if (raw.startsWith("lumina://connect?", ignoreCase = true)) {
            homeViewModel.consumeInvitationDeepLink(raw)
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
        androidx.compose.runtime.CompositionLocalProvider(
            com.lumina.ui.components.LocalSnackbarClearance provides snackbarClearance,
        ) {
            if (pictureInPictureActive && backStack.lastOrNull() !is LuminaSessionRoute) {
                Box(Modifier.fillMaxSize().background(Color.Black))
                return@CompositionLocalProvider
            }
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
                            resumeSignal = homeResume,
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
                        // Restored after process death: never connect before the gate runs again.
                        if (!route.admittedInThisProcess) return@entry
                        val overHome = establishedSession != route && !route.companionMode
                        Box(Modifier.fillMaxSize()) {
                            if (overHome && !pictureInPictureActive) {
                                // The same home, still visible behind the connection dialog. It
                                // never handles a resume: that would reset Home mid-connect.
                                HomeScreen(viewModel = homeViewModel)
                            }
                            SessionScreen(
                                hostId = route.hostId,
                                companionMode = route.companionMode,
                                launchCredential = launchCredential?.takeIf { it.hostId == route.hostId },
                                onLaunchCredentialConsumed = { launchCredential = null },
                                exitRequested = requestedSessionExit == route,
                                onExitRequestHandled = { requestedSessionExit = null },
                                onDisconnect = { popCurrentRoute(route) },
                                overHome = overHome,
                                onConnected = { establishedSession = route },
                            )
                        }
                    }
                },
            )
            val top = backStack.lastOrNull()
            val homeAlreadyShowsDialogs = top == LuminaHomeRoute ||
                (top is LuminaSessionRoute && top != establishedSession && !top.companionMode)
            if (!homeAlreadyShowsDialogs && !pictureInPictureActive) {
                val homeState by homeViewModel.container.stateFlow.collectAsState()
                AddComputerFlow(rememberAddComputerFlowState(), homeViewModel, AddComputerOutcome.Open)
                PendingRelayInvitation(homeState, homeViewModel)
            }
            if (!pictureInPictureActive) {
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
            }
        }
        if (!pictureInPictureActive) {
            com.lumina.ui.components.LuminaSnackbarHost(
                snackbarHostState,
                Modifier.align(Alignment.BottomCenter),
                clearance = snackbarClearance.value,
            )
        }
    }
}
