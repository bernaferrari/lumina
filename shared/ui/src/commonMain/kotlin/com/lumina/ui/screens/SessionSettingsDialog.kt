package com.lumina.ui.screens

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.LuminaDialogFrame
import com.lumina.ui.viewmodel.HomeViewModel
import org.koin.compose.koinInject

/** The same settings pages remain accessible without leaving the remote picture. */
@Composable
internal fun SessionSettingsDialog(
    onDismiss: () -> Unit,
    onComparePerformance: () -> Unit,
    performanceUnavailableReason: String?,
    viewModel: HomeViewModel = koinInject(),
) {
    androidx.compose.runtime.DisposableEffect(viewModel) { onDispose(viewModel::close) }
    var section by rememberSaveable { mutableStateOf(SettingsPage.Streaming.route) }
    val page = SettingsPage.fromRoute(section)
    LuminaDialogFrame(
        title = { Text(page.localizedTitle()) },
        onDismiss = onDismiss,
        onBack = if (page == SettingsPage.Overview) {
            null
        } else {
            { section = SettingsPage.Overview.route }
        },
        maxPanelWidth = 680.dp,
        fixedHeight = 640.dp,
        scrollContent = false,
    ) {
        SettingsBody(
            page = page,
            viewModel = viewModel,
            onPageChanged = { section = it.route },
            onComparePerformance = onComparePerformance,
            performanceUnavailableReason = performanceUnavailableReason,
        )
    }
}
