package com.lumina.ui.navigation

import androidx.navigation3.runtime.NavKey
import androidx.savedstate.serialization.decodeFromSavedState
import androidx.savedstate.serialization.encodeToSavedState
import kotlinx.serialization.PolymorphicSerializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Android restores the back stack after process death. A session route must not come
 * back as an open session: it skipped the launch gate and credential preflight of the
 * new process, so it is recognised and sent through the gate again.
 */
class SessionRouteRestoreTest {
    private fun restore(route: NavKey): NavKey {
        val serializer = PolymorphicSerializer(NavKey::class)
        val saved = encodeToSavedState(serializer, route, luminaNavSavedStateConfig)
        return decodeFromSavedState(serializer, saved, luminaNavSavedStateConfig)
    }

    @Test
    fun aSessionAdmittedInThisProcessSurvivesARecreation() {
        val route = LuminaSessionRoute("office", companionMode = true)
        val restored = restore(route)
        assertEquals(route, restored)
        assertTrue((restored as LuminaSessionRoute).admittedInThisProcess)
        assertTrue(unadmittedSessionRoutes(listOf(LuminaHomeRoute, restored)).isEmpty())
    }

    @Test
    fun aSessionFromAnEarlierProcessIsNotAdmitted() {
        // The stamp is always saved, so a new process sees the old one rather than its own default.
        val earlier = LuminaSessionRoute("office", admittedBy = SessionRouteAdmission.process + 1)
        val restored = restore(earlier) as LuminaSessionRoute
        assertEquals(SessionRouteAdmission.process + 1, restored.admittedBy)
        assertFalse(restored.admittedInThisProcess)
        assertEquals(
            listOf(restored),
            unadmittedSessionRoutes(listOf(LuminaHomeRoute, LuminaSettingsRoute, restored)),
        )
    }
}
