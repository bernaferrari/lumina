package com.lumina.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import com.lumina.domain.coroutines.suspendRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private val isLinux = System.getProperty("os.name").orEmpty().lowercase().startsWith("linux")

/** The same locations the host agent reads (companion.rs `read_theme`), newest layout first. */
private fun omarchyColorFiles(): List<File> {
    val home = System.getProperty("user.home")
    val state = System.getenv("XDG_STATE_HOME") ?: "$home/.local/state"
    val config = System.getenv("XDG_CONFIG_HOME") ?: "$home/.config"
    return listOf(File(state, "omarchy/current/theme/colors.toml"), File(config, "omarchy/current/theme/colors.toml"))
}

private data class ThemeFileStamp(val path: String, val modified: Long)

private fun readLocalTheme(file: File): OmarchyWebsiteTheme? {
    val name = File(file.parentFile.parentFile, "theme.name").takeIf { it.isFile }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
        ?: file.canonicalFile.parentFile?.name?.takeUnless { it == "theme" || it == "current" }
    return parseOmarchyColors(file.readText(), name)
}

@Composable
internal actual fun rememberLocalOmarchyTheme(): OmarchyWebsiteTheme? = produceState<OmarchyWebsiteTheme?>(null) {
    if (!isLinux) return@produceState
    var last: ThemeFileStamp? = null
    while (true) {
        // `omarchy-theme-set` swaps the `current/theme` link, so the resolved
        // path changes even when the new file is older than the last one.
        val next = withContext(Dispatchers.IO) {
            suspendRunCatching {
                val file = omarchyColorFiles().firstOrNull { it.isFile } ?: return@suspendRunCatching null to null
                val stamp = ThemeFileStamp(file.canonicalPath, file.lastModified())
                stamp to if (stamp == last) value else readLocalTheme(file)
            }.getOrElse { null to null }
        }
        last = next.first
        value = next.second
        delay(1_500)
    }
}.value
