package com.lumina.ui.viewmodel

import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The N06 consent gate at the state boundary: without per-computer consent,
 * notification bodies and summaries never cross into UI state. The count (list
 * length) and app names survive so the indicator and the inbox's app rows keep
 * working; ids survive so the toast dedup keeps working.
 */
class NotificationContentConsentTest {
    private val snapshot = DesktopCompanionSnapshot(
        schema = 1,
        supported = true,
        videoEnabled = false,
        notifications = listOf(
            DesktopCompanionNotification(1, "Ghostty", "Build finished", "Tests passed in 4s"),
            DesktopCompanionNotification(2, "Signal", "Ada", "Are you joining the call?"),
        ),
    )

    @Test fun consentOffStripsBodiesAndSummariesButKeepsCountAppsAndIds() {
        val stripped = snapshot.withNotificationContentConsent(contentEnabled = false)
        assertEquals(2, stripped.notifications.size, "The indicator's count must survive")
        assertEquals(listOf(1L, 2L), stripped.notifications.map { it.id }, "Toast dedup keys must survive")
        assertEquals(listOf("Ghostty", "Signal"), stripped.notifications.map { it.app }, "App names are kept")
        assertTrue(stripped.notifications.all { it.summary.isBlank() && it.body.isBlank() }, "No content may cross")
    }

    @Test fun consentOnPassesBodiesThroughUntouched() {
        val passed = snapshot.withNotificationContentConsent(contentEnabled = true)
        assertSame(snapshot, passed)
        assertEquals("Build finished", passed.notifications.single { it.id == 1L }.summary)
        assertEquals("Tests passed in 4s", passed.notifications.single { it.id == 1L }.body)
    }

    @Test fun alreadyBlankNotificationsReturnTheSameSnapshot() {
        val blank = snapshot.copy(notifications = snapshot.notifications.map { it.copy(summary = "", body = "") })
        assertSame(blank, blank.withoutNotificationContent())
    }

    @Test fun togglingConsentOffClearsOnlyNotificationContent() {
        val stripped = snapshot.withNotificationContentConsent(contentEnabled = false)
        assertEquals(snapshot.windows, stripped.windows)
        assertEquals(snapshot.workspaces, stripped.workspaces)
        assertEquals(snapshot.capabilities, stripped.capabilities)
        assertEquals(snapshot.notificationsAvailable, stripped.notificationsAvailable)
    }
}
