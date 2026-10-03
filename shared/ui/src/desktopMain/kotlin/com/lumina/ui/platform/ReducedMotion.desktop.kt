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
internal actual fun reducedMotionRequested(): Boolean {
    if (!System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) return false
    val reduced by produceState(initialValue = true) {
        while (true) {
            value = withContext(Dispatchers.IO) { MacMotionPreference.read() }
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
