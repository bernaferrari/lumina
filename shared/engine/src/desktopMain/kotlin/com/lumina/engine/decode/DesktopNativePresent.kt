package com.lumina.engine.decode

import com.lumina.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer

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
                NativeLibrary.getInstance("lumina_ffi").getFunction("lumina_present_attach_to_awt_surface")
                lib
            }.onFailure { failure ->
                System.err.println("Native video presentation unavailable: ${failure.javaClass.simpleName}")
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

    /** Surface is JAWT_SurfaceLayers, not an NSView. Borrowed only during this call. */
    fun attachToDrawingSurface(viewHandle: Long, surface: Long, width: Int, height: Int): Boolean {
        if (viewHandle == 0L || surface == 0L || width <= 0 || height <= 0) return false
        return runCatching {
            native?.lumina_present_attach_to_awt_surface(Pointer(viewHandle), Pointer(surface), width.toDouble(), height.toDouble()) == 1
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

    private val isMacOs: Boolean
        get() = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true)
}

private interface LuminaPresentLib : Library {
    fun lumina_present_create(): Pointer?
    fun lumina_present_destroy(view: Pointer?)
    fun lumina_present_attach_to_awt_surface(view: Pointer?, surface: Pointer?, width: Double, height: Double): Int
    fun lumina_present_detach_from_parent(view: Pointer?)
    fun lumina_present_ready_for_display(view: Pointer?): Int
    fun lumina_present_set_active(view: Pointer?)
}
