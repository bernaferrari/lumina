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
                if image.rgba.as_chunks::<4>().0.iter().all(|p| p[3] == 0) {
                    // Geometry cannot identify an ambiguous transparent raster.
                    // Use an explicit ordinary pointer fallback; retaining the
                    // previous text/resize shape or transparent image is misleading.
                    Some(
                        themed(&image)
                            .filter(|shape| {
                                shape.validate().is_ok()
                                    && shape
                                        .rgba
                                        .as_chunks::<4>()
                                        .0
                                        .iter()
                                        .any(|pixel| pixel[3] != 0)
                            })
                            .unwrap_or_else(fallback_arrow),
                    )
                } else {
                    Some(image)
                }
            });
        }
        self.resolved.clone()
    }
}

/// Visible default pointer used only when compositor pixels and theme identity
/// cannot resolve a shape. It intentionally makes no semantic text/resize claim.
fn fallback_arrow() -> CursorShape {
    const ROWS: &[&str] = &[
        "B...............",
        "BB..............",
        "BWB.............",
        "BWWB............",
        "BWWWB...........",
        "BWWWWB..........",
        "BWWWWWB.........",
        "BWWWWWWB........",
        "BWWWWWWWB.......",
        "BWWWWWWWWB......",
        "BWWWWWWWWWB.....",
        "BWWWWWWWWWWB....",
        "BWWWWWWWWWWWB...",
        "BWWWWWWBBBBBBB..",
        "BWWBWWWB........",
        "BWB.BWWB........",
        "BB..BWWWB.......",
        "B....BWWB.......",
        ".....BWWWB......",
        "......BWWB......",
        "......BBBB......",
        "................",
        "................",
        "................",
    ];
    CursorShape {
        width: 16,
        height: ROWS.len() as u32,
        hotspot_x: 0,
        hotspot_y: 0,
        rgba: ROWS
            .iter()
            .flat_map(|row| {
                row.bytes().flat_map(|pixel| match pixel {
                    b'B' => [0, 0, 0, 255],
                    b'W' => [255, 255, 255, 255],
                    _ => [0, 0, 0, 0],
                })
            })
            .collect(),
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
    fn unresolved_transparent_shape_replaces_previous_text_with_visible_default_pointer() {
        let mut image = CursorImage::default();
        image.ready(pixels(), (11, 12), theme);
        assert_ne!(image.snapshot((11, 12), theme).unwrap(), fallback_arrow());
        image.ready(pixels(), (11, 12), |_| None);
        let fallback = image.snapshot((11, 12), |_| None).unwrap();
        assert!(
            fallback == fallback_arrow(),
            "unresolved shape must use the explicit default pointer"
        );
        fallback.validate().unwrap();
        assert!(
            fallback
                .rgba
                .as_chunks::<4>()
                .0
                .iter()
                .any(|pixel| pixel[3] != 0)
        );
    }

    #[test]
    fn transparent_theme_image_also_uses_the_visible_fallback() {
        let mut image = CursorImage::default();
        image.ready(pixels(), (3, 1), |shape| Some(shape.clone()));
        assert!(image.snapshot((3, 1), |_| None).unwrap() == fallback_arrow());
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
