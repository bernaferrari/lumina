package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.sun.jna.Function
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Live macOS accessibility preference; never run a subprocess on the UI thread. */
@Composable
internal actual fun systemReducedMotionRequested(): Boolean {
    val reduced by produceState(initialValue = true) {
        while (true) {
            value = withContext(Dispatchers.IO) { DesktopMotionPreference.read() }
            delay(1_000)
        }
    }
    return reduced
}

/** NSWorkspace is retained by AppKit; only selectors and borrowed singleton pointers cross JNA. */
internal object MacMotionPreference {
    private val reader by lazy { runCatching { Reader() }.getOrNull() }
    fun read(): Boolean = runCatching { readStrict() }.getOrDefault(true)
    internal fun readStrict(): Boolean = (reader ?: error("macOS motion preference is unavailable")).read()

    private class Reader {
        // Retain the library handle for the lifetime of the cached borrowed pointers.
        @Suppress("unused")
        private val appKit = NativeLibrary.getInstance("/System/Library/Frameworks/AppKit.framework/AppKit")
        private val objc = NativeLibrary.getInstance("objc")
        private val send: Function = objc.getFunction("objc_msgSend")
        private val selector = objc.getFunction("sel_registerName")
        private val workspace: Pointer
        private val reduceMotion: Pointer

        init {
            val workspaceClass = objc.getFunction("objc_getClass").invokePointer(arrayOf("NSWorkspace"))
                ?: error("NSWorkspace is unavailable")
            val shared = selector.invokePointer(arrayOf("sharedWorkspace"))
            workspace = send.invokePointer(arrayOf(workspaceClass, shared)) ?: error("NSWorkspace is unavailable")
            reduceMotion = selector.invokePointer(arrayOf("accessibilityDisplayShouldReduceMotion"))
                ?: error("Reduce Motion is unavailable")
        }

        // BOOL is one byte on supported macOS architectures; ignore unspecified upper return bits.
        // https://developer.apple.com/documentation/appkit/nsworkspace/accessibilitydisplayshouldreducemotion
        fun read(): Boolean = (send.invokeInt(arrayOf(workspace, reduceMotion)) and 0xff) != 0
    }
}

internal object DesktopMotionPreference {
    fun read(): Boolean = when {
        System.getProperty("os.name").startsWith("Mac", ignoreCase = true) -> MacMotionPreference.read()
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> runCatching {
            com.sun.jna.Memory(4).use { enabled ->
                val result = NativeLibrary.getInstance("user32").getFunction("SystemParametersInfoW")
                    .invokeInt(arrayOf(0x1042, 0, enabled, 0))
                result != 0 && enabled.getInt(0) == 0
            }
        }.getOrDefault(false)
        else -> linuxReducedMotion()
    }

    private fun linuxReducedMotion(): Boolean = runCatching {
        val desktop = System.getenv("XDG_CURRENT_DESKTOP").orEmpty().lowercase()
        if ("gnome" in desktop || "cinnamon" in desktop) {
            val process = ProcessBuilder("gsettings", "get", "org.gnome.desktop.interface", "enable-animations")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            try {
                process.waitFor(500, java.util.concurrent.TimeUnit.MILLISECONDS) &&
                    process.exitValue() == 0 &&
                    process.inputStream.bufferedReader().use { it.readText().trim() } == "false"
            } finally {
                process.destroyForcibly()
            }
        } else if ("kde" in desktop) {
            val configDirectory = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.config"
            kdeReducedMotion(java.io.File(configDirectory, "kdeglobals").takeIf { it.isFile }?.readText().orEmpty())
        } else {
            // Other compositors use the explicit app preference until a system signal is available.
            false
        }
    }.getOrDefault(false)

    internal fun kdeReducedMotion(config: String): Boolean {
        var kdeSection = false
        for (line in config.lineSequence()) {
            val value = line.trim()
            if (value.startsWith("[")) kdeSection = value == "[KDE]"
            if (kdeSection && value.substringBefore('=').trim() == "AnimationDurationFactor") {
                return value.substringAfter('=').trim().toDoubleOrNull() == 0.0
            }
        }
        return false
    }
}
