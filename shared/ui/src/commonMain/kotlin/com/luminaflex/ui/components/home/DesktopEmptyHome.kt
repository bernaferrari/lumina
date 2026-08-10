package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaLoadingIndicator

private enum class DesktopConnectMode { CODE, NEARBY }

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
    var mode by rememberSaveable(relayEnabled) {
        mutableStateOf(if (relayEnabled) DesktopConnectMode.CODE else DesktopConnectMode.NEARBY)
    }
    var address by rememberSaveable { mutableStateOf("") }
    var deviceId by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }

    Row(
        modifier = modifier.fillMaxWidth().widthIn(max = 1120.dp),
        horizontalArrangement = Arrangement.spacedBy(20.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Surface(
            modifier = Modifier.weight(1.42f).fillMaxHeight(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier.padding(36.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "REMOTE DESKTOP",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Connect to a computer",
                        style = MaterialTheme.typography.displaySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Use a secure code or connect directly on your private network.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (relayEnabled) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        listOf(
                            DesktopConnectMode.CODE to "Secure code",
                            DesktopConnectMode.NEARBY to "Nearby address",
                        ).forEachIndexed { index, (value, label) ->
                            SegmentedButton(
                                selected = mode == value,
                                onClick = { mode = value },
                                shape = SegmentedButtonDefaults.itemShape(index, 2),
                            ) {
                                Text(label)
                            }
                        }
                    }
                }

                if (mode == DesktopConnectMode.CODE && relayEnabled) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = deviceId,
                            onValueChange = { deviceId = it.filter(Char::isDigit).take(9) },
                            modifier = Modifier.weight(1f),
                            label = { Text("9-digit device ID") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it.take(32) },
                            modifier = Modifier.weight(1f),
                            label = { Text("Password") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Go),
                            keyboardActions =
                            KeyboardActions(
                                onGo = {
                                    if (deviceId.length == 9 && password.isNotBlank()) {
                                        onConnectWithCode(deviceId, password.trim())
                                    }
                                },
                            ),
                        )
                    }
                    Button(
                        onClick = { onConnectWithCode(deviceId, password.trim()) },
                        enabled = deviceId.length == 9 && password.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        Text("Connect securely")
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = address,
                            onValueChange = { address = it },
                            modifier = Modifier.weight(1f),
                            label = { Text("Computer address") },
                            placeholder = { Text("my-mac.local or 192.168.1.5") },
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
                        Button(
                            onClick = { onConnectToAddress(address.trim()) },
                            enabled = address.isNotBlank(),
                            modifier = Modifier.height(52.dp),
                        ) {
                            Text("Connect")
                        }
                    }
                    Button(
                        onClick = onDiscover,
                        modifier = Modifier.fillMaxWidth().height(52.dp),
                    ) {
                        if (isDiscovering) {
                            LuminaLoadingIndicator(
                                size = 22.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Icon(Icons.Rounded.Radar, contentDescription = null, modifier = Modifier.size(22.dp))
                        }
                        Spacer(modifier = Modifier.size(10.dp))
                        Text(if (isDiscovering) "Searching your network…" else "Find nearby computers")
                    }
                }
            }
        }

        Column(
            modifier = Modifier.weight(0.78f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            DesktopActionCard(
                eyebrow = "THIS COMPUTER",
                title = "Share this Mac",
                body = "Allow a trusted person to connect securely.",
                icon = Icons.Rounded.Cast,
                actionLabel = "Set up sharing",
                onClick = onShareComputer,
                modifier = Modifier.height(200.dp),
                emphasized = true,
                actionIcon = Icons.Rounded.Cast,
            )
            DesktopActionCard(
                eyebrow = "SAVED CONNECTIONS",
                title = "RDP and VNC",
                body = "Save a computer for quick access.",
                icon = Icons.Rounded.DesktopWindows,
                actionLabel = "Add RDP",
                secondaryActionLabel = "Add VNC",
                onClick = onAddWindowsPc,
                onSecondaryClick = onAddVncComputer,
                modifier = Modifier.height(220.dp),
                actionIcon = Icons.Rounded.DesktopWindows,
            )
        }
    }
}

@Composable
private fun DesktopActionCard(
    eyebrow: String,
    title: String,
    body: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    actionLabel: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
    secondaryActionLabel: String? = null,
    onSecondaryClick: (() -> Unit)? = null,
    actionIcon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.Computer,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color =
        if (emphasized) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(9.dp),
                    )
                }
                Text(
                    text = eyebrow,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.weight(1f))
            if (secondaryActionLabel != null && onSecondaryClick != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(onClick = onClick, modifier = Modifier.weight(1f).height(44.dp)) {
                        Text(actionLabel, maxLines = 1, softWrap = false)
                    }
                    FilledTonalButton(onClick = onSecondaryClick, modifier = Modifier.weight(1f).height(44.dp)) {
                        Text(secondaryActionLabel, maxLines = 1, softWrap = false)
                    }
                }
            } else {
                FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth().height(44.dp)) {
                    Icon(actionIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(actionLabel)
                }
            }
        }
    }
}
