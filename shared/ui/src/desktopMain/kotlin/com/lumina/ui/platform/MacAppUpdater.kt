package com.lumina.ui.platform

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import java.io.File

/** The packaged Objective-C bridge owns Sparkle and dispatches its API onto AppKit. */
internal object MacAppUpdater {
    interface Begin : Callback {
        fun invoke(): Int
    }
    interface End : Callback {
        fun invoke()
    }
    interface Bridge : Library {
        fun lumina_updater_start(begin: Begin, end: End)
        fun lumina_updater_ready(): Int
        fun lumina_updater_automatic(): Int
        fun lumina_updater_set_automatic(enabled: Int)
        fun lumina_updater_check()
        fun lumina_updater_version(): String
    }

    // Strong references are required until the process exits: AppKit calls these later.
    private val begin = object : Begin {
        override fun invoke(): Int = if (desktopUpdateActivity.beginUpdate()) 1 else 0
    }
    private val end = object : End {
        override fun invoke() = desktopUpdateActivity.endUpdate()
    }
    private val bridge: Bridge? by lazy {
        runCatching {
            val resources = System.getProperty("compose.application.resources.dir") ?: return@runCatching null
            val bundle = generateSequence(File(resources)) { it.parentFile }.firstOrNull { it.name.endsWith(".app") }
                ?: return@runCatching null
            val library = File(bundle, "Contents/Frameworks/libLuminaUpdater.dylib")
            if (!library.isFile) return@runCatching null
            Native.load(library.absolutePath, Bridge::class.java).also { it.lumina_updater_start(begin, end) }
        }.getOrNull()
    }

    fun start() {
        bridge
    }
    val available: Boolean get() = bridge?.lumina_updater_ready() == 1
    val automatic: Boolean get() = bridge?.lumina_updater_automatic() == 1
    val version: String get() = bridge?.lumina_updater_version().orEmpty()
    fun setAutomatic(enabled: Boolean) {
        bridge?.lumina_updater_set_automatic(if (enabled) 1 else 0)
    }
    fun check() {
        bridge?.lumina_updater_check()
    }
}

fun startDesktopUpdates() {
    if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) MacAppUpdater.start()
}
