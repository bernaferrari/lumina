@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.screens

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.DevicesOther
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaAmbientBackground
import com.luminaflex.ui.components.LuminaBrandMark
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
fun OnboardingWizard(onDismiss: () -> Unit, onConnectToComputer: () -> Unit, onShareComputer: () -> Unit, modifier: Modifier = Modifier) {
    if (!com.luminaflex.ui.platform.prefersSettingsDialog) {
        com.luminaflex.ui.components.home.MobileWelcome(
            onConnect = {
                onDismiss()
                onConnectToComputer()
            },
            onShare = {
                onDismiss()
                onShareComputer()
            },
            onDismiss = onDismiss,
        )
        return
    }
    var step by remember { mutableIntStateOf(0) }
    var choice by remember { mutableStateOf<OnboardingChoice?>(null) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val safePadding = rememberLuminaSafePadding()

    LuminaAmbientBackground(modifier = modifier.fillMaxSize()) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val desktopLayout = maxWidth >= 900.dp && maxHeight >= 640.dp
            val compactHeight = maxHeight < 600.dp
            if (desktopLayout) {
                DesktopOnboardingWizard(
                    step = step,
                    choice = choice,
                    onChoice = { picked ->
                        choice = picked
                        step = 2
                    },
                    onSkip = onDismiss,
                    onBack = { if (step > 0) step-- },
                    onNext = {
                        when (step) {
                            0 -> step = 1
                            1 -> if (choice != null) step = 2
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
                return@BoxWithConstraints
            }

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
                                1 -> if (choice != null) step = 2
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

@Composable
private fun DesktopOnboardingWizard(
    step: Int,
    choice: OnboardingChoice?,
    onChoice: (OnboardingChoice) -> Unit,
    onSkip: () -> Unit,
    onBack: () -> Unit,
    onNext: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxSize().padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier =
            Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .widthIn(max = 1120.dp)
                .heightIn(max = 700.dp),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 3.dp,
            shadowElevation = 10.dp,
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                DesktopOnboardingHero(
                    step = step,
                    modifier = Modifier.weight(0.42f).fillMaxHeight(),
                )
                Column(
                    modifier =
                    Modifier
                        .weight(0.58f)
                        .fillMaxHeight()
                        .padding(horizontal = 32.dp, vertical = 24.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        DesktopStepProgress(current = step, count = STEP_COUNT)
                        TextButton(onClick = onSkip) { Text("Skip setup") }
                    }
                    AnimatedContent(
                        targetState = step,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        transitionSpec = { stepTransition(initialState, targetState) },
                        label = "desktop-onboarding-step",
                    ) { current ->
                        Box(
                            modifier =
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState()),
                            contentAlignment = Alignment.Center,
                        ) {
                            when (current) {
                                0 -> DesktopWelcomeStep()
                                1 -> SetupStep(selected = choice, compact = false, onSelect = onChoice)
                                else -> ReadyStep(choice = choice, compact = false)
                            }
                        }
                    }
                    DesktopWizardFooter(
                        step = step,
                        choice = choice,
                        onBack = onBack,
                        onNext = onNext,
                    )
                }
            }
        }
    }
}

@Composable
private fun DesktopOnboardingHero(step: Int, modifier: Modifier = Modifier) {
    val tokens = LocalLuminaExpressiveTokens.current
    val title =
        when (step) {
            0 -> "Your computers, wherever you are."
            1 -> "One app. Both sides of the connection."
            else -> "Ready when you are."
        }
    val body =
        when (step) {
            0 -> "A fast, private remote desktop built to feel local—even when you're not."
            1 -> "Connect to another computer or securely share this one. You can switch roles anytime."
            else -> "Your preferred path is set. LuminaFlex will keep the other option one click away."
        }
    Box(
        modifier =
        modifier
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
                shape = RoundedCornerShape(topStart = 48.dp, topEnd = 24.dp, bottomEnd = 48.dp, bottomStart = 24.dp),
            ),
    ) {
        Box(
            modifier =
            Modifier
                .fillMaxSize()
                .background(
                    brush =
                    Brush.verticalGradient(
                        listOf(Color.Transparent, Color.Black.copy(alpha = 0.28f)),
                    ),
                    shape = RoundedCornerShape(topStart = 48.dp, topEnd = 24.dp, bottomEnd = 48.dp, bottomStart = 24.dp),
                ),
        )
        Column(
            modifier = Modifier.fillMaxSize().padding(40.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = Color.White.copy(alpha = 0.2f),
                    modifier = Modifier.size(72.dp),
                ) {
                    LuminaBrandMark(
                        color = Color.White,
                        modifier = Modifier.padding(17.dp),
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "LUMINAFLEX",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color.White.copy(alpha = 0.82f),
                    )
                    Text(
                        text = title,
                        style = MaterialTheme.typography.displaySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                    )
                    Text(
                        text = body,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color.White.copy(alpha = 0.88f),
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.18f),
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.padding(8.dp),
                    )
                }
                Text(
                    text = "End-to-end encrypted by default",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color.White,
                )
            }
        }
    }
}

@Composable
private fun DesktopWelcomeStep() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Remote access without the friction",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Open a computer from across the room or across the world, with controls that stay out of your way.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DesktopBenefit(
            icon = Icons.Rounded.Computer,
            title = "Fast by design",
            body = "Low-latency streaming, responsive input, and hardware codecs when available.",
        )
        DesktopBenefit(
            icon = Icons.Rounded.DevicesOther,
            title = "Connect your way",
            body = "Use a nearby device, a private network, or a secure 9-digit code.",
        )
        DesktopBenefit(
            icon = Icons.Rounded.Check,
            title = "Private by default",
            body = "Sessions are encrypted end to end; relays cannot read your screen or input.",
        )
    }
}

@Composable
private fun DesktopBenefit(icon: ImageVector, title: String, body: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.size(52.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(13.dp),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun DesktopStepProgress(current: Int, count: Int) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        repeat(count) { index ->
            Box(
                modifier =
                Modifier
                    .width(if (index == current) 44.dp else 24.dp)
                    .height(6.dp)
                    .background(
                        color =
                        if (index <= current) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        shape = CircleShape,
                    ),
            )
        }
        Text(
            text = "${current + 1} of $count",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

@Composable
private fun DesktopWizardFooter(step: Int, choice: OnboardingChoice?, onBack: () -> Unit, onNext: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (step > 0) {
            TextButton(onClick = onBack, modifier = Modifier.padding(end = 8.dp)) {
                Icon(imageVector = Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null)
                Spacer(modifier = Modifier.size(8.dp))
                Text("Back")
            }
        }
        Button(
            onClick = onNext,
            enabled = step != 1 || choice != null,
            modifier = Modifier.widthIn(min = 156.dp).height(52.dp),
        ) {
            Text(
                text =
                when {
                    step == 0 -> "Continue"
                    step == 1 && choice == null -> "Choose a path"
                    step >= STEP_COUNT - 1 -> "Open LuminaFlex"
                    else -> "Continue"
                },
            )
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
            LuminaBrandMark(
                color = Color.White,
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
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                SetupCard(
                    icon = Icons.Rounded.Computer,
                    title = "Connect to a computer",
                    description = "Enter an address or pick a nearby device to control it remotely.",
                    selected = selected == OnboardingChoice.CONNECT,
                    onClick = { onSelect(OnboardingChoice.CONNECT) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp, topEnd = 6.dp, bottomEnd = 6.dp),
                )
                SetupCard(
                    icon = Icons.Rounded.DesktopWindows,
                    title = "Share this computer",
                    description = "Let others view and control this machine from another device.",
                    selected = selected == OnboardingChoice.SHARE,
                    onClick = { onSelect(OnboardingChoice.SHARE) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 24.dp, bottomEnd = 24.dp),
                )
            }
        } else {
            SetupCard(
                icon = Icons.Rounded.Computer,
                title = "Connect to a computer",
                description = "Enter an address or pick a nearby device to control it remotely.",
                selected = selected == OnboardingChoice.CONNECT,
                onClick = { onSelect(OnboardingChoice.CONNECT) },
                shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp, bottomStart = 6.dp, bottomEnd = 6.dp),
            )
            Spacer(modifier = Modifier.height(2.dp))
            SetupCard(
                icon = Icons.Rounded.DesktopWindows,
                title = "Share this computer",
                description = "Let others view and control this machine from another device.",
                selected = selected == OnboardingChoice.SHARE,
                onClick = { onSelect(OnboardingChoice.SHARE) },
                shape = RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp, bottomStart = 24.dp, bottomEnd = 24.dp),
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
    shape: Shape = MaterialTheme.shapes.large,
) {
    Card(
        onClick = onClick,
        modifier = modifier,
        shape = shape,
        colors =
        CardDefaults.cardColors(
            containerColor =
            if (selected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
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
                color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primaryContainer,
                contentColor = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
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
                        icon = Icons.AutoMirrored.Rounded.ScreenShare,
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
                icon = Icons.AutoMirrored.Rounded.ScreenShare,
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
    Row(
        modifier =
        modifier
            .padding(horizontal = 8.dp, vertical = 12.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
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
            enabled = step != 1 || choice != null,
            modifier = Modifier.weight(1f),
        ) {
            Text(
                text =
                when {
                    step == 0 -> "Next"
                    step == 1 && choice == null -> "Choose a path"
                    step >= STEP_COUNT - 1 -> "Get started"
                    else -> "Next"
                },
            )
        }
    }
}
