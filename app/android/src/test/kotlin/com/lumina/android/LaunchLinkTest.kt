package com.lumina.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class LaunchLinkTest {
    @Test
    fun coldStartRoutesTheLaunchingInvitation() {
        val link = LaunchLink.atCreate(restoringState = false, data = "lumina://pair?code=1")
        assertEquals("lumina://pair?code=1", link.link)
        assertEquals(0, link.revision)
    }

    @Test
    fun recreationDoesNotReplayTheConsumedInvitation() {
        val link = LaunchLink.atCreate(restoringState = true, data = "lumina://pair?code=1")
        assertNull(link.link)
    }

    @Test
    fun launcherStartHasNothingToRoute() {
        assertNull(LaunchLink.atCreate(restoringState = false, data = null).link)
    }

    @Test
    fun repeatedIdenticalIntentsAreRoutedEachTime() {
        val first = LaunchLink.atCreate(restoringState = false, data = null).onNewIntent("lumina://connect?id=a")
        val second = first.onNewIntent("lumina://connect?id=a")
        assertEquals(first.link, second.link)
        assertNotEquals(first, second, "a new revision makes the UI route the same link again")
        assertEquals(2, second.revision)
    }
}
