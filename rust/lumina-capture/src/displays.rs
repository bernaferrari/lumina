use lumina_core::control::DisplayInfo;
#[cfg(not(any(
    target_os = "android",
    target_os = "ios",
    target_os = "macos",
    target_os = "windows"
)))]
use lumina_core::error::LuminaError;
use lumina_core::error::Result;

#[cfg(target_os = "macos")]
mod macos_name {
    use std::ffi::CStr;
    use std::os::raw::c_char;

    extern "C" {
        fn lumina_cg_display_copy_name(display_id: u32) -> *mut c_char;
        fn lumina_cg_display_free_name(name: *mut c_char);
    }

    pub fn copy_name(display_id: u32) -> Option<String> {
        // SAFETY: FFI returns malloc'd UTF-8 or null.
        let ptr = unsafe { lumina_cg_display_copy_name(display_id) };
        if ptr.is_null() {
            return None;
        }
        let name = unsafe { CStr::from_ptr(ptr) }
            .to_string_lossy()
            .into_owned();
        unsafe { lumina_cg_display_free_name(ptr) };
        if name.is_empty() {
            None
        } else {
            Some(name)
        }
    }
}

pub fn list_displays() -> Result<Vec<DisplayInfo>> {
    #[cfg(any(target_os = "macos", target_os = "windows"))]
    return crate::native_geometry::list_native_displays()
        .map(|displays| displays.into_iter().map(|display| display.info).collect());

    #[cfg(target_os = "linux")]
    {
        if crate::backend::linux_session::is_hyprland_session() {
            return crate::backend::wlr::list_displays();
        }
        if crate::backend::linux_session::session_from_env()
            == crate::backend::linux_session::LinuxSession::X11
        {
            return crate::native_geometry::list_native_displays()
                .map(|displays| displays.into_iter().map(|display| display.info).collect());
        }
        match xcap::Monitor::all() {
            Ok(monitors) => {
                return Ok(monitors
                    .into_iter()
                    .enumerate()
                    .map(|(index, monitor)| {
                        let width = monitor.width().unwrap_or(1920);
                        let height = monitor.height().unwrap_or(1080);
                        let name = monitor
                            .friendly_name()
                            .or_else(|_| monitor.name())
                            .unwrap_or_else(|_| format!("Display {}", index + 1));
                        DisplayInfo {
                            index,
                            width,
                            height,
                            name,
                            primary: monitor.is_primary().unwrap_or(index == 0),
                        }
                    })
                    .collect())
            }
            Err(error)
                if crate::backend::linux_session::session_from_env()
                    == crate::backend::linux_session::LinuxSession::Wayland =>
            {
                return Err(LuminaError::Capture(error.to_string()));
            }
            Err(_) => {}
        }
    }

    #[cfg(not(any(
        target_os = "android",
        target_os = "ios",
        target_os = "macos",
        target_os = "windows"
    )))]
    {
        use scrap::Display;

        let displays = Display::all().map_err(|error| LuminaError::Capture(error.to_string()))?;
        #[cfg(target_os = "macos")]
        let quartz_displays = scrap::quartz::Display::online()
            .map_err(|error| LuminaError::Capture(format!("quartz displays: {error:?}")))?;
        #[cfg(target_os = "macos")]
        let primary_id = scrap::quartz::Display::primary().id();

        Ok(displays
            .into_iter()
            .enumerate()
            .map(|(index, display)| {
                let width = u32::try_from(display.width()).unwrap_or(u32::MAX);
                let height = u32::try_from(display.height()).unwrap_or(u32::MAX);
                #[cfg(target_os = "macos")]
                let (display_id, builtin) = quartz_displays
                    .get(index)
                    .map(|value| (value.id(), value.is_builtin()))
                    .unwrap_or((0, false));
                #[cfg(not(target_os = "macos"))]
                let (display_id, builtin) = (0u32, false);
                let name = display_name(index, display_id, builtin);
                DisplayInfo {
                    index,
                    width,
                    height,
                    name,
                    #[cfg(target_os = "macos")]
                    primary: display_id == primary_id,
                    #[cfg(not(target_os = "macos"))]
                    primary: index == 0,
                }
            })
            .collect())
    }

    #[cfg(target_os = "android")]
    {
        Ok(vec![DisplayInfo {
            index: 0,
            width: 1080,
            height: 1920,
            name: "Screen".into(),
            primary: true,
        }])
    }

    #[cfg(target_os = "ios")]
    {
        // iOS shares its screen through the platform host path; there are no
        // scrap-enumerable external displays to report.
        Ok(Vec::new())
    }
}

#[cfg(not(any(target_os = "android", target_os = "ios")))]
pub(crate) fn display_name(index: usize, display_id: u32, builtin: bool) -> String {
    #[cfg(target_os = "macos")]
    {
        if let Some(name) = macos_name::copy_name(display_id) {
            return name;
        }
        if builtin {
            return "Built-in Display".into();
        }
    }
    #[cfg(not(target_os = "macos"))]
    {
        let _ = (display_id, builtin);
    }
    format!("Display {}", index + 1)
}
