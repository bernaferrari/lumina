package com.luminaflex.ui.components.home

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun HomeFloatingActions(onAddComputer: () -> Unit, modifier: Modifier = Modifier) {
    ExtendedFloatingActionButton(
        onClick = onAddComputer,
        icon = { Icon(Icons.Rounded.Add, null) },
        text = { Text(stringResource(Res.string.ux_add_computer)) },
        shape = MaterialTheme.shapes.small,
        modifier = modifier,
    )
}
