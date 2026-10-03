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
if not 30 <= FIXTURE_LIFETIME_SECONDS <= 86400:
    raise ValueError("Fixture duration must be between 30 seconds and one day")


class VisualInput(Gtk.Application):
    def do_activate(self):
        self.counter = 0
        self.phase = 0
        window = Gtk.ApplicationWindow(
            application=self, title="Lumina disposable visual input acceptance"
        )
        area = Gtk.DrawingArea(focusable=True)

        def draw(widget, cr, width, height):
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
                on = bool(self.counter & (1 << bit))
                cr.set_source_rgb(0.9 if on else 0.05, 0.05, 0.05 if on else 0.9)
                cr.rectangle((0.2 + bit * 0.075 - 0.025) * width, 0.45 * height, 0.05 * width, 0.1 * height)
                cr.fill()

        def acknowledge(kind, **fields):
            self.counter = (self.counter + 1) % 256
            print(json.dumps(dict(event=kind, counter=self.counter, monotonic_ns=time.monotonic_ns(), **fields)), flush=True)
            area.queue_draw()

        clicks = Gtk.GestureClick(button=0)
        clicks.connect("pressed", lambda g, n, x, y: acknowledge("pressed", button=g.get_current_button(), x=x, y=y))
        clicks.connect("released", lambda g, n, x, y: print(json.dumps(dict(event="released", button=g.get_current_button())), flush=True))
        area.add_controller(clicks)
        motion = Gtk.EventControllerMotion()
        motion.connect("enter", lambda c, x, y: print(json.dumps(dict(event="pointer_enter", x=x, y=y)), flush=True))
        motion.connect("leave", lambda c: print(json.dumps(dict(event="pointer_leave")), flush=True))
        area.add_controller(motion)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", lambda c, key, code, state: (acknowledge("key", keyval=key), True)[1])
        keys.connect("key-released", lambda c, key, code, state: print(json.dumps(dict(event="key_released", keyval=key)), flush=True))
        if os.getenv("LUMINA_VISUAL_WATCH_ONLY") != "1":
            area.add_controller(keys)
        scroll = Gtk.EventControllerScroll(flags=Gtk.EventControllerScrollFlags.BOTH_AXES)
        scroll.connect("scroll", lambda c, dx, dy: (acknowledge("scroll", dx=dx, dy=dy), True)[1])
        area.add_controller(scroll)
        area.set_draw_func(draw)
        window.set_child(area)
        window.fullscreen()
        window.present()
        area.grab_focus()
        print(json.dumps(dict(event="ready")), flush=True)
        if os.getenv("LUMINA_VISUAL_ANIMATE") == "1":
            def tick():
                self.phase = (self.phase + 1) % 96
                area.queue_draw()
                return True
            GLib.timeout_add(16, tick)
        GLib.timeout_add_seconds(FIXTURE_LIFETIME_SECONDS, lambda: (self.quit(), False)[1])


VisualInput(application_id="com.lumina.visual.acceptance").run([])
