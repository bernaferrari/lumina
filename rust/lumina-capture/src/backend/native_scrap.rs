//! Open the native handle carrying the selected identity, rather than pairing
//! the opaque scrap Display index with a separate metadata enumeration.
use crate::native_geometry::NativeDisplay;
use std::io;

pub(super) struct NativeScrap {
    pub identity: String,
    pub width: u32,
    pub height: u32,
    #[cfg(target_os = "macos")]
    _stream: scrap::quartz::Capturer,
    #[cfg(target_os = "macos")]
    display: scrap::quartz::Display,
    #[cfg(target_os = "macos")]
    last_display_check: std::time::Instant,
    #[cfg(target_os = "macos")]
    latest: std::sync::Arc<std::sync::Mutex<Option<Vec<u8>>>>,
    #[cfg(target_os = "windows")]
    capturer: scrap::dxgi::Capturer,
    #[cfg(target_os = "linux")]
    capturer: scrap::x11::Capturer,
    #[cfg(target_os = "linux")]
    geometry: NativeDisplay,
}
fn unavailable() -> io::Error {
    io::Error::new(
        io::ErrorKind::NotFound,
        "selected native capture source is unavailable",
    )
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
fn source_for_identity<T>(
    sources: impl IntoIterator<Item = T>,
    requested: &str,
    identify: impl Fn(&T) -> String,
) -> io::Result<T> {
    let mut matching = sources
        .into_iter()
        .filter(|source| identify(source) == requested);
    let source = matching.next().ok_or_else(unavailable)?;
    if matching.next().is_some() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "native capture source identity is ambiguous",
        ));
    }
    Ok(source)
}

#[cfg(any(target_os = "linux", test))]
fn capture_rectangle(selected: &NativeDisplay) -> io::Result<(i16, i16, u16, u16)> {
    if !selected.x.is_finite()
        || !selected.y.is_finite()
        || selected.x.fract() != 0.0
        || selected.y.fract() != 0.0
        || selected.info.width == 0
        || selected.info.height == 0
    {
        return Err(unavailable());
    }
    Ok((
        i16::try_from(selected.x as i32).map_err(|_| unavailable())?,
        i16::try_from(selected.y as i32).map_err(|_| unavailable())?,
        u16::try_from(selected.info.width).map_err(|_| unavailable())?,
        u16::try_from(selected.info.height).map_err(|_| unavailable())?,
    ))
}

impl NativeScrap {
    #[cfg(target_os = "macos")]
    pub fn open(selected: &NativeDisplay, show_cursor: bool) -> io::Result<Self> {
        let displays = scrap::quartz::Display::online().map_err(|_| unavailable())?;
        let display = source_for_identity(displays, &selected.identity, |display| {
            format!("cgdisplay:{}", display.id())
        })?;
        let identity = format!("cgdisplay:{}", display.id());
        let width = u32::try_from(display.width()).map_err(|_| unavailable())?;
        let height = u32::try_from(display.height()).map_err(|_| unavailable())?;
        let latest = std::sync::Arc::new(std::sync::Mutex::new(None));
        let pending = latest.clone();
        let stream = scrap::quartz::Capturer::new(
            display,
            width as usize,
            height as usize,
            scrap::quartz::PixelFormat::Argb8888,
            scrap::quartz::Config {
                cursor: show_cursor,
                ..Default::default()
            },
            move |frame| {
                // Quartz owns this surface on its callback queue. Copy while
                // it is valid and pass only owned pixels across threads.
                let pixels = frame.to_vec();
                if let Ok(mut latest) = pending.lock() {
                    *latest = Some(pixels);
                }
            },
        )
        .map_err(|_| io::Error::other("selected Quartz capture stream could not start"))?;
        Ok(Self {
            identity,
            width,
            height,
            _stream: stream,
            display,
            last_display_check: std::time::Instant::now(),
            latest,
        })
    }

    #[cfg(target_os = "windows")]
    pub fn open(selected: &NativeDisplay, _show_cursor: bool) -> io::Result<Self> {
        let display = source_for_identity(
            scrap::dxgi::Displays::new()?,
            &selected.identity,
            |display| String::from_utf16_lossy(display.name()),
        )?;
        let identity = String::from_utf16_lossy(display.name());
        let width = u32::try_from(display.width()).map_err(|_| unavailable())?;
        let height = u32::try_from(display.height()).map_err(|_| unavailable())?;
        let capturer = scrap::dxgi::Capturer::new(&display)?;
        Ok(Self {
            identity,
            width,
            height,
            capturer,
        })
    }

    #[cfg(target_os = "linux")]
    pub fn open(selected: &NativeDisplay, _show_cursor: bool) -> io::Result<Self> {
        use x11rb::connection::Connection;
        // A cloned RandR monitor can have several output IDs. Capture its
        // verified root rectangle directly, independent of enumeration order.
        let (connection, screen) = x11rb::connect(None).map_err(io::Error::other)?;
        let root = connection.setup().roots[screen].root;
        let server = std::rc::Rc::new(scrap::x11::Server::default().map_err(|_| unavailable())?);
        if usize::try_from(server.screenp()).ok() != Some(screen) {
            return Err(unavailable());
        }
        let (x, y, w, h) = capture_rectangle(selected)?;
        let rect = scrap::x11::Rect { x, y, w, h };
        // SAFETY: server and root belong to the same DISPLAY/screen; rect is
        // the selected output geometry from RandR, with checked field bounds.
        let display =
            unsafe { scrap::x11::Display::new(server, selected.info.primary, rect, root) };
        let capturer = scrap::x11::Capturer::new(display)?;
        Ok(Self {
            identity: selected.identity.clone(),
            width: selected.info.width,
            height: selected.info.height,
            capturer,
            geometry: selected.clone(),
        })
    }

    pub fn frame_bytes(&mut self) -> io::Result<Vec<u8>> {
        // Quartz emits no new pixels on an idle screen. Do not let the cached
        // frame outlive a disconnected display or changed capture geometry.
        #[cfg(target_os = "macos")]
        if self.last_display_check.elapsed() >= std::time::Duration::from_millis(500) {
            if !self.display.is_online()
                || !self.display.is_active()
                || self.display.width() != self.width as usize
                || self.display.height() != self.height as usize
            {
                return Err(unavailable());
            }
            self.last_display_check = std::time::Instant::now();
        }
        #[cfg(target_os = "macos")]
        return self
            .latest
            .lock()
            .map_err(|_| io::Error::other("Quartz frame slot unavailable"))?
            .take()
            .ok_or_else(|| io::ErrorKind::WouldBlock.into());
        #[cfg(target_os = "windows")]
        return self.capturer.frame(0).map(<[u8]>::to_vec).map_err(|error| {
            if error.kind() == io::ErrorKind::TimedOut {
                io::ErrorKind::WouldBlock.into()
            } else {
                error
            }
        });
        #[cfg(target_os = "linux")]
        {
            let outputs =
                crate::native_geometry::list_native_displays().map_err(io::Error::other)?;
            let current = outputs
                .iter()
                .find(|output| output.identity == self.identity)
                .ok_or_else(unavailable)?;
            if current.x != self.geometry.x
                || current.y != self.geometry.y
                || current.info.width != self.width
                || current.info.height != self.height
            {
                return Err(io::Error::new(
                    io::ErrorKind::NotFound,
                    "selected X11 output geometry changed; reopen capture",
                ));
            }
            Ok(self.capturer.frame().to_vec())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn native_handles_match_identity_after_reorder_and_reject_same_size_replacements() {
        #[derive(Debug, PartialEq)]
        struct Source {
            id: &'static str,
            width: u32,
        }
        let selected = source_for_identity(
            [
                Source {
                    id: "replacement",
                    width: 2880,
                },
                Source {
                    id: "selected",
                    width: 2880,
                },
            ],
            "selected",
            |source| source.id.into(),
        )
        .unwrap();
        assert_eq!(selected.id, "selected");
        assert!(
            source_for_identity(
                [Source {
                    id: "replacement",
                    width: 2880
                }],
                "selected",
                |source| source.id.into()
            )
            .is_err()
        );
        assert!(
            source_for_identity(
                [
                    Source {
                        id: "selected",
                        width: 2880
                    },
                    Source {
                        id: "selected",
                        width: 2880
                    }
                ],
                "selected",
                |source| source.id.into()
            )
            .is_err()
        );
    }
    #[test]
    fn cloned_x11_outputs_capture_their_rectangle_instead_of_monitor_array_index() {
        use lumina_core::control::DisplayInfo;
        let display = |index, identity: &str, x| NativeDisplay {
            info: DisplayInfo {
                index,
                name: identity.into(),
                width: 1920,
                height: 1080,
                primary: index == 0,
            },
            identity: identity.into(),
            x,
            y: 0.0,
            input_width: 1920.0,
            input_height: 1080.0,
        };
        let outputs = [
            display(0, "clone-a", 0.0),
            display(1, "clone-b", 0.0),
            display(2, "other", 1920.0),
        ];
        let selected =
            crate::native_geometry::selected_native_display(&outputs, Some("clone-b"), 1).unwrap();
        // scrap monitor index 1 would be the unrelated rectangle at x=1920.
        assert_eq!(capture_rectangle(selected).unwrap(), (0, 0, 1920, 1080));
        assert_ne!(
            capture_rectangle(selected).unwrap(),
            capture_rectangle(&outputs[2]).unwrap()
        );
    }
}
