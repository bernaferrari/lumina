package com.luminaflex.engine.decode

import com.luminaflex.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import java.awt.Component

/**
 * macOS GPU present: NSView + AVSampleBufferDisplayLayer hosted in an AWT Canvas.
 * Linux/Windows callers get no-ops so the Skia fallback stays in use.
 */
object DesktopNativePresent {
    private val native: LuminaPresentLib? =
        if (isMacOs) {
            NativeLibraryLoader.ensureLoaded()
            runCatching { Native.load("lumina_ffi", LuminaPresentLib::class.java) }.getOrNull()
        } else {
            null
        }

    val available: Boolean = native != null

    fun createView(): Long {
        val lib = native ?: return 0L
        return Pointer.nativeValue(lib.lumina_present_create() ?: return 0L)
    }

    fun destroyView(handle: Long) {
        if (handle == 0L) return
        native?.lumina_present_destroy(Pointer(handle))
    }

    fun attachToComponent(viewHandle: Long, component: Component): Boolean {
        if (viewHandle == 0L) return false
        val lib = native ?: return false
        val parent = componentNsView(component) ?: return false
        return lib.lumina_present_attach_to_parent(Pointer(viewHandle), parent) != 0
    }

    fun detachFromParent(viewHandle: Long) {
        if (viewHandle == 0L) return
        native?.lumina_present_detach_from_parent(Pointer(viewHandle))
    }

    fun setActive(viewHandle: Long) {
        native?.lumina_present_set_active(if (viewHandle == 0L) null else Pointer(viewHandle))
    }

    fun clearActive() {
        native?.lumina_present_set_active(null)
    }

    private fun componentNsView(component: Component): Pointer? {
        if (!component.isDisplayable) return null
        val id = runCatching { Native.getComponentID(component) }.getOrDefault(0L)
        return id.takeIf { it != 0L }?.let(::Pointer)
    }

    private val isMacOs: Boolean
        get() = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true)
}

private interface LuminaPresentLib : Library {
    fun lumina_present_create(): Pointer?
    fun lumina_present_destroy(view: Pointer?)
    fun lumina_present_attach_to_parent(view: Pointer?, parent: Pointer?): Int
    fun lumina_present_detach_from_parent(view: Pointer?)
    fun lumina_present_set_active(view: Pointer?)
}
