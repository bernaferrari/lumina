//! Cursor pixels and hotspot metadata can arrive in separate compositor events.
use lumina_core::remote_cursor::CursorShape;

#[derive(Default)]
pub(crate) struct CursorImage {
    raw: Option<CursorShape>,
    resolved: Option<CursorShape>,
    hotspot: Option<(i32, i32)>,
}

impl CursorImage {
    pub(crate) fn has_image(&self) -> bool {
        self.raw.is_some()
    }

    pub(crate) fn ready(
        &mut self,
        image: CursorShape,
        hotspot: (i32, i32),
        themed: impl FnOnce(&CursorShape) -> Option<CursorShape>,
    ) {
        // Keep the unmodified pixels: a later Hotspot event may require a
        // different theme image even when no additional frame becomes Ready.
        self.raw = Some(image);
        self.hotspot = None;
        self.snapshot(hotspot, themed);
    }

    pub(crate) fn snapshot(
        &mut self,
        hotspot: (i32, i32),
        themed: impl FnOnce(&CursorShape) -> Option<CursorShape>,
    ) -> Option<CursorShape> {
        if self.hotspot != Some(hotspot) {
            self.hotspot = Some(hotspot);
            self.resolved = self.raw.as_ref().and_then(|raw| {
                let mut image = raw.clone();
                image.hotspot_x = hotspot.0 as u32;
                image.hotspot_y = hotspot.1 as u32;
                if image.validate().is_err() {
                    return None;
                }
                if image.rgba.chunks_exact(4).all(|p| p[3] == 0) {
                    Some(themed(&image).unwrap_or(image))
                } else {
                    Some(image)
                }
            });
        }
        self.resolved.clone()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pixels() -> CursorShape {
        CursorShape {
            width: 24,
            height: 24,
            hotspot_x: 0,
            hotspot_y: 0,
            rgba: vec![0; 24 * 24 * 4],
        }
    }

    fn theme(image: &CursorShape) -> Option<CursorShape> {
        let mut resolved = image.clone();
        resolved.rgba[3] = 255;
        resolved.rgba[0] = if image.hotspot_x == 3 { 10 } else { 20 };
        Some(resolved)
    }

    #[test]
    fn hotspot_after_ready_corrects_text_and_arrow_without_another_frame() {
        let mut image = CursorImage::default();
        image.ready(pixels(), (3, 1), theme);
        assert_eq!(image.snapshot((3, 1), theme).unwrap().rgba[0], 10);
        // Hyprland may deliver Ready with the preceding shape's hotspot, then
        // send Hotspot on the next monitor commit without another cursor frame.
        assert_eq!(image.snapshot((11, 12), theme).unwrap().rgba[0], 20);
        assert_eq!(image.snapshot((3, 1), theme).unwrap().rgba[0], 10);
    }

    #[test]
    fn real_pixels_keep_their_image_when_only_the_hotspot_changes() {
        let mut raw = pixels();
        raw.rgba[0] = 42;
        raw.rgba[3] = 255;
        let mut image = CursorImage::default();
        image.ready(raw, (3, 1), |_| {
            panic!("Visible pixels must not be guessed")
        });
        let moved = image
            .snapshot((11, 12), |_| panic!("Visible pixels must not be guessed"))
            .unwrap();
        assert_eq!((moved.hotspot_x, moved.hotspot_y), (11, 12));
        assert_eq!(moved.rgba[0], 42);
    }

    #[test]
    fn late_valid_hotspot_recovers_without_discarding_the_raw_frame() {
        let mut image = CursorImage::default();
        image.ready(pixels(), (80, 80), theme);
        assert!(image.has_image());
        assert!(image.snapshot((80, 80), theme).is_none());
        assert_eq!(image.snapshot((3, 1), theme).unwrap().rgba[0], 10);
    }

    #[test]
    fn replacement_pixels_invalidate_the_same_hotspot_cache() {
        let mut image = CursorImage::default();
        image.ready(pixels(), (3, 1), theme);
        assert_eq!(image.snapshot((3, 1), theme).unwrap().rgba[0], 10);
        let mut replacement = pixels();
        replacement.rgba[0] = 63;
        replacement.rgba[3] = 255;
        image.ready(replacement, (3, 1), theme);
        assert_eq!(image.snapshot((3, 1), theme).unwrap().rgba[0], 63);
    }
}
