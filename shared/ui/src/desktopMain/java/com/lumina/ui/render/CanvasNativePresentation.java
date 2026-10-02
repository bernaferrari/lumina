package com.lumina.ui.render;

import com.lumina.engine.decode.DesktopNativePresent;
import java.awt.Canvas;
import org.jetbrains.skiko.AWTKt;

/** Isolates the pinned Skiko runtime's JVM-public JAWT bridge. */
public final class CanvasNativePresentation {
    private CanvasNativePresentation() {}

    public static boolean attach(long handle, Canvas canvas) {
        if (!canvas.isDisplayable()) return false;
        try {
            // Skiko locks/frees the drawing surface. macOS platformInfo is
            // JAWT_SurfaceLayers, never an NSView pointer (JNA returns zero).
            return AWTKt.useDrawingSurfacePlatformInfo(canvas, surface ->
                DesktopNativePresent.INSTANCE.attachToDrawingSurface(
                    handle, surface, canvas.getWidth(), canvas.getHeight()));
        } catch (RuntimeException | LinkageError failure) {
            return false;
        }
    }
}
