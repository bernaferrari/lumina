import java.awt.Canvas;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import org.jetbrains.skiko.AWTKt;

/** Integration gate for real macOS JAWT/Skiko and the packaged native exports. */
public final class LuminaCanvasProbe {
    public interface Present extends Library {
        Pointer lumina_present_create();
        int lumina_present_attach_to_awt_surface(Pointer view, Pointer surface, double width, double height);
        void lumina_present_destroy(Pointer view);
    }
    public static void main(String[] args) throws Exception {
        org.jetbrains.skiko.Library.INSTANCE.load();
        Present nativeView = Native.load(args[0], Present.class);
        Pointer view = nativeView.lumina_present_create();
        if (view == null) throw new AssertionError("Native view unavailable");
        try {
            SwingUtilities.invokeAndWait(() -> {
                JFrame window = new JFrame("Lumina surface integration test");
                Canvas canvas = new Canvas();
                window.add(canvas);
                window.setSize(300, 200);
                window.setVisible(true);
                try {
                    AWTKt.useDrawingSurfacePlatformInfo(canvas, surface -> {
                        if (surface == 0) throw new AssertionError("No JAWT surface");
                        if (nativeView.lumina_present_attach_to_awt_surface(
                                view, new Pointer(surface), canvas.getWidth(), canvas.getHeight()) != 1) {
                            throw new AssertionError("Native attachment rejected");
                        }
                        return null;
                    });
                } finally {
                    window.dispose();
                }
            });
            System.out.println("Verified real macOS JAWT attachment");
        } finally {
            nativeView.lumina_present_destroy(view);
        }
        System.exit(0);
    }
}
