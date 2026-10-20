package com.lumina.ui.text

import kotlin.test.Test
import kotlin.test.assertEquals

class ComputerNameTest {
    @Test
    fun bareHostNamesReadLikeNames() {
        assertEquals("Omarchy", computerDisplayName("omarchy"))
        assertEquals("Studio", computerDisplayName("studio.local"))
        assertEquals("Den-pc", computerDisplayName("den-pc"))
    }

    @Test
    fun namesPeopleTypedStayAsSaved() {
        assertEquals("Omarchy", computerDisplayName("Omarchy"))
        assertEquals("my desk", computerDisplayName("my desk"))
        assertEquals("MacBook-Pro", computerDisplayName("MacBook-Pro"))
    }

    @Test
    fun addressesAndIdsAreLeftAlone() {
        assertEquals("192.168.0.169", computerDisplayName("192.168.0.169"))
        assertEquals("192.168.0.169:4435", computerDisplayName("192.168.0.169:4435"))
        assertEquals("482913076", computerDisplayName("482913076"))
        assertEquals("box.example.com", computerDisplayName("box.example.com"))
        assertEquals("sunshine://10.0.0.2", computerDisplayName("sunshine://10.0.0.2"))
    }
}
