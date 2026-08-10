@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.platform.rememberLuminaSafePadding
import com.luminaflex.ui.theme.LocalLuminaExpressiveTokens

/** Which setup path the user picked on the second onboarding step. */
private enum class OnboardingChoice { CONNECT, SHARE }

private const val STEP_COUNT = 3

/**
 * A 3-step first-run wizard, shown over the Home screen when the app has never
 * completed onboarding and has no saved hosts.
 *
 *  1. **Welcome** — what LuminaFlex does.
 *  2. **Setup** — pick "Connect to a computer" or "Share this computer".
 *  3. **Ready** — next steps tailored to the chosen path.
 *
 * Steps crossfade + slide with [AnimatedContent], each carries a Skip action, and
 * finishing (or skipping) calls [onDismiss] so the host can persist
 * `onboardingCompleted = true`. The two setup cards route into [onConnectToComputer]
 * / [onShareComputer] so a host can deep-link the user into the relevant flow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingWizard(
    onDismiss: () -> Unit,
    onConnectToComputer: () -> Unit = {},
    onShareComputer: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var step by remember { mutableIntStateOf(0) }
    var choice by remember { mutableStateOf<OnboardingChoice?>(null) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val safePadding = rememberLuminaSafePadding()

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val compactHeight = maxHeight < 600.dp
            Scaffold(
                modifier =
                Modifier
                    .fillMaxSize()
                    .padding(safePadding)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    if (compactHeight) {
                        TopAppBar(
                            title = { Text(stepTitle(step)) },
                            actions = { TextButton(onClick = onDismiss) { Text("Skip") } },
                            scrollBehavior = scrollBehavior,
                            colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.background,
                                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        )
                    } else {
                        LargeTopAppBar(
                            title = { Text(stepTitle(step)) },
                            actions = { TextButton(onClick = onDismiss) { Text("Skip") } },
                            scrollBehavior = scrollBehavior,
                            colors =
                            TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.background,
                                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                        )
                    }
                },
            ) { padding ->
                Column(
                    modifier =
                    Modifier
                        .fillMaxSize()
                        .padding(padding)
                        .padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    StepProgress(current = step, count = STEP_COUNT)
                    Box(
                        modifier =
                        Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .verticalScroll(rememberScrollState()),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        AnimatedContent(
                            targetState = step,
                            modifier = Modifier.fillMaxWidth(),
                            transitionSpec = { stepTransition(initialState, targetState) },
                            label = "onboarding-step",
                        ) { current ->
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                when (current) {
                                    0 -> WelcomeStep(compact = compactHeight)
                                    1 ->
                                        SetupStep(
                                            selected = choice,
                                            compact = compactHeight,
                                            onSelect = { picked ->
                                                choice = picked
                                                step = 2
                                            },
                                        )
                                    else -> ReadyStep(choice = choice, compact = compactHeight)
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    WizardFooter(
                        step = step,
                        choice = choice,
                        onBack = { if (step > 0) step-- },
                        onNext = {
                            when (step) {
                                0 -> step = 1
                                1 -> {
                                    if (choice == null) choice = OnboardingChoice.CONNECT
                                    step = 2
                                }
                                else -> {
                                    val picked = choice
                                    onDismiss()
                                    when (picked) {
                                        OnboardingChoice.CONNECT -> onConnectToComputer()
                                        OnboardingChoice.SHARE -> onShareComputer()
                                        null -> {}
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun AnimatedContentTransitionScope<Int>.stepTransition(initial: Int, target: Int): ContentTransform {
    val forward = target >= initial
    val direction = AnimatedContentTransitionScope.SlideDirection
    val spec = tween<IntOffset>(durationMillis = 320)
    val enter =
        if (forward) {
            slideIntoContainer(direction.Start, animationSpec = spec) + fadeIn(tween(220))
        } else {
            slideIntoContainer(direction.End, animationSpec = spec) + fadeIn(tween(220))
        }
    val exit =
        if (forward) {
            slideOutOfContainer(direction.Start, animationSpec = spec) + fadeOut(tween(220))
        } else {
            slideOutOfContainer(direction.End, animationSpec = spec) + fadeOut(tween(220))
        }
    return (enter togetherWith exit).apply { targetContentZIndex = target.toFloat() }
}

private fun stepTitle(step: Int): String = when (step) {
    0 -> "Welcome to LuminaFlex"
    1 -> "Get Started"
    else -> "You're Ready"
}

@Composable
private fun StepProgress(current: Int, count: Int) {
    Row(
        modifier =
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { index ->
            val active = index <= current
            Box(
                modifier =
                Modifier
                    .padding(horizontal = 4.dp)
                    .size(if (index == current) 10.dp else 8.dp)
                    .background(
                        color =
                        if (active) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        shape = CircleShape,
                    ),
            )
        }
    }
}

@Composable
private fun WelcomeStep(compact: Boolean) {
    if (compact) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(24.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            GradientHero()
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Control any computer from anywhere",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text =
                    "Stream the screen, type, click, and transfer files " +
                        "as if you were sitting in front of it.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        GradientHero()
        Spacer(modifier = Modifier.height(20.dp))
        Text(
            text = "Control any computer from anywhere",
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(16.dp))
        Text(
            text =
            "LuminaFlex lets you control any computer from anywhere — stream the screen, " +
                "type, click, and transfer files as if you were sitting in front of it.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Welcome hero mark: a circular badge filled with the Lumina expressive
 * aurora gradient (drawn from [LocalLuminaExpressiveTokens]) so the wizard
 * matches the rest of the app's design system rather than a flat color.
 */
@Composable
private fun GradientHero() {
    val tokens = LocalLuminaExpressiveTokens.current
    Surface(
        shape = CircleShape,
        modifier = Modifier.size(96.dp),
    ) {
        Box(
            modifier =
            Modifier
                .background(
                    brush =
                    Brush.linearGradient(
                        colors =
                        listOf(
                            tokens.gradientPrimary,
                            tokens.gradientSecondary,
                            tokens.gradientTertiary,
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.Cast,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(48.dp),
            )
        }
    }
}

@Composable
private fun SetupStep(selected: OnboardingChoice?, compact: Boolean, onSelect: (OnboardingChoice) -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "What would you like to do?",
            style = MaterialTheme.typography.headlineSmall,
            textAlign = TextAlign.Center,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "You can change this anytime — both options are always available.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(if (compact) 12.dp else 20.dp))
        if (compact) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SetupCard(
                    icon = Icons.Rounded.Computer,
                    title = "Connect to a computer",
                    description = "Enter an address or pick a nearby device to control it remotely.",
                    selected = selected == OnboardingChoice.CONNECT,
                    onClick = { onSelect(OnboardingChoice.CONNECT) },
                    modifier = Modifier.weight(1f),
                )
                SetupCard(
                    icon = Icons.Rounded.DesktopWindows,
                    title = "Share this computer",
                    description = "Let others view and control this machine from another device.",
                    selected = selected == OnboardingChoice.SHARE,
                    onClick = { onSelect(OnboardingChoice.SHARE) },
                    modifier = Modifier.weight(1f),
                )
            }
        } else {
            SetupCard(
                icon = Icons.Rounded.Computer,
                title = "Connect to a computer",
                description = "Enter an address or pick a nearby device to control it remotely.",
                selected = selected == OnboardingChoice.CONNECT,
                onClick = { onSelect(OnboardingChoice.CONNECT) },
            )
            Spacer(modifier = Modifier.height(12.dp))
            SetupCard(
                icon = Icons.Rounded.DesktopWindows,
                title = "Share this computer",
                description = "Let others view and control this machine from another device.",
                selected = selected == OnboardingChoice.SHARE,
                onClick = { onSelect(OnboardingChoice.SHARE) },
            )
        }
    }
}

@Composable
private fun SetupCard(
    icon: ImageVector,
    title: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    Card(
        onClick = onClick,
        modifier = modifier,
        colors =
        CardDefaults.cardColors(
            containerColor =
            if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        ),
        border =
        BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color =
            if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
    ) {
        Row(
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Icon(
                    imageVector = Icons.Rounded.Check,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

@Composable
private fun ReadyStep(choice: OnboardingChoice?, compact: Boolean) {
    val connect = choice != OnboardingChoice.SHARE
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (compact) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ReadyCheckmark(size = 48)
                Text(
                    text = if (connect) "Ready to connect" else "Ready to share",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(modifier = Modifier.height(8.dp))
        } else {
            ReadyCheckmark(size = 64)
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = if (connect) "Ready to connect" else "Ready to share",
                style = MaterialTheme.typography.headlineSmall,
                textAlign = TextAlign.Center,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(12.dp))
        }
        if (compact) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (connect) {
                    NextStepRow(
                        icon = Icons.Rounded.Computer,
                        title = "Connect with a 9-digit code",
                        description = "Enter the ID and password from the host, or paste a share link.",
                        modifier = Modifier.weight(1f),
                    )
                    NextStepRow(
                        icon = Icons.Rounded.Cast,
                        title = "Or share this computer",
                        description = "Start hosting so someone else gets a 9-digit ID.",
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    NextStepRow(
                        icon = Icons.Rounded.DesktopWindows,
                        title = "Share this computer",
                        description = "Allow screen capture, then share the 9-digit ID and password.",
                        modifier = Modifier.weight(1f),
                    )
                    NextStepRow(
                        icon = Icons.Rounded.Computer,
                        title = "Viewers connect in one step",
                        description = "They enter the code or open your share link — no scripts.",
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else if (connect) {
            NextStepRow(
                icon = Icons.Rounded.Computer,
                title = "Connect with a 9-digit code",
                description = "On Home, open “Connect with a code”, enter the ID and password from the host, or paste a share link.",
            )
            Spacer(modifier = Modifier.height(12.dp))
            NextStepRow(
                icon = Icons.Rounded.Cast,
                title = "Or share this computer",
                description = "Start hosting so someone else gets a 9-digit ID — no terminal required.",
            )
        } else {
            NextStepRow(
                icon = Icons.Rounded.DesktopWindows,
                title = "Share this computer",
                description =
                "From Home, tap Share this computer → allow screen capture → " +
                    "copy the 9-digit ID and password for your viewer.",
            )
            Spacer(modifier = Modifier.height(12.dp))
            NextStepRow(
                icon = Icons.Rounded.Computer,
                title = "Viewers connect in one step",
                description = "They open LuminaFlex, enter the code (or open your #code= share link) — no scripts.",
            )
        }
    }
}

@Composable
private fun ReadyCheckmark(size: Int) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.size(size.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size((size * 0.56f).dp),
            )
        }
    }
}

@Composable
private fun NextStepRow(icon: ImageVector, title: String, description: String, modifier: Modifier = Modifier.fillMaxWidth()) {
    Card(
        modifier = modifier,
        colors =
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
    ) {
        Row(
            modifier =
            Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun WizardFooter(step: Int, choice: OnboardingChoice?, onBack: () -> Unit, onNext: () -> Unit) {
    Row(
        modifier =
        Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (step > 0) {
            FilledTonalButton(
                onClick = onBack,
                modifier = Modifier.weight(1f),
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = null,
                )
                Spacer(modifier = Modifier.size(8.dp))
                Text("Back")
            }
        }
        Button(
            onClick = onNext,
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text =
                when {
                    step == 0 -> "Next"
                    step == 1 && choice == null -> "Continue"
                    step >= STEP_COUNT - 1 -> "Get started"
                    else -> "Next"
                },
            )
        }
    }
}
