package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * SOCKS5 tunnel-management bottom sheet. Extracted from
 * [com.luminaflex.ui.screens.SessionScreen].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionTunnelSheet(
    visible: Boolean,
    tunnels: List<String>,
    onOpen: (Int) -> Unit,
    onClose: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
    var port by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            Text(stringResource(Res.string.session_tunnels), style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(Res.string.session_tunnels_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = port,
                    onValueChange = { s -> port = s.filter { it.isDigit() }.take(5) },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(stringResource(Res.string.session_local_port)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { port.toIntOrNull()?.let(onOpen) },
                    enabled = port.toIntOrNull()?.let { it in 1..65535 } == true,
                ) { Text(stringResource(Res.string.open)) }
            }
            Spacer(Modifier.height(12.dp))
            if (tunnels.isEmpty()) {
                Text(stringResource(Res.string.session_no_tunnels), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                tunnels.forEach { id ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(id, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onClose(id) }) { Text(stringResource(Res.string.close)) }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}
