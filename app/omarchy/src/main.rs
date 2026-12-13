//! Omarchy home for Lumina. All host I/O runs outside the rendering thread.
mod host;

use host::{Action, Device, Snapshot};
use omarchy_gpui::gpui::{prelude::*, *};
use omarchy_gpui::ui::{
    Avatar, AvatarSize, Button, ConfirmDialog, Hero, ListRow, ToggleSwitch, Tone, paragraph,
    section_header, separator,
};
use omarchy_gpui::{Paint, gpui_platform};
use std::time::Duration;

const INITIAL_SIZE: (f32, f32) = (520., 440.);

#[derive(Default)]
struct Desktop {
    snapshot: Option<Snapshot>,
    viewer_installed: bool,
    error: Option<&'static str>,
    action_error: Option<&'static str>,
    busy: bool,
    command_running: bool,
    stop_queued: bool,
    pending_share: Option<bool>,
    pending_nearby: Option<bool>,
    refreshing: bool,
    revision: u64,
    confirming: Option<Device>,
    forget_selected: bool,
}

impl Desktop {
    fn new(cx: &mut Context<Self>) -> Self {
        let mut app = Self {
            viewer_installed: host::viewer_installed(),
            ..Self::default()
        };
        app.refresh(None, cx);
        cx.spawn(async move |this, cx| {
            loop {
                cx.background_executor().timer(Duration::from_secs(3)).await;
                if this.update(cx, |app, cx| app.refresh(None, cx)).is_err() {
                    break;
                }
            }
        })
        .detach();
        app
    }

    // A discovery change may restart sharing. Serialize Stop behind a running
    // command, but never behind the status and device reads that follow it.
    fn request_stop(&mut self) -> bool {
        if self.pending_share == Some(false) || self.stop_queued {
            return false;
        }
        if self.command_running {
            self.stop_queued = true;
            return false;
        }
        true
    }

    fn refresh(&mut self, action: Option<Action>, cx: &mut Context<Self>) {
        if matches!(action, Some(Action::Share(false))) {
            if !self.request_stop() {
                cx.notify();
                return;
            }
        } else if self.busy || (self.refreshing && action.is_none()) {
            return;
        }
        self.revision += 1;
        let revision = self.revision;
        self.refreshing = true;
        self.busy = action.is_some();
        self.pending_nearby = match &action {
            Some(Action::Nearby(on)) => Some(*on),
            _ => None,
        };
        self.pending_share = match &action {
            Some(Action::Share(on)) => Some(*on),
            _ => None,
        };
        if self.busy {
            self.action_error = None;
            cx.notify();
        }
        self.command_running = self.busy;
        cx.spawn(async move |this, cx| {
            let result = if let Some(action) = action {
                let result = cx
                    .background_executor()
                    .spawn(async move { host::perform(action) })
                    .await;
                let read = this.update(cx, |app, cx| {
                    app.command_running = false;
                    if std::mem::take(&mut app.stop_queued) {
                        app.refresh(Some(Action::Share(false)), cx);
                        return false;
                    }
                    true
                });
                if !matches!(read, Ok(true)) {
                    return;
                }
                Some(result)
            } else {
                None
            };
            let data = cx.background_executor().spawn(async { host::read() }).await;
            let _ = this.update(cx, |app, cx| {
                if app.finish(revision, result, data) {
                    cx.notify();
                }
            });
        })
        .detach();
    }

    fn finish(
        &mut self,
        revision: u64,
        action: Option<host::Result<()>>,
        data: host::Result<Snapshot>,
    ) -> bool {
        if revision != self.revision {
            return false;
        }
        self.refreshing = false;
        let changed = self.busy
            || match &data {
                Ok(snapshot) => self.snapshot.as_ref() != Some(snapshot),
                Err(error) => self.error != Some(*error),
            };
        self.busy = false;
        self.pending_share = None;
        self.pending_nearby = None;
        if let Some(result) = action {
            self.action_error = result.err();
        }
        match data {
            Ok(snapshot) => {
                if let Some(selected) = &self.confirming
                    && !snapshot
                        .devices
                        .as_ref()
                        .is_ok_and(|devices| devices.iter().any(|d| d.id == selected.id))
                {
                    self.confirming = None;
                }
                self.snapshot = Some(snapshot);
                self.error = None;
            }
            Err(error) => {
                self.confirming = None;
                self.snapshot = None;
                self.error = Some(error);
            }
        }
        changed
    }

    fn key_down(&mut self, event: &KeyDownEvent, window: &mut Window, cx: &mut Context<Self>) {
        let key = event.keystroke.key.as_str();
        if self.confirming.is_some() {
            match key {
                "escape" => self.confirming = None,
                "left" | "h" => self.forget_selected = false,
                "right" | "l" => self.forget_selected = true,
                "tab" => self.forget_selected = !self.forget_selected,
                "enter" | "kp_enter" | "space" if !event.keystroke.modifiers.modified() => {
                    if let Some(device) = self.confirming.take()
                        && self.forget_selected
                    {
                        self.refresh(Some(Action::Forget(device.id)), cx);
                    }
                }
                _ => return,
            }
            cx.notify();
        } else if key == "tab" {
            if event.keystroke.modifiers.shift {
                window.focus_prev(cx);
            } else {
                window.focus_next(cx);
            }
        } else {
            return;
        }
        cx.stop_propagation();
    }

    fn action(label: &'static str, action: Action, cx: &mut Context<Self>) -> Button {
        Button::new(label)
            .bordered(true)
            .on_click(cx.listener(move |app, _, _, cx| {
                app.refresh(Some(action.clone()), cx);
            }))
    }
}

impl Render for Desktop {
    fn render(&mut self, window: &mut Window, cx: &mut Context<Self>) -> impl IntoElement {
        let t = Paint::of(cx);
        let tokens = t.tokens();
        let pad = tokens.spacing.panel_padding as f32;
        let gap = tokens.spacing.panel_gap as f32;
        let viewport = f32::from(window.viewport_size().width);
        let width = (viewport - pad * 2.).clamp(1., 600.);
        let body = tokens.font.body;
        let focus = window
            .use_keyed_state("home-focus", cx, |_, cx| cx.focus_handle())
            .read(cx)
            .clone();
        if window.focused(cx).is_none() || (self.confirming.is_some() && !focus.is_focused(window))
        {
            window.focus(&focus, cx);
        }
        let mut page = div()
            .id("home")
            .track_focus(&focus)
            .on_key_down(cx.listener(Self::key_down))
            .size_full()
            .overflow_y_scroll()
            .flex()
            .flex_col()
            .bg(t.bg())
            .font_family(t.family())
            .text_color(t.fg())
            .py(px(pad))
            .px(px((viewport - width) / 2.))
            .gap(px(gap));
        if let Some(device) = &self.confirming {
            let id = device.id.clone();
            let dialog = ConfirmDialog::new(format!(
                "Forget {}? This ends its session and requires pairing again.",
                device.label()
            ))
            .width(width)
            .selected(usize::from(self.forget_selected))
            .labels("Cancel", "Forget")
            .on_cancel(cx.listener(|app, _, _, cx| {
                app.confirming = None;
                cx.notify();
            }))
            .on_confirm(cx.listener(move |app, _, _, cx| {
                if app.confirming.as_ref().is_some_and(|d| d.id == id) {
                    app.confirming = None;
                    app.refresh(Some(Action::Forget(id.clone())), cx);
                }
            }));
            return page.justify_center().child(dialog);
        }
        // Keep the header and switches in place as devices appear or disappear.
        page = page.pt(px(pad + gap));
        let mut logo = Avatar::new("Lumina")
            .icon("lumina-omarchy-desktop")
            .size_px(t.space(48.));
        let mut heading = Hero::new("", "Lumina");
        if let Some(snapshot) = &self.snapshot {
            let status = &snapshot.status;
            let (caption, tone) = match self.pending_share {
                Some(_) => ("Updating", Tone::Muted),
                _ if !status.running && status.service_active => ("Starting", Tone::Warning),
                _ if !status.running => ("Offline", Tone::Muted),
                _ if status.video_state.as_deref() == Some("failed") => ("Error", Tone::Urgent),
                _ if status.asking_count > 0 => ("Request", Tone::Warning),
                _ if status.viewers > 0 => ("Connected", Tone::Accent),
                _ => ("Available", Tone::Success),
            };
            logo = logo.status(tone);
            heading = heading.status(caption).error(tone == Tone::Urgent);
            if self.busy {
                let message = if self.stop_queued {
                    "Stop queued…"
                } else {
                    "Working…"
                };
                heading =
                    heading.trailing(omarchy_gpui::ui::label(&t, message, body, false, t.fg()));
            } else if status.running {
                let (label, icon) = if status.asking_count > 0 {
                    ("Review request", "󰂚")
                } else {
                    ("Pair a device", "󰐲")
                };
                heading = heading.trailing(
                    Self::action(label, Action::Panel, cx)
                        .icon(icon)
                        .selected(true),
                );
            }
        }
        page = page
            .child(
                div()
                    .flex()
                    .items_center()
                    .flex_shrink_0()
                    .gap(px(gap))
                    .child(logo)
                    .child(div().flex_1().min_w_0().child(heading)),
            )
            .child(separator(&t));
        if let Some(message) = self.action_error {
            page = page.child(paragraph(&t, message, body, t.urgent()));
        }
        let Some(snapshot) = &self.snapshot else {
            if self.error.is_some() && !self.busy {
                page = page.child(div().flex().child(Self::action(
                    "Stop sharing",
                    Action::Share(false),
                    cx,
                )));
            }
            return page.child(paragraph(
                &t,
                self.error.unwrap_or("Checking sharing status…"),
                body,
                t.dim(),
            ));
        };
        let status = &snapshot.status;
        let active = status.running || status.service_active;
        let sharing = self.pending_share.unwrap_or(active);
        let nearby = self.pending_nearby.unwrap_or(status.nearby_enabled);
        let discovery_locked = status.viewers > 0 || status.asking_count > 0;
        // One hit target and keyboard stop per setting, including the switch.
        let hover = &tokens.controls.hover;
        let fill = omarchy_gpui::color(hover.fill);
        let edge = omarchy_gpui::color(hover.border.color);
        let pressed = omarchy_gpui::color(tokens.controls.pressed.fill);
        let setting =
            |id: &'static str, row: ListRow, checked: bool, disabled: bool, action: Action| {
                // Reserve the theme’s per-side border so hover never moves the switch.
                omarchy_gpui::ui::border(div(), &hover.border)
                    .border_color(transparent_black())
                    .id(id)
                    .w_full()
                    .flex_shrink_0()
                    .rounded(t.radius())
                    .py(px(t.space(4.)))
                    .when(!disabled, |row| {
                        row.tab_index(0)
                            .cursor_pointer()
                            .hover(|style| style.bg(fill).border_color(edge))
                            .focus_visible(|style| style.bg(fill).border_color(edge))
                            .active(|style| style.bg(pressed))
                            .on_click(cx.listener(move |app, _, _, cx| {
                                app.refresh(Some(action.clone()), cx);
                            }))
                    })
                    .child(
                        row.disabled(disabled)
                            .trailing(ToggleSwitch::new("track", checked).interactive(false)),
                    )
            };
        page = page.child(setting(
            "sharing",
            ListRow::new("Share this computer")
                .glyph("󰍹")
                .glyph_color(if sharing {
                    tokens.palette.accent
                } else {
                    tokens.roles.text_dim
                })
                .subtitle(match self.pending_share {
                    Some(true) => "Starting sharing…".to_owned(),
                    Some(false) => "Stopping sharing…".to_owned(),
                    None => status.summary(),
                }),
            sharing,
            self.stop_queued || (self.busy && !sharing),
            Action::Share(!sharing),
        ));
        page = page.child(setting(
            "nearby",
            ListRow::new("Nearby discovery")
                .glyph("󰖩")
                .glyph_color(if nearby && !discovery_locked {
                    tokens.palette.accent
                } else {
                    tokens.roles.text_dim
                })
                .subtitle(if self.pending_nearby.is_some() {
                    "Updating discovery…"
                } else if discovery_locked {
                    "Locked during sessions and requests"
                } else if !nearby {
                    "Use an invitation or address"
                } else if !status.running {
                    "Visible when sharing starts"
                } else if status.nearby_ready {
                    "Visible on this network"
                } else {
                    "Waiting for local network discovery"
                }),
            nearby,
            discovery_locked || self.busy,
            Action::Nearby(!nearby),
        ));
        if self.viewer_installed && !self.busy {
            page = page.child(
                div()
                    .flex()
                    .child(Self::action("Open viewer", Action::Viewer, cx).icon("󰢹")),
            );
        }
        page = page.child(separator(&t));
        let devices = match &snapshot.devices {
            Ok(devices) => devices,
            Err(message) => {
                return page
                    .child(section_header(&t, "Paired devices"))
                    .child(paragraph(&t, *message, body, t.urgent()));
            }
        };
        page = page.child(section_header(
            &t,
            format!("Paired devices · {}", devices.len()),
        ));
        if devices.is_empty() {
            page = page.child(paragraph(
                &t,
                if status.running {
                    "Choose Pair a device and scan the code with Lumina on your phone."
                } else {
                    "Start sharing to pair your first device."
                },
                body,
                t.dim(),
            ));
        }
        for device in devices {
            let selected = device.clone();
            let detail = device.last_address.clone().unwrap_or_else(|| {
                if device.last_used_ms.is_some() {
                    "Previously connected".into()
                } else {
                    "Hasn’t connected yet".into()
                }
            });
            let forget = Button::new("Forget")
                .id(SharedString::from(format!("forget-{}", device.id)))
                .bordered(false)
                .on_click(cx.listener(move |app, _, _, cx| {
                    if !app.busy {
                        app.forget_selected = false;
                        app.confirming = Some(selected.clone());
                        cx.notify();
                    }
                }));
            page = page.child(
                ListRow::new(device.label())
                    .leading(Avatar::new(device.label()).size(AvatarSize::Small))
                    .id(SharedString::from(format!("device-{}", device.id)))
                    .subtitle(detail)
                    .width(width)
                    .when(!self.busy, |row| row.trailing(forget)),
            );
        }
        page
    }
}

// Use the same foreground blend as the shell panel on both light and dark themes.
fn readable_labels(cx: &mut App) {
    let mut tokens = (**omarchy_gpui::Theme::get(cx).tokens()).clone();
    tokens.roles.text_dim = tokens
        .palette
        .background
        .mix(tokens.palette.foreground, 0.85);
    tokens.roles.text_faint = tokens
        .palette
        .background
        .mix(tokens.palette.foreground, 0.73);
    omarchy_gpui::set_tokens(cx, tokens);
}

fn main() {
    #[cfg(feature = "snap")]
    if omarchy_gpui::snap::from_args(INITIAL_SIZE, |_, cx| {
        // Headless rendering captures two frames without waiting for the theme fade.
        let mut tokens = (**omarchy_gpui::Theme::get(cx).tokens()).clone();
        tokens.reduce_motion = true;
        omarchy_gpui::set_tokens(cx, tokens);
        readable_labels(cx);
        Desktop {
            viewer_installed: true,
            snapshot: Some(Snapshot {
                status: host::Status {
                    running: true,
                    service_active: true,
                    viewers: 1,
                    video_state: Some("ready".into()),
                    nearby_enabled: true,
                    nearby_ready: true,
                    asking_count: 0,
                },
                devices: Ok([("Phone", "192.0.2.14"), ("Laptop", "192.0.2.20")]
                    .into_iter()
                    .map(|(name, ip)| Device {
                        id: name.into(),
                        name: name.into(),
                        last_address: Some(ip.into()),
                        last_used_ms: Some(1),
                    })
                    .collect()),
            }),
            ..Default::default()
        }
    }) {
        return;
    }
    gpui_platform::application().run(|cx| {
        omarchy_gpui::init(cx);
        readable_labels(cx);
        omarchy_gpui::on_change(cx, |_, cx| cx.defer(readable_labels)).detach();
        let initial_size = size(px(INITIAL_SIZE.0), px(INITIAL_SIZE.1));
        let bounds = Bounds::centered(None, initial_size, cx);
        cx.on_window_closed(|cx, _| {
            if cx.windows().is_empty() {
                cx.quit();
            }
        })
        .detach();
        cx.open_window(
            WindowOptions {
                window_bounds: Some(WindowBounds::Windowed(bounds)),
                window_min_size: Some(size(px(370.), px(320.))),
                app_id: Some("lumina-omarchy-desktop".into()),
                ..Default::default()
            },
            |window, cx| {
                window.set_window_title("Lumina");
                cx.new(Desktop::new)
            },
        )
        .expect("open Lumina");
        cx.activate(true);
    });
}

#[cfg(test)]
mod tests {
    use super::Desktop;

    #[test]
    fn stop_waits_for_mutation_but_preempts_the_following_read() {
        let mut app = Desktop {
            busy: true,
            command_running: true,
            pending_share: Some(true),
            ..Default::default()
        };
        assert!(!app.request_stop());
        assert!(app.stop_queued);
        assert!(!app.request_stop());
        app.command_running = false;
        assert!(std::mem::take(&mut app.stop_queued));
        assert!(app.request_stop());
        app.pending_share = Some(false);
        assert!(!app.request_stop());
        assert!(!app.stop_queued);
    }

    #[test]
    fn stale_poll_cannot_clear_a_newer_action_or_error() {
        let mut app = Desktop {
            busy: true,
            refreshing: true,
            revision: 2,
            ..Default::default()
        };
        assert!(!app.finish(1, None, Err("stale")));
        assert!(app.refreshing && app.busy);
        assert!(app.finish(2, Some(Err("start failed")), Err("unavailable")));
        assert!(!app.finish(1, None, Err("stale")));
        assert_eq!(app.error, Some("unavailable"));
        assert_eq!(app.action_error, Some("start failed"));
        assert!(!app.busy && !app.refreshing);
    }
}
