package com.lumina.engine.decode

import com.lumina.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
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
            runCatching {
                val lib = Native.load("lumina_ffi", LuminaPresentLib::class.java)
                // JNA binds methods lazily; missing C symbols must not trip later.
                NativeLibrary.getInstance("lumina_ffi").getFunction("lumina_present_create")
                lib
            }.getOrNull()
        } else {
            null
        }

    val available: Boolean = native != null

    fun createView(): Long {
        val lib = native ?: return 0L
        return runCatching {
            Pointer.nativeValue(lib.lumina_present_create() ?: return@runCatching 0L)
        }.getOrDefault(0L)
    }

    fun destroyView(handle: Long) {
        if (handle == 0L) return
        runCatching { native?.lumina_present_destroy(Pointer(handle)) }
    }

    fun attachToComponent(viewHandle: Long, component: Component): Boolean {
        if (viewHandle == 0L) return false
        val lib = native ?: return false
        val parent = componentNsView(component) ?: return false
        return runCatching {
            lib.lumina_present_attach_to_parent(Pointer(viewHandle), parent) != 0
        }.getOrDefault(false)
    }

    fun detachFromParent(viewHandle: Long) {
        if (viewHandle == 0L) return
        runCatching { native?.lumina_present_detach_from_parent(Pointer(viewHandle)) }
    }

    fun isReadyForDisplay(viewHandle: Long): Boolean {
        if (viewHandle == 0L) return false
        return runCatching {
            native?.lumina_present_ready_for_display(Pointer(viewHandle)) == 1
        }.getOrDefault(false)
    }

    fun setActive(viewHandle: Long) {
        runCatching {
            native?.lumina_present_set_active(if (viewHandle == 0L) null else Pointer(viewHandle))
        }
    }

    fun clearActive() {
        runCatching { native?.lumina_present_set_active(null) }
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
    fun lumina_present_ready_for_display(view: Pointer?): Int
    fun lumina_present_set_active(view: Pointer?)
}
