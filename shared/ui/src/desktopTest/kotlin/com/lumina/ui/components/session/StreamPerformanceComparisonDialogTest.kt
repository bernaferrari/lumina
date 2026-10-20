package com.lumina.ui.components.session

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_restore_previous_mode
import com.lumina.ui.res.msg_the_test_couldn_t_finish_try
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.session.StreamPerformanceMode
import com.lumina.ui.viewmodel.session.StreamPerformancePhase
import com.lumina.ui.viewmodel.session.StreamPerformanceResult
import com.lumina.ui.viewmodel.session.StreamPerformanceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class StreamPerformanceComparisonDialogTest {
    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
    private fun ImageComposeScene.nodes() = semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }
    private fun ImageComposeScene.draw() {
        Snapshot.sendApplyNotifications()
        repeat(4) { render(System.nanoTime()) }
    }
    private fun ImageComposeScene.text() =
        nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
    private fun ImageComposeScene.activate(text: String) {
        nodes().single {
            it.config.getOrNull(SemanticsProperties.Text)?.any { label -> label.text == text } == true &&
                it.config.getOrNull(SemanticsActions.OnClick) != null
        }.config[SemanticsActions.OnClick].action!!.invoke()
        draw()
    }

    @Test fun measuredResultsArePreciselyLabelledAndChosenModeApplies() {
        var applied: String? = null
        val scene = ImageComposeScene(960, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                StreamPerformanceComparisonDialog(
                    StreamPerformanceState(
                        phase = StreamPerformancePhase.Ready,
                        results = listOf(
                            StreamPerformanceResult(StreamPerformanceMode("cpu", verbatim("CPU")), 60.0, 8.0, 7_500_000, 5.0),
                            StreamPerformanceResult(StreamPerformanceMode("gpu", verbatim("GPU")), 60.0, 4.0, 9_000_000, 6.0),
                        ),
                    ),
                    listOf("cpu", "gpu"),
                    onStart = {},
                    onCancel = {},
                    onApply = { applied = it },
                    onDismiss = {},
                )
            }
        }
        try {
            scene.draw()
            val text = scene.text()
            assertTrue(text.contains("Video encoded"))
            assertTrue(!text.contains("excludes audio, network overhead and retransmissions"))
            assertTrue(text.contains("8.00 ms"))
            val rates = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
                .count { it.text == "1.50 MB/s" }
            assertEquals(2, rates, "Different trial durations must normalize equal payload rates to equal displayed data")
            scene.activate("Details")
            assertTrue(scene.text().contains("excludes audio, network overhead and retransmissions"))
            assertTrue(scene.text().contains("not click-to-screen delay"))
            assertTrue(scene.text().contains("CPU: 5.00 s · 7.50 MB encoded"))
            assertTrue(scene.text().contains("GPU: 6.00 s · 9.00 MB encoded"))
            scene.activate("GPU")
            scene.activate("Use selected mode")
            assertEquals("gpu", applied)
        } finally {
            scene.close()
        }
    }

    @Test fun appliedModeCanRunComparisonAgainWhileKeepingPreviousResults() {
        var starts = 0
        var applications = 0
        val scene = ImageComposeScene(960, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                StreamPerformanceComparisonDialog(
                    StreamPerformanceState(
                        phase = StreamPerformancePhase.Applied,
                        appliedMode = "gpu",
                        results = listOf(StreamPerformanceResult(StreamPerformanceMode("gpu", verbatim("GPU")), 60.0, 4.0, 6_500_000, 5.0)),
                    ),
                    listOf("cpu", "gpu"),
                    onStart = { starts++ },
                    onCancel = {},
                    onApply = { applications++ },
                    onDismiss = {},
                )
            }
        }
        try {
            scene.draw()
            val text = scene.nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.joinToString { it.text }
            assertTrue(text.contains("GPU mode applied."))
            assertTrue(text.contains("1.30 MB/s"))
            scene.activate("Run again")
            assertEquals(1, starts)
            assertEquals(0, applications)
        } finally {
            scene.close()
        }
    }

    @Test fun restoreUncertaintyUsesPlainCopyAndTechnicalDetailsAreOptional() {
        val scene = ImageComposeScene(960, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                StreamPerformanceComparisonDialog(
                    StreamPerformanceState(
                        phase = StreamPerformancePhase.Failed,
                        error = uiText(Res.string.msg_the_test_couldn_t_finish_try),
                        errorDetails = listOf(uiText(Res.string.msg_restore_previous_mode, verbatim("Timed out waiting for 5000 ms"))),
                    ),
                    listOf("cpu", "gpu"),
                    onStart = {},
                    onCancel = {},
                    onApply = {},
                    onDismiss = {},
                )
            }
        }
        try {
            scene.draw()
            assertTrue(scene.text().contains("The test couldn’t finish. Try again."))
            assertTrue(!scene.text().contains("5000"))
            assertTrue(!scene.text().contains("Use selected mode"))
            scene.activate("Details")
            assertTrue(scene.text().contains("Timed out waiting for 5000 ms"))
        } finally {
            scene.close()
        }
    }

    @Test fun runningTestShowsCurrentStageAndRealCompletedModeProgress() {
        val scene = ImageComposeScene(960, 720, Density(1f)) {
            LuminaTheme(darkTheme = true) {
                StreamPerformanceComparisonDialog(
                    StreamPerformanceState(
                        phase = StreamPerformancePhase.Running,
                        currentMode = StreamPerformanceMode("gpu", verbatim("GPU")),
                        completed = 1,
                        total = 2,
                    ),
                    listOf("cpu", "gpu"),
                    onStart = {},
                    onCancel = {},
                    onApply = {},
                    onDismiss = {},
                )
            }
        }
        try {
            scene.draw()
            assertTrue(scene.text().contains("Testing GPU · 2 of 2"))
            val progress = scene.nodes().mapNotNull { it.config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) }.single()
            assertEquals(.5f, progress.current)
            assertTrue(!scene.text().contains("Use selected mode"))
        } finally {
            scene.close()
        }
    }
}
