package com.lumina.ui.viewmodel.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SessionInputStateTest {
    @Test
    fun keyRepeat_emits_after_initial_delay_then_interval() {
        val repeat = SessionKeyRepeat(initialDelayMs = 400, intervalMs = 33)
        assertTrue(repeat.onPress(65, modifiers = SessionModifierTracker.SHIFT, nowMs = 0))
        assertFalse(repeat.onPress(65, modifiers = 0, nowMs = 10))
        assertTrue(repeat.poll(399).isEmpty())
        val first = repeat.poll(400)
        assertEquals(1, first.size)
        assertEquals(65, first[0].keyCode)
        assertEquals(SessionModifierTracker.SHIFT, first[0].modifiers)
        assertTrue(repeat.poll(420).isEmpty())
        val second = repeat.poll(433)
        assertEquals(1, second.size)
        assertNotNull(repeat.onRelease(65))
        assertTrue(repeat.poll(500).isEmpty())
    }

    @Test
    fun keyRepeat_reset_cancels_all_held_keys() {
        val repeat = SessionKeyRepeat()
        repeat.onPress(65, 0, 0)
        repeat.onPress(66, 0, 0)
        val released = repeat.reset()
        assertEquals(setOf(65, 66), released.map { it.keyCode }.toSet())
        assertTrue(repeat.poll(1_000).isEmpty())
    }

    @Test
    fun modifierTracker_tracks_and_clears_on_reset() {
        val tracker = SessionModifierTracker()
        assertTrue(tracker.onKey(16, pressed = true))
        assertTrue(tracker.onKey(17, pressed = true))
        assertEquals(SessionModifierTracker.SHIFT or SessionModifierTracker.CTRL, tracker.modifiers)
        assertFalse(tracker.onKey(65, pressed = true))
        tracker.onKey(16, pressed = false)
        assertEquals(SessionModifierTracker.CTRL, tracker.modifiers)
        val released = tracker.reset()
        assertEquals(listOf(17), released)
        assertEquals(0, tracker.modifiers)
        assertFalse(tracker.isDown(17))
    }

    @Test
    fun mapScrollDelta_respects_natural_scroll_and_pixel_scale() {
        val (dx, dy) = SessionInputMath.mapScrollDelta(8f, 12f, naturalScroll = false, pixelsPerUnit = 4f)
        assertEquals(2, dx)
        assertEquals(3, dy)
        val natural = SessionInputMath.mapScrollDelta(0f, 12f, naturalScroll = true, pixelsPerUnit = 4f)
        assertEquals(-3, natural.second)
    }

    @Test
    fun flush_releases_held_non_modifier_keys_and_modifiers() {
        val repeat = SessionKeyRepeat()
        val modifiers = SessionModifierTracker()
        assertTrue(modifiers.onKey(16, pressed = true))
        assertTrue(repeat.onPress(37, modifiers = 0, nowMs = 0))
        val releasedMods = modifiers.reset()
        val releasedKeys = repeat.reset()
        val ups = (releasedMods + releasedKeys.map { it.keyCode }).toSet()
        assertEquals(setOf(16, 37), ups)
        assertTrue(repeat.poll(1_000).isEmpty())
    }

    @Test
    fun mapToFrameWithLetterbox_accounts_for_centered_frame() {
        val mapped = SessionInputMath.mapToFrameWithLetterbox(100f, 50f, 200f, 100f, 100, 100)
        assertNotNull(mapped)
        assertEquals(0.5f, mapped.first)
        assertEquals(0.5f, mapped.second)
    }

    @Test fun sidedModifiersShareFlagsButRetainIndependentReleaseOwnership() {
        val tracker = SessionModifierTracker()
        tracker.onKey(18, true)
        tracker.onKey(165, true)
        tracker.onKey(18, false)
        assertEquals(SessionModifierTracker.ALT, tracker.modifiers)
        assertEquals(listOf(165), tracker.reset())
        assertEquals(0, tracker.modifiers)
        assertTrue(SessionModifierTracker.isModifierKey(165))
    }
}
