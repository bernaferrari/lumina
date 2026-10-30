//! Display discovery is independent of frame delivery and input injection.
//! Readers borrow one immutable catalog; compositor IO never runs on a reader.
use std::sync::{Arc, OnceLock};
use std::time::Duration;

use lumina_core::control::DisplayInfo;
use parking_lot::RwLock;
use serde_json::Value;

const REFRESH_INTERVAL: Duration = Duration::from_millis(250);
#[cfg(target_os = "linux")]
const MAX_IPC_BYTES: usize = 1_048_576;

#[derive(Default)]
pub(crate) struct Snapshot {
    pub displays: Vec<DisplayInfo>,
    pub monitors: Option<Value>,
    pub native: Vec<lumina_capture::native_geometry::NativeDisplay>,
}

#[derive(Default)]
pub(crate) struct Catalog {
    snapshot: RwLock<Arc<Snapshot>>,
}

impl Catalog {
    pub fn snapshot(&self) -> Arc<Snapshot> {
        self.snapshot.read().clone()
    }

    fn refresh_with(&self, load: impl FnOnce() -> Option<Snapshot>) {
        let Some(mut next) = load() else { return };
        // Discovery can wait on the compositor. Only commit its completed
        // result under the lock; readers keep the previous immutable snapshot.
        let mut current = self.snapshot.write();
        // A failed IPC query must not reset a known scale/origin to defaults.
        if next.monitors.is_none() {
            next.monitors = current.monitors.clone();
        }
        *current = Arc::new(next);
    }
}

fn load() -> Option<Snapshot> {
    #[cfg(feature = "e2e-test-hooks")]
    if let Some(display) = crate::e2e_hooks::synthetic_display() {
        return Some(Snapshot {
            displays: vec![display],
            monitors: None,
            native: Vec::new(),
        });
    }
    let native = if std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE").is_some() {
        Vec::new()
    } else {
        lumina_capture::native_geometry::list_native_displays().ok()?
    };
    let displays = if native.is_empty() {
        lumina_capture::list_displays().ok()?
    } else {
        native.iter().map(|display| display.info.clone()).collect()
    };
    Some(Snapshot {
        displays,
        monitors: hyprland_monitors(),
        native,
    })
}

fn global() -> &'static Arc<Catalog> {
    static CATALOG: OnceLock<Arc<Catalog>> = OnceLock::new();
    CATALOG.get_or_init(|| {
        let catalog = Arc::new(Catalog::default());
        // Called before admission: first input never pays discovery startup.
        catalog.refresh_with(load);
        let observer = Arc::downgrade(&catalog);
        if let Err(error) = std::thread::Builder::new()
            .name("lumina-output-metadata".into())
            .spawn(move || {
                loop {
                    std::thread::sleep(REFRESH_INTERVAL);
                    let Some(catalog) = observer.upgrade() else {
                        break;
                    };
                    catalog.refresh_with(load);
                }
            })
        {
            tracing::warn!(%error, "output metadata observer unavailable");
        }
        catalog
    })
}

pub(crate) fn prewarm() {
    let _ = global();
}

pub(crate) fn snapshot() -> Arc<Snapshot> {
    global().snapshot()
}

/// Cached desktop union in native input units; no display IO on the owner.
#[cfg_attr(not(target_os = "linux"), allow(dead_code))]
pub(crate) fn native_desktop_bounds() -> Option<(i32, i32, u32, u32)> {
    desktop_bounds(&snapshot().native)
}

fn desktop_bounds(
    displays: &[lumina_capture::native_geometry::NativeDisplay],
) -> Option<(i32, i32, u32, u32)> {
    let mut left = f64::INFINITY;
    let mut top = f64::INFINITY;
    let mut right = f64::NEG_INFINITY;
    let mut bottom = f64::NEG_INFINITY;
    for display in displays {
        if !display.x.is_finite()
            || !display.y.is_finite()
            || !display.input_width.is_finite()
            || !display.input_height.is_finite()
            || display.input_width <= 0.0
            || display.input_height <= 0.0
        {
            return None;
        }
        left = left.min(display.x);
        top = top.min(display.y);
        right = right.max(display.x + display.input_width);
        bottom = bottom.max(display.y + display.input_height);
    }
    let left = left.floor();
    let top = top.floor();
    let width = right.ceil() - left;
    let height = bottom.ceil() - top;
    if left < i32::MIN as f64
        || top < i32::MIN as f64
        || right > i32::MAX as f64
        || bottom > i32::MAX as f64
        || width < 1.0
        || height < 1.0
        || !width.is_finite()
        || !height.is_finite()
    {
        return None;
    }
    Some((
        left.floor() as i32,
        top.floor() as i32,
        width.ceil() as u32,
        height.ceil() as u32,
    ))
}

#[cfg(target_os = "linux")]
fn hyprland_monitors() -> Option<Value> {
    use std::io::{Read, Write};
    use std::os::unix::net::UnixStream;
    use std::path::PathBuf;

    let socket = PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR")?)
        .join("hypr")
        .join(std::env::var_os("HYPRLAND_INSTANCE_SIGNATURE")?)
        .join(".socket.sock");
    let mut stream = UnixStream::connect(socket).ok()?;
    stream
        .set_read_timeout(Some(Duration::from_millis(150)))
        .ok()?;
    stream
        .set_write_timeout(Some(Duration::from_millis(150)))
        .ok()?;
    stream.write_all(b"j/monitors").ok()?;
    let mut bytes = Vec::new();
    let mut chunk = [0u8; 16 * 1024];
    loop {
        if bytes.len() >= MAX_IPC_BYTES {
            return None;
        }
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(count) => bytes.extend_from_slice(&chunk[..count]),
            Err(error)
                if matches!(
                    error.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                break;
            }
            Err(_) => return None,
        }
    }
    serde_json::from_slice(&bytes).ok()
}

#[cfg(not(target_os = "linux"))]
fn hyprland_monitors() -> Option<Value> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::output_mapping::{MappingState, publish_capture_frame_from};
    use std::sync::{Mutex, mpsc};

    fn metadata(x: i32, scale: f64) -> Snapshot {
        Snapshot {
            displays: vec![DisplayInfo {
                index: 0,
                name: "DP-1".into(),
                width: 1920,
                height: 1080,
                primary: true,
            }],
            native: Vec::new(),
            monitors: Some(serde_json::json!([{
                "name": "DP-1", "x": x, "y": 0, "width": 1920, "height": 1080,
                "scale": scale, "transform": 0,
            }])),
        }
    }

    #[test]
    fn capture_and_pointer_mapping_continue_while_discovery_waits() {
        let catalog = Arc::new(Catalog::default());
        catalog.refresh_with(|| Some(metadata(-1920, 1.0)));
        let state = Arc::new(Mutex::new(MappingState::default()));
        let initial =
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .unwrap();
        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();
        let refresh_catalog = catalog.clone();
        let refresh = std::thread::spawn(move || {
            refresh_catalog.refresh_with(|| {
                entered_tx.send(()).unwrap();
                release_rx.recv().unwrap();
                Some(metadata(-1920, 1.0))
            });
        });
        entered_rx.recv_timeout(Duration::from_secs(2)).unwrap();
        let (read_tx, read_rx) = mpsc::channel();
        let reader = std::thread::spawn(move || {
            let mapping = publish_capture_frame_from(
                &state,
                &catalog.snapshot(),
                Some("DP-1"),
                0,
                1920,
                1080,
            )
            .unwrap();
            let pointer = mapping
                .reference_to_input(1440.0, 540.0, 1920.0, 1080.0, None)
                .unwrap();
            read_tx.send((mapping, pointer)).unwrap();
        });
        let responsive = read_rx.recv_timeout(Duration::from_millis(100)).ok();
        // Always release IO before asserting, including the old blocking path.
        release_tx.send(()).unwrap();
        refresh.join().unwrap();
        reader.join().unwrap();
        let (mapping, pointer) =
            responsive.expect("frame and input mapping waited for display discovery");
        assert_eq!(mapping.generation, initial.generation);
        assert_eq!((pointer.x, pointer.y), (1440, 540));
    }

    #[test]
    fn refreshed_geometry_advances_generation_but_failed_discovery_retains_it() {
        let catalog = Catalog::default();
        let state = Mutex::new(MappingState::default());
        catalog.refresh_with(|| Some(metadata(-1920, 1.0)));
        let old =
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .unwrap();
        catalog.refresh_with(|| None);
        let retained =
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .unwrap();
        assert_eq!(old.generation, retained.generation);
        let immutable_old = catalog.snapshot();
        catalog.refresh_with(|| {
            let mut result = metadata(-1920, 1.0);
            result.monitors = None;
            Some(result)
        });
        let ipc_failed =
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .unwrap();
        assert_eq!(ipc_failed.generation, old.generation);
        catalog.refresh_with(|| Some(metadata(400, 1.5)));
        let new =
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .unwrap();
        assert!(new.generation > old.generation);
        let point = new
            .reference_to_input(1440.0, 540.0, 1920.0, 1080.0, None)
            .unwrap();
        assert_eq!((point.x, point.y), (960, 360));
        assert!(
            new.reference_to_input(10.0, 10.0, 1920.0, 1080.0, Some(old.generation))
                .is_err()
        );
        let preserved = publish_capture_frame_from(
            &Mutex::new(MappingState::default()),
            &immutable_old,
            Some("DP-1"),
            0,
            1920,
            1080,
        )
        .unwrap();
        assert_eq!(preserved.display_size(), (1920, 1080));
        catalog.refresh_with(|| Some(Snapshot::default()));
        assert!(
            publish_capture_frame_from(&state, &catalog.snapshot(), Some("DP-1"), 0, 1920, 1080)
                .is_none()
        );
    }
    #[test]
    fn capture_identity_never_inherits_a_reused_or_reordered_catalog_index() {
        let state = Mutex::new(MappingState::default());
        let mut catalog = metadata(0, 1.0);
        let selected = catalog.displays[0].clone();
        catalog.displays[0].name = "HDMI-A-1".into();
        catalog.monitors =
            Some(serde_json::json!([{"name":"HDMI-A-1","x":0,"y":0,"width":1920,"height":1080}]));
        assert!(
            publish_capture_frame_from(&state, &catalog, Some("DP-1"), 0, 1920, 1080).is_none()
        );
        catalog.displays.push(DisplayInfo {
            index: 1,
            ..selected
        });
        catalog
            .monitors
            .as_mut()
            .unwrap()
            .as_array_mut()
            .unwrap()
            .push(serde_json::json!({"name":"DP-1","x":-1920,"y":0,"width":1920,"height":1080}));
        let mapping =
            publish_capture_frame_from(&state, &catalog, Some("DP-1"), 0, 1920, 1080).unwrap();
        assert_eq!(mapping.identity.as_str(), "name:DP-1");
        let point = mapping.stream_to_input(960.0, 540.0, None).unwrap();
        assert_eq!(point.desktop_x, -960);
    }
    fn native_display(
        index: usize,
        id: &str,
        name: &str,
        x: f64,
        y: f64,
        capture: (u32, u32),
        input: (f64, f64),
    ) -> lumina_capture::native_geometry::NativeDisplay {
        lumina_capture::native_geometry::NativeDisplay {
            info: DisplayInfo {
                index,
                name: name.into(),
                width: capture.0,
                height: capture.1,
                primary: index == 0,
            },
            identity: id.into(),
            x,
            y,
            input_width: input.0,
            input_height: input.1,
        }
    }

    #[test]
    fn native_selected_retina_output_maps_capture_pixels_to_desktop_points() {
        let output = native_display(
            1,
            "cgdisplay:42",
            "External",
            -1440.0,
            -100.0,
            (2880, 1800),
            (1440.0, 900.0),
        );
        let catalog = Snapshot {
            displays: vec![output.info.clone()],
            native: vec![output],
            monitors: None,
        };
        let mapping = publish_capture_frame_from(
            &Mutex::new(MappingState::default()),
            &catalog,
            Some("External"),
            1,
            2880,
            1800,
        )
        .unwrap();
        let point = mapping.stream_to_input(1440.0, 900.0, None).unwrap();
        assert_eq!((point.desktop_x, point.desktop_y), (-720, 350));
        assert_eq!(
            (point.x, point.y, point.width, point.height),
            (720, 450, 1440, 900)
        );
        assert_eq!(mapping.identity.as_str(), "name:cgdisplay:42");
    }

    #[test]
    fn native_x11_input_uses_root_pixels_and_negative_selected_origin() {
        let output = native_display(
            1,
            "DP-2",
            "DP-2",
            -2560.0,
            120.0,
            (2560, 1440),
            (2560.0, 1440.0),
        );
        let catalog = Snapshot {
            displays: vec![output.info.clone()],
            native: vec![output],
            monitors: None,
        };
        let mapping = publish_capture_frame_from(
            &Mutex::new(MappingState::default()),
            &catalog,
            Some("DP-2"),
            1,
            1280,
            720,
        )
        .unwrap();
        let point = mapping
            .reference_to_input(640.0, 360.0, 1280.0, 720.0, None)
            .unwrap();
        assert_eq!((point.desktop_x, point.desktop_y), (-1280, 840));
        assert_eq!((point.width, point.height), (2560, 1440));
    }

    #[test]
    fn native_capture_token_survives_reordering_with_duplicate_friendly_names() {
        let left = native_display(
            0,
            "cgdisplay:41",
            "Display",
            -1440.0,
            0.0,
            (2880, 1800),
            (1440.0, 900.0),
        );
        let right = native_display(
            1,
            "cgdisplay:42",
            "Display",
            0.0,
            0.0,
            (2880, 1800),
            (1440.0, 900.0),
        );
        let catalog = Snapshot {
            displays: vec![right.info.clone(), left.info.clone()],
            native: vec![right, left],
            monitors: None,
        };
        let mapping = publish_capture_frame_from(
            &Mutex::new(MappingState::default()),
            &catalog,
            Some("cgdisplay:41"),
            0,
            2880,
            1800,
        )
        .unwrap();
        assert_eq!(
            mapping
                .stream_to_input(1440.0, 900.0, None)
                .unwrap()
                .desktop_x,
            -720
        );
        assert!(
            publish_capture_frame_from(
                &Mutex::new(MappingState::default()),
                &catalog,
                Some("cgdisplay:removed"),
                0,
                2880,
                1800
            )
            .is_none()
        );
    }

    #[test]
    fn native_desktop_union_includes_negative_origins_and_mixed_extents() {
        let left = native_display(
            0,
            "left",
            "left",
            -1440.0,
            -100.0,
            (2880, 1800),
            (1440.0, 900.0),
        );
        let right = native_display(
            1,
            "right",
            "right",
            0.0,
            0.0,
            (1920, 1080),
            (1920.0, 1080.0),
        );
        assert_eq!(
            desktop_bounds(&[left, right]),
            Some((-1440, -100, 3360, 1180))
        );
        assert_eq!(desktop_bounds(&[]), None);
    }
    #[test]
    fn unverified_portal_output_has_no_native_input_mapping() {
        let catalog = Snapshot {
            displays: vec![DisplayInfo {
                index: 0,
                name: "Portal source".into(),
                width: 1920,
                height: 1080,
                primary: true,
            }],
            native: Vec::new(),
            monitors: None,
        };
        assert!(
            publish_capture_frame_from(
                &Mutex::new(MappingState::default()),
                &catalog,
                Some("Portal source"),
                0,
                1920,
                1080
            )
            .is_none()
        );
    }
}
