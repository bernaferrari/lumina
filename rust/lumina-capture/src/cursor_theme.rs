//! Pointer images from the desktop's Xcursor theme.
//!
//! Some compositors (Hyprland 0.56) answer cursor capture with the right size and hotspot
//! but fully transparent pixels. Size and hotspot only identify a theme image
//! when every matching candidate has identical pixels.
use lumina_core::remote_cursor::{CursorShape, MAX_CURSOR_EDGE};
#[cfg(any(target_os = "linux", test))]
use std::{
    collections::HashMap,
    fs::File,
    io::Read,
    path::{Path, PathBuf},
};

/// Common names and aliases; geometry alone must never choose between different pixels.
#[cfg(any(target_os = "linux", test))]
const SHAPES: &[&str] = &[
    "default",
    "left_ptr",
    "text",
    "xterm",
    "pointer",
    "hand2",
    "grabbing",
    "grab",
    "ew-resize",
    "ns-resize",
    "col-resize",
    "row-resize",
    "nwse-resize",
    "nesw-resize",
    "crosshair",
    "not-allowed",
    "help",
    "alias",
    "n-resize",
    "e-resize",
    "s-resize",
    "w-resize",
    "vertical-text",
    "zoom-in",
];
const IMAGE: u32 = 0xfffd_0002;

#[cfg(any(target_os = "linux", test))]
const MAX_XCURSOR_BYTES: usize = 2 * 1024 * 1024;
#[cfg(any(target_os = "linux", test))]
const MAX_INDEX_THEME_BYTES: usize = 64 * 1024;

#[cfg(any(target_os = "linux", test))]
#[derive(Default)]
pub(crate) struct ThemeCursors {
    loaded: bool,
    shapes: Vec<CursorShape>,
    by_key: HashMap<(u32, u32, u32, u32), Option<CursorShape>>,
}

#[cfg(any(target_os = "linux", test))]
impl ThemeCursors {
    /// The theme pointer with this exact size and hotspot, or none when it is ambiguous.
    pub(crate) fn matching(
        &mut self,
        width: u32,
        height: u32,
        hx: u32,
        hy: u32,
    ) -> Option<CursorShape> {
        if !self.loaded {
            self.loaded = true;
            self.shapes = load_theme_shapes();
        }
        let shapes = &self.shapes;
        self.by_key
            .entry((width, height, hx, hy))
            .or_insert_with(|| {
                shapes
                    .iter()
                    .filter(|s| {
                        s.width == width
                            && s.height == height
                            && s.hotspot_x == hx
                            && s.hotspot_y == hy
                    })
                    .try_fold(None, |unique: Option<&CursorShape>, shape| match unique {
                        Some(previous) if previous != shape => Err(()),
                        _ => Ok(Some(shape)),
                    })
                    .ok()
                    .flatten()
                    .cloned()
            })
            .clone()
    }
}

#[cfg(any(target_os = "linux", test))]
fn load_theme_shapes() -> Vec<CursorShape> {
    let theme = std::env::var("XCURSOR_THEME")
        .ok()
        .filter(|t| !t.is_empty())
        .unwrap_or_else(|| "default".into());
    let size: u32 = std::env::var("XCURSOR_SIZE")
        .ok()
        .and_then(|s| s.parse().ok())
        .unwrap_or(24);
    let dirs = icon_dirs();
    let mut shapes = Vec::new();
    for name in SHAPES {
        if let Some(file) = find_cursor(&dirs, &theme, name, 0)
            && let Ok(bytes) = read_bounded_bytes(&file, MAX_XCURSOR_BYTES)
        {
            for shape in parse_xcursor(&bytes, size) {
                // Theme aliases often resolve to the same raster.
                if !shapes.contains(&shape) {
                    shapes.push(shape);
                }
            }
        }
    }
    shapes
}

#[cfg(any(target_os = "linux", test))]
fn icon_dirs() -> Vec<PathBuf> {
    let mut dirs = Vec::new();
    if let Some(home) = std::env::var_os("HOME").map(PathBuf::from) {
        dirs.push(home.join(".local/share/icons"));
        dirs.push(home.join(".icons"));
    }
    let data =
        std::env::var("XDG_DATA_DIRS").unwrap_or_else(|_| "/usr/local/share:/usr/share".into());
    dirs.extend(
        data.split(':')
            .filter(|d| !d.is_empty())
            .map(|d| Path::new(d).join("icons")),
    );
    dirs.push("/usr/share/pixmaps".into());
    dirs
}

#[cfg(any(target_os = "linux", test))]
fn invalid_cursor_component(value: &str) -> bool {
    value.is_empty() || value == "." || value == ".." || value.contains(['/', '\\', '\0'])
}

#[cfg(any(target_os = "linux", test))]
fn read_bounded_bytes(path: impl AsRef<Path>, limit: usize) -> std::io::Result<Vec<u8>> {
    let mut bytes = Vec::new();
    File::open(path)?
        .take(limit.saturating_add(1) as u64)
        .read_to_end(&mut bytes)?;
    if bytes.len() > limit {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "cursor file exceeds size limit",
        ));
    }
    Ok(bytes)
}

#[cfg(any(target_os = "linux", test))]
fn read_bounded_string(path: impl AsRef<Path>, limit: usize) -> std::io::Result<String> {
    let bytes = read_bounded_bytes(path, limit)?;
    String::from_utf8(bytes)
        .map_err(|error| std::io::Error::new(std::io::ErrorKind::InvalidData, error))
}

/// Follows `Inherits=` like libXcursor, with a depth bound against cycles.
#[cfg(any(target_os = "linux", test))]
fn find_cursor(dirs: &[PathBuf], theme: &str, name: &str, depth: u8) -> Option<PathBuf> {
    if depth > 4 || invalid_cursor_component(theme) || invalid_cursor_component(name) {
        return None;
    }
    for dir in dirs {
        let file = dir.join(theme).join("cursors").join(name);
        if file.is_file() {
            return Some(file);
        }
    }
    for dir in dirs {
        let Ok(index) =
            read_bounded_string(dir.join(theme).join("index.theme"), MAX_INDEX_THEME_BYTES)
        else {
            continue;
        };
        for parent in index
            .lines()
            .filter_map(|line| line.trim().strip_prefix("Inherits="))
            .flat_map(|list| list.split([',', ';']))
            .map(str::trim)
            .filter(|p| !p.is_empty() && *p != theme)
        {
            if let Some(found) = find_cursor(dirs, parent, name, depth + 1) {
                return Some(found);
            }
        }
    }
    None
}

/// First frame of every image at the nominal size; pixels are premultiplied ARGB.
fn parse_xcursor(bytes: &[u8], size: u32) -> Vec<CursorShape> {
    let u32_at = |at: usize| {
        let end = at.checked_add(4)?;
        bytes
            .get(at..end)
            .map(|b| u32::from_le_bytes([b[0], b[1], b[2], b[3]]))
    };
    if bytes.get(0..4) != Some(b"Xcur") {
        return Vec::new();
    }
    let Some(count) = u32_at(12) else {
        return Vec::new();
    };
    let mut shapes: Vec<CursorShape> = Vec::new();
    for index in 0..count.min(64) as usize {
        let entry = 16 + index * 12;
        let (Some(kind), Some(nominal), Some(position)) =
            (u32_at(entry), u32_at(entry + 4), u32_at(entry + 8))
        else {
            break;
        };
        if kind != IMAGE || nominal != size {
            continue;
        }
        let at = position as usize;
        let field = |offset: usize| at.checked_add(offset).and_then(u32_at);
        let (Some(width), Some(height), Some(hx), Some(hy)) =
            (field(16), field(20), field(24), field(28))
        else {
            continue;
        };
        if width == 0
            || height == 0
            || width > MAX_CURSOR_EDGE
            || height > MAX_CURSOR_EDGE
            || hx >= width
            || hy >= height
        {
            continue;
        }
        // Animated cursors repeat the size; the first frame stands for the shape.
        if shapes.iter().any(|s| {
            s.width == width && s.height == height && s.hotspot_x == hx && s.hotspot_y == hy
        }) {
            continue;
        }
        let Some(start) = at.checked_add(36) else {
            continue;
        };
        let Some(pixel_bytes) = (width as usize)
            .checked_mul(height as usize)
            .and_then(|pixels| pixels.checked_mul(4))
        else {
            continue;
        };
        let Some(end) = start.checked_add(pixel_bytes) else {
            continue;
        };
        let Some(pixels) = bytes.get(start..end) else {
            continue;
        };
        let rgba = pixels
            .as_chunks::<4>()
            .0
            .iter()
            .flat_map(|p| {
                // Little-endian ARGB words are B, G, R, A in memory.
                let a = p[3];
                let straight = |v: u8| {
                    if a == 0 {
                        0
                    } else {
                        ((v as u32 * 255 + a as u32 / 2) / a as u32).min(255) as u8
                    }
                };
                [straight(p[2]), straight(p[1]), straight(p[0]), a]
            })
            .collect();
        let shape = CursorShape {
            width,
            height,
            hotspot_x: hx,
            hotspot_y: hy,
            rgba,
        };
        if shape.validate().is_ok() {
            shapes.push(shape);
        }
    }
    shapes
}

#[cfg(test)]
mod tests {
    use super::*;

    fn xcursor(width: u32, height: u32, hx: u32, hy: u32) -> Vec<u8> {
        let mut out = Vec::new();
        out.extend(b"Xcur");
        out.extend(16u32.to_le_bytes());
        out.extend(0x1_0000u32.to_le_bytes());
        out.extend(1u32.to_le_bytes());
        out.extend(IMAGE.to_le_bytes());
        out.extend(24u32.to_le_bytes());
        out.extend(28u32.to_le_bytes());
        for value in [36, IMAGE, 24, 1, width, height, hx, hy, 0] {
            out.extend(value.to_le_bytes());
        }
        for _ in 0..width * height {
            out.extend([0x40, 0x20, 0x10, 0x80]);
        }
        out
    }

    #[test]
    fn identical_aliases_match_but_distinct_images_with_same_geometry_do_not() {
        let first = parse_xcursor(&xcursor(2, 2, 1, 0), 24).remove(0);
        let mut themes = ThemeCursors {
            loaded: true,
            shapes: vec![first.clone(), first.clone()],
            by_key: Default::default(),
        };
        assert_eq!(themes.matching(2, 2, 1, 0), Some(first.clone()));
        let mut second = first.clone();
        second.rgba[0] ^= 255;
        let mut themes = ThemeCursors {
            loaded: true,
            shapes: vec![first, second],
            by_key: Default::default(),
        };
        assert!(themes.matching(2, 2, 1, 0).is_none());
    }

    #[test]
    fn parses_premultiplied_argb_into_straight_rgba() {
        let shapes = parse_xcursor(&xcursor(2, 2, 1, 0), 24);
        assert_eq!(shapes.len(), 1);
        let shape = &shapes[0];
        assert_eq!(
            (shape.width, shape.height, shape.hotspot_x, shape.hotspot_y),
            (2, 2, 1, 0)
        );
        assert_eq!(&shape.rgba[..4], &[0x20, 0x40, 0x80, 0x80]);
    }

    #[test]
    fn ignores_other_sizes_and_garbage() {
        assert!(parse_xcursor(&xcursor(2, 2, 1, 0), 32).is_empty());
        assert!(parse_xcursor(b"nope", 24).is_empty());
        assert!(parse_xcursor(&xcursor(2, 2, 5, 0), 24).is_empty());
    }

    #[test]
    fn extreme_image_positions_do_not_overflow_or_panic() {
        for position in [u32::MAX, u32::MAX - 20] {
            let mut bytes = xcursor(2, 2, 1, 0);
            bytes[24..28].copy_from_slice(&position.to_le_bytes());
            assert!(parse_xcursor(&bytes, 24).is_empty());
        }
    }

    #[test]
    fn cursor_components_reject_traversal_and_nul() {
        let dirs = [PathBuf::from("/tmp")];
        for invalid in ["..", ".", "foo\\bar", "foo/bar", "a\0b"] {
            assert!(find_cursor(&dirs, invalid, "default", 0).is_none());
            assert!(find_cursor(&dirs, "default", invalid, 0).is_none());
        }
    }
}
