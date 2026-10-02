package com.lumina.desktop

import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.window.WindowExceptionHandler
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.theme.LuminaTheme
import org.junit.Assume.assumeTrue
import java.awt.Component
import java.awt.Container
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class DesktopDialogWindowTest {
    @Test
    fun actualWindowRendersBoundedConnectionDialog() {
        assumeTrue(System.getenv("LUMINA_DESKTOP_WINDOW_ACCEPTANCE") == "1")
        configureDesktopRendering()
        val error = AtomicReference<Throwable>()
        val finished = CountDownLatch(1)
        SwingUtilities.invokeLater {
            val window = ComposeWindow()
            window.exceptionHandler = WindowExceptionHandler { failure ->
                error.compareAndSet(null, failure)
            }
            window.setSize(800, 600)
            window.setContent {
                LuminaTheme(darkTheme = true, dynamicColor = false) {
                    LuminaConnectionDialog("Add computer", onDismiss = {}) {}
                }
            }
            window.isVisible = true
            Timer(2_000) {
                try {
                    fun checkBounds(component: Component) {
                        check(component.width in 0..16_384 && component.height in 0..16_384) {
                            "Invalid native component geometry: ${component.size}"
                        }
                        if (component is Container) component.components.forEach(::checkBounds)
                    }
                    check(window.isShowing)
                    checkBounds(window)
                } catch (failure: Throwable) {
                    error.compareAndSet(null, failure)
                } finally {
                    window.dispose()
                    finished.countDown()
                }
            }.apply { isRepeats = false }.start()
        }
        assertTrue(finished.await(10, TimeUnit.SECONDS), "Desktop dialog did not render")
        assertNull(error.get(), error.get()?.stackTraceToString())
    }
}
