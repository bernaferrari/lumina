//! Omarchy home for Lumina. All host I/O runs outside the rendering thread.
mod host;

use host::{Action, Device, Snapshot};
use omarchy_gpui::gpui::{prelude::*, *};
use omarchy_gpui::ui::{
    Button, ConfirmDialog, Heading, HeadingLevel, ListRow, Pane, Toggle, paragraph, section_header,
};
use omarchy_gpui::{Paint, gpui_platform};
use std::time::Duration;

const INITIAL_SIZE: (f32, f32) = (480., 380.);

#[derive(Default)]
struct Desktop {
    snapshot: Option<Snapshot>,
    viewer_installed: bool,
    error: Option<&'static str>,
    action_error: Option<&'static str>,
    busy: bool,
    pending_share: Option<bool>,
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

    fn refresh(&mut self, action: Option<Action>, cx: &mut Context<Self>) {
        // A user action can interrupt a slow poll. Its earlier response must
        // never overwrite the result of starting, stopping or revoking.
        if self.busy || (self.refreshing && action.is_none()) {
            return;
        }
        self.revision += 1;
        let revision = self.revision;
        self.refreshing = true;
        self.busy = action.is_some();
        self.pending_share = match &action {
            Some(Action::Share(on)) => Some(*on),
            _ => None,
        };
        if self.busy {
            self.action_error = None;
            cx.notify();
        }
        let work = cx.background_spawn(async move {
            let result = action.map(host::perform);
            (result, host::read())
        });
        cx.spawn(async move |this, cx| {
            let (action, data) = work.await;
            let _ = this.update(cx, |app, cx| {
                if app.finish(revision, action, data) {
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
        let width = (f32::from(window.viewport_size().width) - pad * 2.).max(1.);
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
            .p(px(pad))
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
        let mut heading = Heading::new("Lumina")
            .level(HeadingLevel::Heading)
            .subtitle(if self.busy {
                "Updating…"
            } else {
                "Remote desktop"
            });
        if self.viewer_installed {
            heading = heading.trailing(Self::action("Open viewer", Action::Viewer, cx));
        }
        page = page.child(heading);
        if let Some(message) = self.action_error {
            page = page.child(paragraph(&t, message, body, t.urgent()));
        }
        let Some(snapshot) = &self.snapshot else {
            return page.child(paragraph(
                &t,
                self.error.unwrap_or("Checking sharing status…"),
                body,
                t.dim(),
            ));
        };
        let status = &snapshot.status;
        let active = status.running || status.service_active;
        let mut host = Pane::new().bordered(true).width(width).child(
            Toggle::new("Share this computer")
                .checked(self.pending_share.unwrap_or(active))
                .description(match self.pending_share {
                    Some(true) => "Starting sharing…".to_owned(),
                    Some(false) => "Stopping sharing…".to_owned(),
                    None => status.summary(),
                })
                .on_toggle(cx.listener(|app, on: &bool, _, cx| {
                    app.refresh(Some(Action::Share(*on)), cx);
                })),
        );
        if status.running {
            let reachability = match (status.nearby_enabled, status.nearby_ready) {
                (false, _) => "Hidden from nearby devices",
                (true, false) => "Nearby discovery is starting",
                (true, true) => "Visible to nearby devices",
            };
            let label = if status.asking_count > 0 {
                "Review request"
            } else {
                "Pair a device"
            };
            host = host.child(
                div()
                    .flex()
                    .flex_wrap()
                    .items_center()
                    .justify_between()
                    .gap(px(gap))
                    .child(paragraph(&t, reachability, body, t.dim()))
                    .child(Self::action(label, Action::Panel, cx).selected(true)),
            );
        }
        page = page.child(host);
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
                .bordered(true)
                .on_click(cx.listener(move |app, _, _, cx| {
                    if !app.busy {
                        app.forget_selected = false;
                        app.confirming = Some(selected.clone());
                        cx.notify();
                    }
                }));
            page = page.child(
                ListRow::new(device.label())
                    .id(SharedString::from(format!("device-{}", device.id)))
                    .subtitle(detail)
                    .width(width)
                    .trailing(forget),
            );
        }
        page
    }
}

fn main() {
    #[cfg(feature = "snap")]
    if omarchy_gpui::snap::from_args(INITIAL_SIZE, |_, _| Desktop {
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
    }) {
        return;
    }
    gpui_platform::application().run(|cx| {
        omarchy_gpui::init(cx);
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
