package com.lumina.ui.l10n

import com.lumina.ui.res.Res
import com.lumina.ui.res.ab_no_saved
import com.lumina.ui.res.msg_conn_not_paired
import com.lumina.ui.res.ui_saved_computers_206ac1
import com.lumina.ui.res.ux_add_computer
import com.lumina.ui.res.ux_home_empty_title
import com.lumina.ui.testing.l10n
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The only tests that read English on purpose: the few product words that docs, support
 * replies and the store listing quote. Every other test finds copy through its resource,
 * so rewording strings.xml fails here, and only here, when one of these changes.
 */
class EnglishCopyTest {
    private val original = Locale.getDefault()

    @BeforeTest fun english() = Locale.setDefault(Locale.US)

    @AfterTest fun restore() = Locale.setDefault(original)

    @Test
    fun productWordsReadAsDocumented() {
        assertEquals("Saved computers", l10n(Res.string.ui_saved_computers_206ac1))
        assertEquals("Add computer", l10n(Res.string.ux_add_computer))
        assertEquals("No saved computers yet", l10n(Res.string.ab_no_saved))
        assertEquals("No computers yet.", l10n(Res.string.ux_home_empty_title))
    }

    @Test
    fun firstPairingInstructionsReadAsDocumented() {
        assertEquals(
            "This computer hasn’t paired with this device yet. On it, click Lumina in the bar, turn sharing on, " +
                "and scan the code with your phone’s camera. You only do this once.",
            l10n(Res.string.msg_conn_not_paired),
        )
    }
}
