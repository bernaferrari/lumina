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
import com.luminaflex.ui.platform.LuminaBackHandler
import com.luminaflex.ui.platform.luminaPlatformBackShortcuts
import com.luminaflex.ui.platform.writeClipboardText
import com.luminaflex.ui.screens.AddressBookScreen
import com.luminaflex.ui.screens.HomeScreen
import com.luminaflex.ui.screens.SessionScreen
import com.luminaflex.ui.screens.SettingsScreen
import com.luminaflex.ui.viewmodel.HomeSideEffect
import com.luminaflex.ui.viewmodel.HomeViewModel
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaNavHost(initialDeepLink: String? = null, deepLinkRevision: Int = 0, homeViewModel: HomeViewModel = koinInject()) {
    var homeResumeToken by remember { mutableIntStateOf(0) }
    var requestedSessionExit by remember { mutableStateOf<LuminaSessionRoute?>(null) }
    val backStack = rememberNavBackStack(luminaNavSavedStateConfig, LuminaHomeRoute)
    val snackbarHostState = remember { SnackbarHostState() }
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

    val popCurrentRoute: () -> Unit = {
        if (backStack.size > 1) {
            val current = backStack.lastOrNull()
            backStack.removeLastOrNull()
            if (LuminaNavigationPolicy.returnsFromSession(current)) homeResumeToken++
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
                    val current = backStack.lastOrNull()
                    if (LuminaNavigationPolicy.shouldOpenSession(current, effect.hostId)) {
                        backStack.add(LuminaSessionRoute(effect.hostId, effect.companionMode))
                    }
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
            backStack.add(LuminaSessionRoute(hostId))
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
                        onOpenAddressBook = { backStack.add(LuminaAddressBookRoute) },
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
                entry<LuminaSessionRoute> { route ->
                    SessionScreen(
                        hostId = route.hostId,
                        companionMode = route.companionMode,
                        exitRequested = requestedSessionExit == route,
                        onExitRequestHandled = { requestedSessionExit = null },
                        onDisconnect = popCurrentRoute,
                    )
                }
            },
        )
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp),
        )
    }
}
