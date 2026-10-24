package com.lumina.ui.components.session

import kotlin.test.Test
import kotlin.test.assertEquals

class ReadableOpeningZoomTest {
    @Test
    fun aPictureThatFillsMostOfTheAreaStaysFitted() {
        assertEquals(1f, readableOpeningZoom(1f))
        assertEquals(1f, readableOpeningZoom(1.4f))
    }

    @Test
    fun aThinBandOnAnUprightPhoneOpensAtTwice() {
        // 16:9 on a 390 x 700 area: the fitted picture is 219 tall.
        assertEquals(2f, readableOpeningZoom(700f / 219f))
    }

    @Test
    fun theOpeningZoomNeverOverfillsTheHeight() {
        assertEquals(1.7f, readableOpeningZoom(1.7f))
    }

    @Test
    fun degenerateSizesStayFitted() {
        assertEquals(1f, readableOpeningZoom(Float.NaN))
        assertEquals(1f, readableOpeningZoom(Float.POSITIVE_INFINITY))
    }
}
