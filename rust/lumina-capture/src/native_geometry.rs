//! Native absolute-input geometry, separate from captured pixel dimensions.
use lumina_core::control::DisplayInfo;
#[cfg(any(target_os = "macos", target_os = "linux", target_os = "windows"))]
use lumina_core::error::LuminaError;
use lumina_core::error::Result;

#[derive(Clone, Debug)]
pub struct NativeDisplay {
    pub info: DisplayInfo,
    pub identity: String,
    pub x: f64,
    pub y: f64,
    pub input_width: f64,
    pub input_height: f64,
}

/// Existing capture tokens never fall back to a reused catalog index.
pub fn selected_native_display<'a>(
    displays: &'a [NativeDisplay],
    identity: Option<&str>,
    index: usize,
) -> Option<&'a NativeDisplay> {
    match identity {
        Some(identity) => displays.iter().find(|display| display.identity == identity),
        None => displays.iter().find(|display| display.info.index == index),
    }
}

pub fn list_native_displays() -> Result<Vec<NativeDisplay>> {
    platform_displays()
}

#[cfg(target_os = "macos")]
fn platform_displays() -> Result<Vec<NativeDisplay>> {
    #[repr(C)]
    struct Point {
        x: f64,
        y: f64,
    }
    #[repr(C)]
    struct Size {
        width: f64,
        height: f64,
    }
    #[repr(C)]
    struct Rect {
        origin: Point,
        size: Size,
    }
    #[link(name = "CoreGraphics", kind = "framework")]
    unsafe extern "C" {
        fn CGDisplayBounds(display: u32) -> Rect;
    }
    let displays = scrap::quartz::Display::online()
        .map_err(|error| LuminaError::Capture(format!("quartz displays: {error:?}")))?;
    Ok(displays
        .into_iter()
        .enumerate()
        .map(|(index, display)| {
            // SAFETY: online display ID; repr(C) structures match 64-bit CGRect.
            let bounds = unsafe { CGDisplayBounds(display.id()) };
            NativeDisplay {
                info: DisplayInfo {
                    index,
                    name: crate::displays::display_name(index, display.id(), display.is_builtin()),
                    width: display.width() as u32,
                    height: display.height() as u32,
                    primary: display.is_primary(),
                },
                identity: format!("cgdisplay:{}", display.id()),
                x: bounds.origin.x,
                y: bounds.origin.y,
                input_width: bounds.size.width,
                input_height: bounds.size.height,
            }
        })
        .collect())
}

#[cfg(target_os = "linux")]
fn platform_displays() -> Result<Vec<NativeDisplay>> {
    if crate::backend::linux_session::session_from_env()
        == crate::backend::linux_session::LinuxSession::Wayland
    {
        // Portal selection is independent of the XWayland monitor catalog.
        // Until the portal supplies a verified output identity, leave native
        // geometry absent so input cannot target a different desktop output.
        return Ok(Vec::new());
    }
    use x11rb::CURRENT_TIME;
    use x11rb::connection::Connection;
    use x11rb::protocol::randr::ConnectionExt;
    let error = |error: &dyn std::fmt::Display| LuminaError::Capture(error.to_string());
    let (connection, screen) = x11rb::connect(None).map_err(|e| error(&e))?;
    let root = connection.setup().roots[screen].root;
    let monitors = connection
        .randr_get_monitors(root, true)
        .map_err(|e| error(&e))?
        .reply()
        .map_err(|e| error(&e))?;
    let mut result = Vec::new();
    // Match xcap's GetMonitors/output order, bypassing DPI-divided getters.
    for monitor in monitors.monitors {
        for output in monitor.outputs {
            let output_info = connection
                .randr_get_output_info(output, CURRENT_TIME)
                .map_err(|e| error(&e))?
                .reply()
                .map_err(|e| error(&e))?;
            let name = String::from_utf8_lossy(&output_info.name).into_owned();
            let width = u32::from(monitor.width);
            let height = u32::from(monitor.height);
            result.push(NativeDisplay {
                info: DisplayInfo {
                    index: result.len(),
                    name: name.clone(),
                    width,
                    height,
                    primary: monitor.primary,
                },
                identity: name,
                x: f64::from(monitor.x),
                y: f64::from(monitor.y),
                input_width: f64::from(width),
                input_height: f64::from(height),
            });
        }
    }
    Ok(result)
}

#[cfg(target_os = "windows")]
fn platform_displays() -> Result<Vec<NativeDisplay>> {
    use windows_sys::Win32::Graphics::Gdi::{
        DEVMODEW, ENUM_CURRENT_SETTINGS, EnumDisplaySettingsExW,
    };
    let displays =
        scrap::dxgi::Displays::new().map_err(|error| LuminaError::Capture(error.to_string()))?;
    displays
        .enumerate()
        .map(|(index, display)| {
            let name = String::from_utf16_lossy(display.name());
            let device: Vec<u16> = display.name().iter().copied().chain(Some(0)).collect();
            // SAFETY: zero-initializable DEVMODEW, correct size and nul-terminated name.
            let mut mode: DEVMODEW = unsafe { std::mem::zeroed() };
            mode.dmSize = std::mem::size_of::<DEVMODEW>() as u16;
            if unsafe {
                EnumDisplaySettingsExW(device.as_ptr(), ENUM_CURRENT_SETTINGS, &mut mode, 0)
            } == 0
            {
                return Err(LuminaError::Capture(format!(
                    "display geometry unavailable for {name}"
                )));
            }
            // SAFETY: display-settings query populates the display union arm.
            let origin = unsafe { mode.Anonymous1.Anonymous2.dmPosition };
            Ok(NativeDisplay {
                info: DisplayInfo {
                    index,
                    name: name.clone(),
                    width: display.width() as u32,
                    height: display.height() as u32,
                    primary: origin.x == 0 && origin.y == 0,
                },
                identity: name,
                x: f64::from(origin.x),
                y: f64::from(origin.y),
                input_width: f64::from(mode.dmPelsWidth),
                input_height: f64::from(mode.dmPelsHeight),
            })
        })
        .collect()
}

#[cfg(not(any(target_os = "macos", target_os = "linux", target_os = "windows")))]
fn platform_displays() -> Result<Vec<NativeDisplay>> {
    Ok(Vec::new())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn selected_native_token_reopens_same_display_after_index_reuse() {
        let output = |index, identity: &str| NativeDisplay {
            info: DisplayInfo {
                index,
                name: "Display".into(),
                width: 1920,
                height: 1080,
                primary: index == 0,
            },
            identity: identity.into(),
            x: 0.0,
            y: 0.0,
            input_width: 1920.0,
            input_height: 1080.0,
        };
        let original = [output(0, "selected"), output(1, "other")];
        let identity = selected_native_display(&original, None, 0)
            .unwrap()
            .identity
            .clone();
        let reordered = [output(0, "other"), output(1, "selected")];
        assert_eq!(
            selected_native_display(&reordered, Some(&identity), 0)
                .unwrap()
                .info
                .index,
            1
        );
        assert!(selected_native_display(&reordered[..1], Some(&identity), 0).is_none());
    }
}
