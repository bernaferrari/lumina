package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/** Only a local directory chooser can supply the held source root. Null means dismissed. */
@Composable
internal expect fun rememberFolderPickerLauncher(onFolderPicked: (String?) -> Unit): () -> Unit
