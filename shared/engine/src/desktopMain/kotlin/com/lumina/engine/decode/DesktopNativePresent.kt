package com.lumina.engine.decode

import com.lumina.domain.logging.LuminaLog
import com.lumina.engine.rust.NativeLibraryLoader
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer

/**
 * macOS GPU present: NSView + AVSampleBufferDisplayLayer hosted in an AWT Canvas.
 * Linux/Windows callers get no-ops so the Skia fallback stays in use.
 *
 * A view is a Rust-owned registry handle, never a native pointer. Calls with a
 * destroyed or stale handle are harmless no-ops, so an IO-thread readiness
 * poll may race a UI-thread [destroyView] safely, and destroying twice is fine.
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
                LuminaLog.warn("DesktopNativePresent", "Native video presentation unavailable", failure)
            }.getOrNull()
        } else {
            null
        }

    val available: Boolean = native != null

    fun createView(): Long {
        val lib = native ?: return 0L
        return runCatching { lib.lumina_present_create() }.getOrDefault(0L)
    }

    fun destroyView(handle: Long) {
        if (handle == 0L) return
        runCatching { native?.lumina_present_destroy(handle) }
    }

    /** Surface is JAWT_SurfaceLayers, not an NSView. Borrowed only during this call. */
    fun attachToDrawingSurface(viewHandle: Long, surface: Long, width: Int, height: Int): Boolean {
        if (viewHandle == 0L || surface == 0L || width <= 0 || height <= 0) return false
        return runCatching {
            native?.lumina_present_attach_to_awt_surface(viewHandle, Pointer(surface), width.toDouble(), height.toDouble()) == 1
        }.getOrDefault(false)
    }

    fun detachFromParent(viewHandle: Long) {
        if (viewHandle == 0L) return
        runCatching { native?.lumina_present_detach_from_parent(viewHandle) }
    }

    fun isReadyForDisplay(viewHandle: Long): Boolean {
        if (viewHandle == 0L) return false
        return runCatching {
            native?.lumina_present_ready_for_display(viewHandle) == 1
        }.getOrDefault(false)
    }

    private val isMacOs: Boolean
        get() = System.getProperty("os.name").orEmpty().contains("Mac", ignoreCase = true)
}

/** Views are `u64` registry handles; `i32` results are 1 = ok, 0 = rejected/stale, -1 = native panic. */
private interface LuminaPresentLib : Library {
    fun lumina_present_create(): Long
    fun lumina_present_destroy(view: Long): Int
    fun lumina_present_attach_to_awt_surface(view: Long, surface: Pointer?, width: Double, height: Double): Int
    fun lumina_present_detach_from_parent(view: Long): Int
    fun lumina_present_ready_for_display(view: Long): Int
}
