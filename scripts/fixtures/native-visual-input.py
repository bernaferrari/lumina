#!/usr/bin/env python3
"""Disposable GTK4 visual acknowledgement for opted-in native acceptance.

Run as a bounded transient user service on the test desktop. Stop the service
to restore the previous desktop. No personal text is recorded.
"""
import json
import os
import time

import gi

gi.require_version("Gtk", "4.0")
from gi.repository import GLib, Gtk

FIXTURE_LIFETIME_SECONDS = int(os.getenv("LUMINA_VISUAL_DURATION_SECONDS", "600"))
DETAILED_INPUT = os.getenv("LUMINA_VISUAL_DETAILED_INPUT") == "1"
TEXT_TARGET = os.getenv("LUMINA_VISUAL_TEXT_TARGET") == "1"
# Only this disposable fixture's known marker is compared; never record a draft.
EXPECTED_TEXT = "LUMINA_NATIVE_TEXT_OK_ä🐧"
if not 30 <= FIXTURE_LIFETIME_SECONDS <= 86400:
    raise ValueError("Fixture duration must be between 30 seconds and one day")


def event_record(kind, counter):
    """Bracket this host's wall read with its own monotonic clock, never input contents."""
    before = time.monotonic_ns()
    wall = time.time_ns()
    after = time.monotonic_ns()
    return dict(event=kind, counter=counter, monotonic_ns=before,
                wall_unix_ns=wall, monotonic_after_ns=after)


class VisualInput(Gtk.Application):
    def do_activate(self):
        self.counter = 0
        self.last_drawn_counter = None
        self.phase = 0
        window = Gtk.ApplicationWindow(
            application=self, title="Lumina disposable visual input acceptance"
        )
        area = Gtk.DrawingArea(focusable=True)

        def draw(widget, cr, width, height):
            drawn_counter = self.counter
            cr.set_source_rgb(0.04, 0.04, 0.04)
            cr.paint()
            if os.getenv("LUMINA_VISUAL_ANIMATE") == "1":
                cr.set_source_rgb(0.9, 0.55, 0.1)
                cr.rectangle((self.phase / 100) * width, 0.15 * height, 0.04 * width, 0.04 * height)
                cr.fill()
            for x in (0.1, 0.9):
                cr.set_source_rgb(0.05, 0.9, 0.05)
                cr.rectangle((x - 0.025) * width, 0.45 * height, 0.05 * width, 0.1 * height)
                cr.fill()
            for bit in range(8):
                on = bool(drawn_counter & (1 << bit))
                cr.set_source_rgb(0.9 if on else 0.05, 0.05, 0.05 if on else 0.9)
                cr.rectangle((0.2 + bit * 0.075 - 0.025) * width, 0.45 * height, 0.05 * width, 0.1 * height)
                cr.fill()
            if self.last_drawn_counter != drawn_counter:
                # Drawing commands have finished; this is not compositor commit or scanout.
                print(json.dumps(event_record("draw_complete", drawn_counter)), flush=True)
                self.last_drawn_counter = drawn_counter

        def emit(kind, **details):
            record = event_record(kind, self.counter)
            if DETAILED_INPUT:
                record.update(details)
            print(json.dumps(record), flush=True)

        def acknowledge(kind, **details):
            self.counter = (self.counter + 1) % 256
            emit(kind, **details)
            area.queue_draw()

        clicks = Gtk.GestureClick(button=0)
        def pointer_details(gesture, count, x, y):
            return dict(button=gesture.get_current_button(), click_count=count,
                        x=x, y=y, width=area.get_width(), height=area.get_height())
        clicks.connect("pressed", lambda g, n, x, y: acknowledge("pressed", **pointer_details(g, n, x, y)))
        clicks.connect("released", lambda g, n, x, y: emit("released", **pointer_details(g, n, x, y)))
        area.add_controller(clicks)
        motion = Gtk.EventControllerMotion()
        motion.connect("enter", lambda c, x, y: emit("pointer_enter"))
        motion.connect("leave", lambda c: emit("pointer_leave"))
        if DETAILED_INPUT:
            self.last_motion_ns = 0
            def on_motion(controller, x, y):
                now = time.monotonic_ns()
                if now - self.last_motion_ns >= 50_000_000:
                    emit("motion", x=x, y=y, width=area.get_width(), height=area.get_height())
                    self.last_motion_ns = now
            motion.connect("motion", on_motion)
        area.add_controller(motion)
        keys = Gtk.EventControllerKey()
        # Only numeric key identifiers in an explicitly opted-in disposable
        # fixture; never retain text from another application or physical device.
        keys.connect("key-pressed", lambda c, key, code, state: (acknowledge("key", keyval=key, keycode=code), True)[1])
        keys.connect("key-released", lambda c, key, code, state: emit("key_released", keyval=key, keycode=code))
        if os.getenv("LUMINA_VISUAL_WATCH_ONLY") != "1":
            area.add_controller(keys)
        scroll = Gtk.EventControllerScroll(flags=Gtk.EventControllerScrollFlags.BOTH_AXES)
        scroll.connect("scroll", lambda c, dx, dy: (acknowledge("scroll", dx=dx, dy=dy), True)[1])
        area.add_controller(scroll)
        area.set_draw_func(draw)
        if TEXT_TARGET:
            overlay = Gtk.Overlay(child=area)
            entry = Gtk.Entry(placeholder_text="Disposable text acceptance")
            entry.set_size_request(520, 56)
            entry.set_halign(Gtk.Align.START)
            entry.set_valign(Gtk.Align.END)
            entry.set_margin_start(32)
            entry.set_margin_bottom(32)
            def text_changed(widget):
                value = widget.get_text()
                emit("text_target", characters=len(value),
                     expected_marker_matches=value == EXPECTED_TEXT)
            entry.connect("changed", text_changed)
            overlay.add_overlay(entry)
            window.set_child(overlay)
        else:
            window.set_child(area)
        window.fullscreen()
        window.present()
        area.grab_focus()
        emit("ready")
        if os.getenv("LUMINA_VISUAL_ANIMATE") == "1":
            def tick():
                self.phase = (self.phase + 1) % 96
                area.queue_draw()
                return True
            GLib.timeout_add(16, tick)
        GLib.timeout_add_seconds(FIXTURE_LIFETIME_SECONDS, lambda: (self.quit(), False)[1])


VisualInput(application_id="com.lumina.visual.acceptance").run([])
