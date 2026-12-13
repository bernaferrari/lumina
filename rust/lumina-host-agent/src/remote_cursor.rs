//! One latest cursor snapshot shared by authenticated, negotiated viewers.
use lumina_core::remote_cursor::RemoteCursorUpdate;
use std::sync::{Arc, OnceLock};
use tokio::sync::watch;
static PRESENTATION: OnceLock<Option<&'static str>> = OnceLock::new();

pub(crate) fn configure(args: &mut crate::cli::Args) {
    normalize_mode(args);

    let _ = PRESENTATION.set(configured_presentation(args, embedded_capture_qualified()));
}

fn normalize_mode(args: &mut crate::cli::Args) {
    // The metadata producer only runs on Linux. Both macOS screen backends
    // can put the pointer into the captured image instead.
    if cfg!(target_os = "macos") && args.cursor_mode == crate::cli::CursorMode::Local {
        args.cursor_mode = crate::cli::CursorMode::Embedded;
    }
}

fn configured_presentation(args: &crate::cli::Args, embeds_cursor: bool) -> Option<&'static str> {
    if args.companion_only || !matches!(args.source, crate::cli::Source::Screen) {
        None
    } else {
        match args.cursor_mode {
            crate::cli::CursorMode::Embedded if embeds_cursor => Some("embedded"),
            crate::cli::CursorMode::Embedded => None,
            crate::cli::CursorMode::Local => Some("metadata"),
        }
    }
}

/// Qualify the selected routing path, not just the operator's requested mode.
/// Keep Linux detection identical to lumina-capture/backend/linux_session.rs:
/// that route exclusively opens WlrBackend and refuses X11 fallback.
/// On macOS both ScreenCaptureKit and Quartz honor show_cursor.
fn embedded_capture_qualified() -> bool {
    #[cfg(target_os = "linux")]
    {
        let signature = std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE");
        let desktop = std::env::var("XDG_CURRENT_DESKTOP").ok();
        hyprland_capture_qualified(signature.as_deref(), desktop.as_deref())
    }
    #[cfg(not(target_os = "linux"))]
    {
        cfg!(target_os = "macos")
    }
}

#[cfg(any(target_os = "linux", test))]
fn hyprland_capture_qualified(signature: Option<&std::ffi::OsStr>, desktop: Option<&str>) -> bool {
    signature.is_some_and(|value| !value.is_empty())
        || desktop.is_some_and(|value| {
            value
                .split(':')
                .any(|name| name.eq_ignore_ascii_case("hyprland"))
        })
}

pub(crate) fn presentation() -> Option<&'static str> {
    PRESENTATION.get().copied().flatten()
}

static CURSOR: OnceLock<watch::Sender<Option<RemoteCursorUpdate>>> = OnceLock::new();
pub fn receiver() -> Option<watch::Receiver<Option<RemoteCursorUpdate>>> {
    // Offered whenever pointer streaming runs, not only if an image happens to be ready at
    // the moment a viewer connects: an idle mouse has no image yet, and the session would
    // otherwise never receive the pointer. Until one arrives, viewers get a reset.
    CURSOR.get().map(watch::Sender::subscribe)
}
pub fn start(display: Arc<crate::display_selection::DisplaySelection>) {
    #[cfg(target_os = "linux")]
    {
        let (sender, _) = watch::channel(None);
        if CURSOR.set(sender.clone()).is_err() {
            return;
        }
        std::thread::spawn(move || {
            loop {
                let request = display.request();
                let Some(output) = display.current_output() else {
                    sender.send_replace(None);
                    std::thread::sleep(std::time::Duration::from_millis(250));
                    continue;
                };
                match lumina_capture::cursor::CursorCapture::for_output(output.index, &output.name)
                {
                    Ok(mut capture) => {
                        tracing::info!("cursor metadata capture uses CPU shared memory");
                        while display.request().generation == request.generation
                            && display.current_output().is_some_and(|current| {
                                current.index == output.index && current.name == output.name
                            })
                        {
                            match capture.poll() {
                                Ok(Some(update)) => {
                                    if sender.borrow().is_none() {
                                        tracing::info!(
                                            width = update.shape.as_ref().map(|shape| shape.width),
                                            height =
                                                update.shape.as_ref().map(|shape| shape.height),
                                            "cursor metadata: first pointer image"
                                        );
                                    }
                                    sender.send_replace(Some(update));
                                }
                                Ok(None) => (),
                                Err(error) => {
                                    tracing::warn!("cursor metadata stopped: {error}");
                                    break;
                                }
                            }
                            std::thread::sleep(std::time::Duration::from_millis(16));
                        }
                    }
                    Err(error) => tracing::info!("cursor metadata unavailable: {error}"),
                }
                sender.send_replace(None);
                std::thread::sleep(std::time::Duration::from_secs(2));
            }
        });
    }
    #[cfg(not(target_os = "linux"))]
    let _ = display;
}

#[cfg(test)]
mod presentation_tests {
    use super::*;
    use clap::Parser;

    #[test]
    fn backend_qualification_matches_exclusive_hyprland_routing() {
        use std::ffi::OsStr;
        assert!(hyprland_capture_qualified(
            Some(OsStr::new("instance")),
            None
        ));
        assert!(hyprland_capture_qualified(None, Some("GNOME:Hyprland")));
        assert!(!hyprland_capture_qualified(
            Some(OsStr::new("")),
            Some("GNOME")
        ));
        assert!(!hyprland_capture_qualified(None, Some("KDE")));
        assert!(!hyprland_capture_qualified(None, Some("X-Cinnamon")));
        assert!(!hyprland_capture_qualified(None, None));
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn macos_falls_back_to_visible_cursor_pixels() {
        let mut args =
            crate::cli::Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "local"])
                .unwrap();
        normalize_mode(&mut args);
        assert_eq!(args.cursor_mode, crate::cli::CursorMode::Embedded);
        assert_eq!(
            configured_presentation(&args, embedded_capture_qualified()),
            Some("embedded")
        );
    }

    #[test]
    fn only_explicit_screen_capture_configuration_declares_embedded_pixels() {
        let embedded =
            crate::cli::Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "embedded"])
                .unwrap();
        assert_eq!(configured_presentation(&embedded, true), Some("embedded"));
        assert_eq!(
            configured_presentation(&embedded, false),
            None,
            "a requested mode must not hide the viewer cursor on an unverified backend"
        );
        let local =
            crate::cli::Args::try_parse_from(["lumina-host-agent", "--cursor-mode", "local"])
                .unwrap();
        assert_eq!(configured_presentation(&local, true), Some("metadata"));
        let companion =
            crate::cli::Args::try_parse_from(["lumina-host-agent", "--companion-only"]).unwrap();
        assert_eq!(configured_presentation(&companion, true), None);
    }
}
