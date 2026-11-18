package com.lumina.engine.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NativeDisplaySelectionTest {
    @Test
    fun anAcknowledgedSwitchWaitsForTheNewPicture() = runTest {
        val displayed = MutableStateFlow<Long?>(100)
        val requested = CompletableDeferred<Unit>()
        val result = async {
            selectNativeDisplay(displayed, { true }) {
                requested.complete(Unit)
                300
            }
        }
        requested.await()
        displayed.value = 250
        assertFalse(result.isCompleted)
        displayed.value = 300
        assertEquals(DisplaySelectionOutcome.Changed, result.await().getOrThrow())
    }

    @Test
    fun reportsAnAcceptedSwitchWithoutAKeyframeAsPending() = runTest {
        val outcome = selectNativeDisplay(MutableStateFlow(100L), { true }) { 0 }
        assertEquals(DisplaySelectionOutcome.PicturePending, outcome.getOrThrow())
    }

    @Test
    fun ignoresThePictureWhenItsConnectionRetires() = runTest {
        val requested = CompletableDeferred<Unit>()
        val current = MutableStateFlow(true)
        val displayed = MutableStateFlow<Long?>(null)
        val result = async {
            selectNativeDisplay(displayed, { current.value }) {
                requested.complete(Unit)
                300
            }
        }
        requested.await()
        current.value = false
        displayed.value = 300
        assertTrue(result.await().isFailure)
    }
}
