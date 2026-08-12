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
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import com.luminaflex.connectivity.vnc.parseVncDeepLinkHost
import com.luminaflex.ui.platform.LuminaBackHandler
import com.luminaflex.ui.platform.luminaPlatformBackShortcuts
import com.luminaflex.ui.screens.AddressBookScreen
import com.luminaflex.ui.screens.HomeScreen
import com.luminaflex.ui.screens.SessionScreen
import com.luminaflex.ui.screens.SettingsScreen
import com.luminaflex.ui.viewmodel.HomeViewModel
import org.koin.compose.koinInject

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaNavHost(initialDeepLinkHost: String? = null, homeViewModel: HomeViewModel = koinInject()) {
    var homeResumeToken by remember { mutableIntStateOf(0) }
    val backStack = rememberNavBackStack(luminaNavSavedStateConfig, LuminaHomeRoute)
    val deepLinkHostId = remember(initialDeepLinkHost) { initialDeepLinkHost?.let(::parseVncDeepLinkHost) }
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

    val navigateBack: () -> Unit = {
        if (backStack.size > 1) {
            backStack.removeLastOrNull()
            homeResumeToken++
        }
    }

    LuminaBackHandler(enabled = backStack.size > 1, onBack = navigateBack)

    DisposableEffect(homeViewModel) {
        onDispose(homeViewModel::close)
    }

    LaunchedEffect(deepLinkHostId) {
        val hostId = deepLinkHostId ?: return@LaunchedEffect
        if (backStack.none { it is LuminaSessionRoute && it.hostId == hostId }) {
            backStack.add(LuminaSessionRoute(hostId))
        }
    }

    Box(
        modifier =
        Modifier
            .fillMaxSize()
            .luminaPlatformBackShortcuts(enabled = backStack.size > 1, onBack = navigateBack),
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
                        onHostSelected = { hostId ->
                            backStack.add(LuminaSessionRoute(hostId))
                        },
                        onOpenAddressBook = { backStack.add(LuminaAddressBookRoute) },
                        onOpenSettings = { backStack.add(LuminaSettingsRoute) },
                        homeResumeToken = homeResumeToken,
                        viewModel = homeViewModel,
                    )
                }
                entry<LuminaAddressBookRoute>(metadata = detailTransitionMetadata) {
                    AddressBookScreen(
                        onBack = navigateBack,
                        onHostSelected = { hostId ->
                            backStack.add(LuminaSessionRoute(hostId))
                        },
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
                        onDisconnect = navigateBack,
                    )
                }
            },
        )
    }
}
