package com.luminaflex.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
fun LuminaManualConnectCard(onConnect: (String) -> Unit, modifier: Modifier = Modifier) {
    var address by rememberSaveable { mutableStateOf("") }
    fun connect() {
        address.trim().takeIf { it.isNotEmpty() }?.let(onConnect)
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = address, onValueChange = { address = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("IP address or hostname") },
            placeholder = { Text("192.168.1.5") },
            shape = RectangleShape,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { connect() }),
        )
        Button(
            onClick = ::connect,
            enabled = address.isNotBlank(),
            shape = RectangleShape,
            modifier = Modifier.align(Alignment.End).heightIn(min = 48.dp),
        ) { Text("Connect") }
    }
}
