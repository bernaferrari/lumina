use lumina_core::control::DisplayInfo;
use lumina_core::error::{LuminaError, Result};

pub fn list_displays() -> Result<Vec<DisplayInfo>> {
    #[cfg(not(target_os = "android"))]
    {
        use scrap::Display;

        let displays = Display::all().map_err(|error| LuminaError::Capture(error.to_string()))?;
        Ok(displays
            .into_iter()
            .enumerate()
            .map(|(index, display)| {
                let width = u32::try_from(display.width())
                    .unwrap_or(u32::MAX);
                let height = u32::try_from(display.height())
                    .unwrap_or(u32::MAX);
                DisplayInfo {
                    index,
                    width,
                    height,
                    name: format!("Display {}", index + 1),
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
}