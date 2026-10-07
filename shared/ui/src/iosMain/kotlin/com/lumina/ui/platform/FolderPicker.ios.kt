package com.lumina.ui.platform

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberFolderPickerLauncher(onFolderPicked: (String?) -> Unit): () -> Unit = { onFolderPicked(null) }
