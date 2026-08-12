package com.luminaflex.ui.components.home

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.theme.LuminaExpressiveMotion

private enum class DesktopConnectMode { NEARBY, CODE }

/**
 * Focused first-run workspace for desktop. It deliberately avoids a tutorial
 * stack: one primary connect surface, then compact sharing and protocol actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DesktopEmptyHome(
    relayEnabled: Boolean,
    isDiscovering: Boolean,
    onDiscover: () -> Unit,
    onConnectToAddress: (String) -> Unit,
    onConnectWithCode: (String, String) -> Unit,
    onShareComputer: () -> Unit,
    onAddWindowsPc: () -> Unit,
    onAddVncComputer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var mode by rememberSaveable(relayEnabled) { mutableStateOf(DesktopConnectMode.NEARBY) }
    var address by rememberSaveable { mutableStateOf("") }
    var deviceId by rememberSaveable { mutableStateOf("") }
    // Credentials must not enter the platform saved-state bundle.
    var password by remember { mutableStateOf("") }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val twoPane = maxWidth >= 820.dp
        val contentModifier =
            Modifier
                .fillMaxWidth()
                .widthIn(max = 980.dp)
                .verticalScroll(rememberScrollState())
                .padding(vertical = 12.dp)

        if (twoPane) {
            Row(
                modifier = contentModifier,
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ConnectWorkspace(
                    relayEnabled = relayEnabled,
                    mode = mode,
                    onModeChanged = { mode = it },
                    address = address,
                    onAddressChanged = { address = it },
                    deviceId = deviceId,
                    onDeviceIdChanged = { deviceId = it.filter(Char::isDigit).take(9) },
                    password = password,
                    onPasswordChanged = { password = it.take(32) },
                    isDiscovering = isDiscovering,
                    onDiscover = onDiscover,
                    onConnectToAddress = onConnectToAddress,
                    onConnectWithCode = onConnectWithCode,
                    modifier = Modifier.weight(1.5f),
                )
                SecondaryActions(
                    onShareComputer = onShareComputer,
                    onAddWindowsPc = onAddWindowsPc,
                    onAddVncComputer = onAddVncComputer,
                    modifier = Modifier.weight(0.9f),
                )
            }
        } else {
            Column(
                modifier = contentModifier.widthIn(max = 680.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                ConnectWorkspace(
                    relayEnabled = relayEnabled,
                    mode = mode,
                    onModeChanged = { mode = it },
                    address = address,
                    onAddressChanged = { address = it },
                    deviceId = deviceId,
                    onDeviceIdChanged = { deviceId = it.filter(Char::isDigit).take(9) },
                    password = password,
                    onPasswordChanged = { password = it.take(32) },
                    isDiscovering = isDiscovering,
                    onDiscover = onDiscover,
                    onConnectToAddress = onConnectToAddress,
                    onConnectWithCode = onConnectWithCode,
                )
                SecondaryActions(
                    onShareComputer = onShareComputer,
                    onAddWindowsPc = onAddWindowsPc,
                    onAddVncComputer = onAddVncComputer,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectWorkspace(
    relayEnabled: Boolean,
    mode: DesktopConnectMode,
    onModeChanged: (DesktopConnectMode) -> Unit,
    address: String,
    onAddressChanged: (String) -> Unit,
    deviceId: String,
    onDeviceIdChanged: (String) -> Unit,
    password: String,
    onPasswordChanged: (String) -> Unit,
    isDiscovering: Boolean,
    onDiscover: () -> Unit,
    onConnectToAddress: (String) -> Unit,
    onConnectWithCode: (String, String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 2.dp,
        shadowElevation = 2.dp,
    ) {
        Column(
            modifier = Modifier.padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier.size(56.dp),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(28.dp))
                    }
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = "REMOTE ACCESS",
                        style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.8.sp),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Connect to a computer",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Find it nearby or enter its secure code.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            if (relayEnabled) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    listOf(
                        DesktopConnectMode.NEARBY to "Nearby",
                        DesktopConnectMode.CODE to "Secure code",
                    ).forEachIndexed { index, (value, label) ->
                        SegmentedButton(
                            selected = mode == value,
                            onClick = { onModeChanged(value) },
                            shape = SegmentedButtonDefaults.itemShape(index, 2),
                        ) {
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }

            if (mode == DesktopConnectMode.CODE && relayEnabled) {
                SecureCodeConnectForm(
                    deviceId = deviceId,
                    onDeviceIdChanged = onDeviceIdChanged,
                    password = password,
                    onPasswordChanged = onPasswordChanged,
                    onConnect = onConnectWithCode,
                )
            } else {
                Button(
                    onClick = { if (!isDiscovering) onDiscover() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    if (isDiscovering) {
                        LuminaLoadingIndicator(
                            modifier = Modifier.size(22.dp),
                            size = 22.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                    } else {
                        Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(21.dp))
                    }
                    Spacer(modifier = Modifier.size(9.dp))
                    Text(if (isDiscovering) "Searching nearby…" else "Find nearby devices")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HorizontalDivider(modifier = Modifier.weight(1f))
                    Text(
                        text = "or use an address",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    HorizontalDivider(modifier = Modifier.weight(1f))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = onAddressChanged,
                        modifier = Modifier.weight(1f),
                        label = { Text("Computer address") },
                        placeholder = { Text("Mac.local or 192.168.1.5") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions =
                        KeyboardActions(
                            onGo = {
                                val target = address.trim()
                                if (target.isNotEmpty()) onConnectToAddress(target)
                            },
                        ),
                    )
                    FilledTonalButton(
                        onClick = { onConnectToAddress(address.trim()) },
                        enabled = address.isNotBlank(),
                        modifier = Modifier.height(56.dp),
                    ) {
                        Text("Connect")
                    }
                }
            }
        }
    }
}

@Composable
private fun SecureCodeConnectForm(
    deviceId: String,
    onDeviceIdChanged: (String) -> Unit,
    password: String,
    onPasswordChanged: (String) -> Unit,
    onConnect: (String, String) -> Unit,
) {
    BoxWithConstraints {
        val sideBySide = maxWidth >= 520.dp
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (sideBySide) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    DeviceIdField(
                        value = deviceId,
                        onValueChanged = onDeviceIdChanged,
                        modifier = Modifier.weight(1f),
                    )
                    PasswordField(
                        value = password,
                        onValueChanged = onPasswordChanged,
                        deviceId = deviceId,
                        onConnect = onConnect,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DeviceIdField(
                        value = deviceId,
                        onValueChanged = onDeviceIdChanged,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    PasswordField(
                        value = password,
                        onValueChanged = onPasswordChanged,
                        deviceId = deviceId,
                        onConnect = onConnect,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Button(
                onClick = { onConnect(deviceId, password.trim()) },
                enabled = deviceId.length == 9 && password.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) {
                Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.size(8.dp))
                Text("Connect securely")
            }
        }
    }
}

@Composable
private fun DeviceIdField(value: String, onValueChanged: (String) -> Unit, modifier: Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChanged,
        modifier = modifier,
        label = { Text("9-digit device ID") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
    )
}

@Composable
private fun PasswordField(
    value: String,
    onValueChanged: (String) -> Unit,
    deviceId: String,
    onConnect: (String, String) -> Unit,
    modifier: Modifier,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChanged,
        modifier = modifier,
        label = { Text("Password") },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
        keyboardActions =
        KeyboardActions(
            onGo = {
                if (deviceId.length == 9 && value.isNotBlank()) {
                    onConnect(deviceId, value.trim())
                }
            },
        ),
    )
}

@Composable
private fun SecondaryActions(
    onShareComputer: () -> Unit,
    onAddWindowsPc: () -> Unit,
    onAddVncComputer: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        ExpressiveActionCard(
            eyebrow = "THIS COMPUTER",
            title = "Share this computer",
            body = "Let someone you trust connect.",
            icon = Icons.AutoMirrored.Rounded.ScreenShare,
            onClick = onShareComputer,
            emphasized = true,
            shape = RoundedCornerShape(topStart = 40.dp, topEnd = 40.dp, bottomStart = 8.dp, bottomEnd = 8.dp),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            ProtocolAction(
                label = "Add RDP",
                icon = Icons.Rounded.DesktopWindows,
                onClick = onAddWindowsPc,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 32.dp, bottomEnd = 8.dp),
            )
            ProtocolAction(
                label = "Add VNC",
                icon = Icons.Rounded.Computer,
                onClick = onAddVncComputer,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomStart = 8.dp, bottomEnd = 32.dp),
            )
        }
    }
}

@Composable
private fun ExpressiveActionCard(
    eyebrow: String,
    title: String,
    body: String,
    icon: ImageVector,
    onClick: () -> Unit,
    emphasized: Boolean,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = LuminaExpressiveMotion.fastSpatialSpec(),
        label = "desktopActionPress",
    )
    Surface(
        onClick = onClick,
        interactionSource = interactionSource,
        modifier =
        modifier
            .fillMaxWidth()
            .heightIn(min = 156.dp)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            },
        shape = shape,
        color =
        if (emphasized) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainer
        },
        contentColor =
        if (emphasized) {
            MaterialTheme.colorScheme.onSecondaryContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    ) {
        Column(
            modifier = Modifier.padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    modifier = Modifier.size(44.dp),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.62f),
                    contentColor = MaterialTheme.colorScheme.primary,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
                    }
                }
                Icon(
                    Icons.AutoMirrored.Rounded.ArrowForward,
                    contentDescription = null,
                    modifier = Modifier.size(22.dp),
                )
            }
            Text(
                text = eyebrow,
                style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.7.sp),
                color = MaterialTheme.colorScheme.primary,
            )
            Text(text = title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(text = body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ProtocolAction(label: String, icon: ImageVector, onClick: () -> Unit, shape: Shape, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        modifier = modifier.heightIn(min = 72.dp),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(21.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
