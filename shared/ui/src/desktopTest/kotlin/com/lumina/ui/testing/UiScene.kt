package com.lumina.ui.testing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.eventlog.RuntimeHealthRecorder
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import java.io.File
import java.nio.file.Files

/**
 * A whole Lumina screen rendered off-screen, with the app's Koin graph faked the way the
 * review shots fake it, for tests that read what a screen shows (semantics) or save a PNG.
 */
@OptIn(ExperimentalComposeUiApi::class)
class UiScene(width: Int, height: Int, vm: HomeViewModel? = null, private val scale: Float = 1f, content: @Composable () -> Unit) :
    AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val config: ConfigRepository = FakeConfigRepository(LuminaConfig())
    private val logger = InteractionLogger(
        JsonlEventLogWriter(Files.createTempFile("ui-scene", ".jsonl").toString()),
        config,
        DefaultPluginEventBus(),
        scope,
    )
    private val koin = koinApplication {
        modules(
            module {
                single<ConfigRepository> { this@UiScene.config }
                single<InteractionLogger> { this@UiScene.logger }
                single { RuntimeHealthRecorder(Files.createTempFile("ui-scene-health", ".json").toString()) }
                if (vm != null) single<HomeViewModel> { vm }
                single { com.lumina.ui.preview.HostPreviewStore() }
                single {
                    com.lumina.ui.platform.ReceivedFilesHistory(
                        scope,
                        { Result.failure(IllegalStateException("none")) },
                        { Result.success(Unit) },
                        { _, _ -> Result.failure(IllegalStateException("none")) },
                    )
                }
            },
        )
    }
    private val scene = ImageComposeScene((width * scale).toInt(), (height * scale).toInt(), Density(scale)) {
        KoinIsolatedContext(koin) {
            LuminaTheme(colorSchemeOverride = omarchyWebsiteTheme("omarchy:tokyo-night")!!.colorScheme()) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) { content() }
            }
        }
    }
    private var clock = 0L

    init {
        settle()
    }

    /** Lets recomposition, layout and animations run to rest. */
    fun settle() {
        repeat(40) {
            Snapshot.sendApplyNotifications()
            clock += 50_000_000L
            scene.render(clock).close()
        }
    }

    fun nodes(): List<SemanticsNode> = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }

    fun tagged(tag: String): SemanticsNode? = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }

    fun click(tag: String) {
        val node = checkNotNull(tagged(tag)) { "Nothing tagged $tag" }
        node.config[SemanticsActions.OnClick].action!!.invoke()
        settle()
    }

    /** Every text and content description on screen. */
    fun texts(): List<String> = nodes().flatMap { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }

    fun savePng(file: File) {
        file.parentFile.mkdirs()
        clock += 1_000_000_000L
        file.writeBytes(scene.render(clock).encodeToData()!!.bytes)
    }

    override fun close() {
        scene.close()
        scope.cancel()
    }

    private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
}
