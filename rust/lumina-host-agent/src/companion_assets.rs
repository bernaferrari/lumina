//! Bounded, host-local assets for the companion overview.
//!
//! Only fixed XDG/icon locations are inspected. Client supplied strings are
//! treated as names, never paths or commands. Still previews use an explicit,
//! bounded grim request; ordinary snapshots never start screen capture.

use base64::Engine;
use lumina_core::companion::{CompanionAsset, CompanionPreview};
use parking_lot::Mutex;
use serde_json::Value;
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;
use std::time::{Duration, Instant};

const MAX_ICON_BYTES: u64 = 256 * 1024;
const MAX_ICON_PX: u32 = 64;
const MAX_SOURCE_PX: u32 = 512;
const MAX_WALK_ENTRIES: usize = 4_000;
const MAX_CACHE_ENTRIES: usize = 256;
const MAX_CACHE_BYTES: usize = 4 * 1024 * 1024;
const MAX_CONTENT_CACHE_ENTRIES: usize = 256;
const MAX_CONTENT_CACHE_BYTES: usize = 2 * 1024 * 1024;
const MAX_DESKTOP_ENTRIES: usize = 512;
const MAX_DESKTOP_BYTES: u64 = 64 * 1024;
const CACHE_TTL: Duration = Duration::from_secs(60);
const PREVIEW_TIMEOUT: Duration = Duration::from_millis(900);
const PREVIEW_MAX_BYTES: u64 = 4 * 1024 * 1024;
const PREVIEW_MAX_SOURCE_PX: u32 = 2_048;
const PREVIEW_MAX_PX: u32 = 512;
// Base64 expands by 4/3; keep the encoded wire field below 256 KiB even
// before the surrounding JSON envelope is added.
const PREVIEW_MAX_OUTPUT_BYTES: usize = 192 * 1024;
const PREVIEW_MAX_ENCODE_ATTEMPTS: usize = 24;

struct CachedIcon {
    created: Instant,
    asset: Option<CompanionAsset>,
}

#[derive(Clone, Copy, Debug, Eq, Hash, PartialEq)]
struct AssetDigest {
    first: u64,
    second: u64,
    length: u32,
}

#[derive(Clone)]
struct CachedAsset {
    created: Instant,
    asset: CompanionAsset,
}

struct BoundedAssetCache {
    entries: HashMap<AssetDigest, CachedAsset>,
    max_entries: usize,
    max_bytes: usize,
}

impl BoundedAssetCache {
    fn new(max_entries: usize, max_bytes: usize) -> Self {
        Self {
            entries: HashMap::new(),
            max_entries,
            max_bytes,
        }
    }

    fn get(&mut self, key: AssetDigest) -> Option<CompanionAsset> {
        let cached = self.entries.get(&key)?;
        if cached.created.elapsed() >= CACHE_TTL {
            self.entries.remove(&key);
            return None;
        }
        Some(cached.asset.clone())
    }

    fn insert(&mut self, key: AssetDigest, asset: CompanionAsset) {
        self.entries.remove(&key);
        let bytes = asset.data_base64.len();
        self.evict_expired();
        while !self.entries.is_empty()
            && (self.entries.len() >= self.max_entries
                || self.total_bytes().saturating_add(bytes) > self.max_bytes)
        {
            let Some(oldest) = self
                .entries
                .iter()
                .min_by_key(|(_, value)| value.created)
                .map(|(key, _)| *key)
            else {
                break;
            };
            self.entries.remove(&oldest);
        }
        if self.max_entries > 0 && bytes <= self.max_bytes {
            self.entries.insert(
                key,
                CachedAsset {
                    created: Instant::now(),
                    asset,
                },
            );
        }
    }

    fn evict_expired(&mut self) {
        self.entries
            .retain(|_, value| value.created.elapsed() < CACHE_TTL);
    }

    fn total_bytes(&self) -> usize {
        self.entries
            .values()
            .map(|value| value.asset.data_base64.len())
            .sum()
    }
}

fn cache() -> &'static Mutex<HashMap<String, CachedIcon>> {
    static CACHE: OnceLock<Mutex<HashMap<String, CachedIcon>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

fn content_cache() -> &'static Mutex<BoundedAssetCache> {
    static CACHE: OnceLock<Mutex<BoundedAssetCache>> = OnceLock::new();
    CACHE.get_or_init(|| {
        Mutex::new(BoundedAssetCache::new(
            MAX_CONTENT_CACHE_ENTRIES,
            MAX_CONTENT_CACHE_BYTES,
        ))
    })
}

fn asset_digest(bytes: &[u8]) -> AssetDigest {
    // Two independent FNV lanes plus length provide a stable, process-local
    // content address without adding a crypto dependency to this bounded
    // cache. It is a reuse key, not an authenticity claim.
    let mut first = 0xcbf29ce484222325u64;
    let mut second = 0x84222325cbf29ce4u64;
    for byte in bytes {
        first ^= u64::from(*byte);
        first = first.wrapping_mul(0x100000001b3);
        second ^= u64::from(*byte).rotate_left(13);
        second = second.wrapping_mul(0x100000001b3 ^ 0x9e3779b97f4a7c15);
    }
    AssetDigest {
        first,
        second,
        length: bytes.len().min(u32::MAX as usize) as u32,
    }
}

fn cache_named(key: String, asset: Option<CompanionAsset>) {
    let mut entries = cache().lock();
    entries.remove(&key);
    entries.retain(|_, value| value.created.elapsed() < CACHE_TTL);
    let bytes = asset
        .as_ref()
        .map(|value| value.data_base64.len())
        .unwrap_or_default();
    while !entries.is_empty()
        && (entries.len() >= MAX_CACHE_ENTRIES
            || entries
                .values()
                .map(|value| {
                    value
                        .asset
                        .as_ref()
                        .map(|asset| asset.data_base64.len())
                        .unwrap_or_default()
                })
                .sum::<usize>()
                .saturating_add(bytes)
                > MAX_CACHE_BYTES)
    {
        let Some(oldest) = entries
            .iter()
            .min_by_key(|(_, value)| value.created)
            .map(|(key, _)| key.clone())
        else {
            break;
        };
        entries.remove(&oldest);
    }
    entries.insert(
        key,
        CachedIcon {
            created: Instant::now(),
            asset,
        },
    );
}

pub(super) fn app_icon(app: &str) -> Option<CompanionAsset> {
    let name = safe_name(app)?;
    if let Some(cached) = cache().lock().get(&name) {
        if cached.created.elapsed() < CACHE_TTL {
            return cached.asset.clone();
        }
    }
    cache().lock().remove(&name);
    let asset = icon_path(&name).and_then(|path| load_icon(&path));
    cache_named(name, asset.clone());
    asset
}

/// Resolve a live compositor class through the host's installed desktop
/// catalog before falling back to the class name itself. Window classes often
/// differ from `Icon=` values (web apps and StartupWMClass are the common
/// cases), so this lookup is intentionally catalog-based and cached.
pub(super) fn window_icon(app: &str) -> Option<CompanionAsset> {
    app_icon(app).or_else(|| {
        let entries = desktop_entries();
        let mut best: Option<(u32, &DesktopEntry)> = None;
        let mut ambiguous = false;
        for entry in entries.iter() {
            let Some(score) = desktop_entry_score(app, entry) else {
                continue;
            };
            match best {
                None => {
                    best = Some((score, entry));
                    ambiguous = false;
                }
                Some((best_score, _)) if score > best_score => {
                    best = Some((score, entry));
                    ambiguous = false;
                }
                Some((best_score, _)) if score == best_score => ambiguous = true,
                _ => {}
            }
        }
        if ambiguous {
            return None;
        }
        desktop_entry_icon(&best?.1.icon)
    })
}

#[derive(Clone)]
struct DesktopEntry {
    path: PathBuf,
    startup_wm_class: Option<String>,
    icon: String,
    exec: String,
    name: String,
}

fn desktop_entries() -> Vec<DesktopEntry> {
    static ENTRIES: OnceLock<Mutex<Option<(Instant, Vec<DesktopEntry>)>>> = OnceLock::new();
    let cache = ENTRIES.get_or_init(|| Mutex::new(None));
    let mut cached = cache.lock();
    if let Some((created, entries)) = cached.as_ref() {
        if created.elapsed() < CACHE_TTL {
            return entries.clone();
        }
    }
    let entries = {
        let mut roots = Vec::new();
        if let Some(data) = dirs::data_dir() {
            roots.push(data.join("applications"));
        }
        let data_dirs = std::env::var_os("XDG_DATA_DIRS")
            .filter(|value| !value.is_empty())
            .unwrap_or_else(|| "/usr/local/share:/usr/share".into());
        roots.extend(std::env::split_paths(&data_dirs).map(|root| root.join("applications")));
        let mut entries = Vec::new();
        let mut seen_ids = std::collections::HashSet::new();
        for root in roots {
            let Ok(files) = std::fs::read_dir(root) else {
                continue;
            };
            for file in files.flatten() {
                if entries.len() >= MAX_DESKTOP_ENTRIES {
                    break;
                }
                let path = file.path();
                if path.extension().and_then(|ext| ext.to_str()) != Some("desktop") {
                    continue;
                }
                let Some(desktop_id) = path
                    .file_name()
                    .map(|name| name.to_string_lossy().to_ascii_lowercase())
                else {
                    continue;
                };
                if !seen_ids.insert(desktop_id) {
                    continue;
                }
                let Ok(metadata) = std::fs::metadata(&path) else {
                    continue;
                };
                if !metadata.is_file() || metadata.len() == 0 || metadata.len() > MAX_DESKTOP_BYTES
                {
                    continue;
                }
                let Ok(contents) = std::fs::read_to_string(&path) else {
                    continue;
                };
                let fields = desktop_entry_fields(&contents);
                if fields.hidden || fields.icon.is_empty() {
                    continue;
                }
                entries.push(DesktopEntry {
                    path,
                    startup_wm_class: fields.startup_wm_class,
                    icon: fields.icon,
                    exec: fields.exec,
                    name: fields.name,
                });
            }
        }
        entries
    };
    *cached = Some((Instant::now(), entries.clone()));
    entries
}

struct DesktopEntryFields {
    startup_wm_class: Option<String>,
    icon: String,
    exec: String,
    name: String,
    hidden: bool,
}

fn desktop_entry_fields(contents: &str) -> DesktopEntryFields {
    let mut fields = DesktopEntryFields {
        startup_wm_class: None,
        icon: String::new(),
        exec: String::new(),
        name: String::new(),
        hidden: false,
    };
    let mut in_desktop_entry = false;
    for line in contents.lines().take(256) {
        let section = line.trim();
        if section.starts_with('[') && section.ends_with(']') {
            in_desktop_entry = section.eq_ignore_ascii_case("[Desktop Entry]");
            continue;
        }
        if !in_desktop_entry {
            continue;
        }
        let Some((key, value)) = line.split_once('=') else {
            continue;
        };
        let value = value.trim();
        match key.trim() {
            "StartupWMClass" => fields.startup_wm_class = Some(value.to_owned()),
            "Icon" => fields.icon = value.to_owned(),
            "Exec" => fields.exec = value.to_owned(),
            "Name" => fields.name = value.to_owned(),
            "Hidden" => fields.hidden = value.eq_ignore_ascii_case("true"),
            _ => {}
        }
    }
    fields
}

fn desktop_entry_score(app: &str, entry: &DesktopEntry) -> Option<u32> {
    let app = app.trim();
    if app.is_empty() {
        return None;
    }
    let normalized = app.to_ascii_lowercase();
    let stem = entry
        .path
        .file_stem()?
        .to_string_lossy()
        .to_ascii_lowercase();
    if entry
        .startup_wm_class
        .as_deref()
        .is_some_and(|value| value.eq_ignore_ascii_case(app))
    {
        return Some(1_000);
    }
    if stem == normalized {
        return Some(900);
    }
    let command = entry
        .exec
        .split_whitespace()
        .next()
        .unwrap_or_default()
        .rsplit('/')
        .next()
        .unwrap_or_default();
    if command.eq_ignore_ascii_case(app) {
        return Some(800);
    }
    let app_tokens = catalog_tokens(&normalized);
    let entry_tokens = catalog_tokens(&format!("{} {} {}", entry.exec, entry.name, entry.icon));
    let shared = app_tokens
        .iter()
        .filter(|token| entry_tokens.contains(*token))
        .count();
    (shared >= 2).then_some((shared as u32) * 10)
}

fn catalog_tokens(value: &str) -> std::collections::HashSet<String> {
    value
        .split(|character: char| !character.is_ascii_alphanumeric())
        .filter(|token| token.len() >= 3)
        .filter(|token| !matches!(*token, "org" | "com" | "default" | "chrome"))
        .map(str::to_ascii_lowercase)
        .collect()
}

/// Resolve an XDG desktop-entry `Icon=` value. Absolute paths are accepted
/// only when they canonicalize beneath the host's standard icon roots; menu
/// metadata is host-owned, but this keeps the resolver safe if that metadata
/// is ever extended or overridden. Bare names use the normal icon-theme walk.
pub(super) fn desktop_entry_icon(icon: &str) -> Option<CompanionAsset> {
    let value = icon.trim();
    if value.is_empty() {
        return None;
    }
    if value.starts_with('/') {
        let path = trusted_icon_path(Path::new(value))?;
        return load_icon(&path);
    }
    // Desktop-entry icon keys are case-sensitive, unlike normalized window classes.
    safe_name(value)?;
    if value != value.to_ascii_lowercase() {
        return icon_path(value).and_then(|path| load_icon(&path));
    }
    app_icon(value)
}

/// Quickshell menu rows use literal glyphs plus an optional iconFont. Render
/// with the host fontconfig stack so user fonts and Nerd Font fallback survive
/// without bundling a font or a menu-ID mapping into each mobile client.
pub(super) fn menu_icon(value: &str, icon_font: &str) -> Option<CompanionAsset> {
    if let Some(asset) = desktop_entry_icon(value) {
        return Some(asset);
    }
    if value.is_empty() || value.chars().count() > 8 || value.chars().any(char::is_control) {
        return None;
    }
    let family = if !icon_font.trim().is_empty() {
        icon_font.trim().to_owned()
    } else {
        std::env::var("OMARCHY_MENU_FONT")
            .ok()
            .filter(|v| !v.trim().is_empty())
            .unwrap_or_else(|| "monospace".into())
    };
    if family.len() > 256 {
        return None;
    }
    let key = format!("glyph:{family}:{value}");
    if let Some(cached) = cache().lock().get(&key) {
        if cached.created.elapsed() < CACHE_TTL {
            return cached.asset.clone();
        }
    }
    let svg = format!(
        r#"<svg xmlns="http://www.w3.org/2000/svg" width="64" height="64"><text x="32" y="47" text-anchor="middle" font-family="{}" font-size="48" fill="white">{}</text></svg>"#,
        xml_escape(&family),
        xml_escape(value),
    );
    use std::io::Write;
    use std::process::{Command, Stdio};
    let mut child = Command::new("timeout")
        .args([
            "--kill-after=1",
            "2",
            "rsvg-convert",
            "-w",
            "64",
            "-h",
            "64",
            "-f",
            "png",
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .spawn()
        .ok()?;
    child.stdin.take()?.write_all(svg.as_bytes()).ok()?;
    let output = child.wait_with_output().ok()?;
    let asset = (output.status.success() && output.stdout.len() <= 32 * 1024)
        .then(|| icon_from_bytes(&output.stdout))
        .flatten()
        .map(|mut asset| {
            asset.kind = "menu_glyph".into();
            asset
        });
    cache_named(key, asset.clone());
    asset
}

fn xml_escape(value: &str) -> String {
    value
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&apos;")
}

fn trusted_icon_path(path: &Path) -> Option<PathBuf> {
    let canonical = path.canonicalize().ok()?;
    if !canonical.is_file() {
        return None;
    }
    let mut roots = vec![
        PathBuf::from("/usr/share/icons"),
        PathBuf::from("/usr/local/share/icons"),
        PathBuf::from("/usr/share/pixmaps"),
    ];
    if let Some(data) = dirs::data_dir() {
        roots.push(data.join("icons"));
        roots.push(data.join("pixmaps"));
    }
    roots
        .into_iter()
        .filter_map(|root| root.canonicalize().ok())
        .find(|root| canonical.starts_with(root))
        .map(|_| canonical)
}

fn load_icon(path: &Path) -> Option<CompanionAsset> {
    let metadata = std::fs::metadata(&path).ok()?;
    if !metadata.is_file() || metadata.len() == 0 || metadata.len() > MAX_ICON_BYTES {
        return None;
    }
    let bytes = if path.extension().and_then(|ext| ext.to_str()) == Some("svg") {
        rasterize_svg(path)?
    } else {
        std::fs::read(path).ok()?
    };
    icon_from_bytes(&bytes)
}

fn icon_from_bytes(bytes: &[u8]) -> Option<CompanionAsset> {
    // Inspect the PNG header before decoding so a tiny compressed payload
    // cannot allocate an unbounded image during decompression.
    safe_source_dimensions(bytes)?;
    let digest = asset_digest(bytes);
    if let Some(asset) = content_cache().lock().get(digest) {
        return Some(asset);
    }
    let decoded = image::load_from_memory(bytes).ok()?;
    let thumbnail = decoded.thumbnail(MAX_ICON_PX, MAX_ICON_PX).to_rgba8();
    let width = thumbnail.width();
    let height = thumbnail.height();
    let mut png = Vec::new();
    let mut cursor = std::io::Cursor::new(&mut png);
    thumbnail
        .write_to(&mut cursor, image::ImageFormat::Png)
        .ok()?;
    if png.len() > 32 * 1024 {
        return None;
    }
    let asset = CompanionAsset {
        kind: "app_icon".into(),
        mime_type: "image/png".into(),
        data_base64: base64::engine::general_purpose::STANDARD.encode(png),
        width,
        height,
    };
    content_cache().lock().insert(digest, asset.clone());
    Some(asset)
}

fn rasterize_svg(path: &Path) -> Option<Vec<u8>> {
    let output = std::process::Command::new("timeout")
        .args([
            "--kill-after=1",
            "2",
            "rsvg-convert",
            "-w",
            "64",
            "-h",
            "64",
            "-f",
            "png",
        ])
        .arg(path)
        .output()
        .ok()?;
    (output.status.success() && !output.stdout.is_empty() && output.stdout.len() <= 32 * 1024)
        .then_some(output.stdout)
}

fn safe_source_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    let reader = image::ImageReader::new(std::io::Cursor::new(bytes))
        .with_guessed_format()
        .ok()?;
    let (width, height) = reader.into_dimensions().ok()?;
    (width > 0
        && height > 0
        && width <= MAX_SOURCE_PX
        && height <= MAX_SOURCE_PX
        && u64::from(width) * u64::from(height)
            <= u64::from(MAX_SOURCE_PX) * u64::from(MAX_SOURCE_PX))
    .then_some((width, height))
}

fn safe_name(raw: &str) -> Option<String> {
    let value = raw.trim().to_ascii_lowercase();
    if value.is_empty() || value.len() > 128 || value.contains('/') || value.contains('\\') {
        return None;
    }
    let value = value.strip_suffix(".desktop").unwrap_or(&value);
    if value.is_empty()
        || !value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_' || b == b'.')
    {
        return None;
    }
    Some(value.to_owned())
}

fn icon_path(name: &str) -> Option<PathBuf> {
    let mut roots = Vec::new();
    if let Some(data) = dirs::data_dir() {
        roots.push(data.join("icons"));
    }
    roots.extend([
        PathBuf::from("/usr/share/icons"),
        PathBuf::from("/usr/local/share/icons"),
        PathBuf::from("/usr/share/pixmaps"),
    ]);
    let candidates = [format!("{name}.png"), format!("{name}.svg")];
    let mut visited = 0usize;
    roots
        .into_iter()
        .find_map(|root| find_icon(&root, &candidates, 0, &mut visited))
}

fn find_icon(
    root: &Path,
    candidates: &[String],
    depth: u8,
    visited: &mut usize,
) -> Option<PathBuf> {
    if depth > 4 || *visited >= MAX_WALK_ENTRIES {
        return None;
    }
    // Look up the exact filenames before enumerating a theme directory. Large
    // themes contain tens of thousands of files; counting those files against
    // the directory budget prevented later themes (including XTerm) resolving.
    for candidate in candidates {
        let path = root.join(candidate);
        if path.is_file() {
            return Some(path);
        }
    }
    *visited += 1;
    let entries = std::fs::read_dir(root).ok()?;
    for entry in entries.flatten() {
        if *visited >= MAX_WALK_ENTRIES {
            return None;
        }
        // Do not follow directory symlinks into cycles or outside icon roots.
        if entry.file_type().ok().is_some_and(|kind| kind.is_dir()) {
            if let Some(found) = find_icon(&entry.path(), candidates, depth + 1, visited) {
                return Some(found);
            }
        }
    }
    None
}

#[cfg(test)]
mod icon_resolution_tests {
    use super::desktop_entry_icon;
    use std::path::Path;

    #[test]
    fn menu_glyphs_escape_xml_and_bound_inputs() {
        assert_eq!(super::xml_escape("<&\""), "&lt;&amp;&quot;");
        assert!(super::menu_icon("too-many-glyphs", "").is_none());
        assert!(super::menu_icon("\n", "").is_none());
    }

    #[test]
    fn installed_menu_font_renders_distinct_glyphs() {
        if !Path::new("/usr/bin/rsvg-convert").exists() {
            return;
        }
        let learn = super::menu_icon("󰧑", "monospace").expect("Learn glyph");
        let power = super::menu_icon("", "monospace").expect("Power glyph");
        assert_eq!(learn.kind, "menu_glyph");
        assert_ne!(learn.data_base64, power.data_base64);
        assert_eq!(learn.width, 64);
    }

    #[test]
    fn installed_xterm_svg_resolves_in_large_themes() {
        if Path::new("/usr/share/icons/Papirus/48x48/apps/xterm-color_48x48.svg").exists()
            && Path::new("/usr/bin/rsvg-convert").exists()
        {
            assert!(desktop_entry_icon("xterm-color_48x48").is_some());
        }
    }

    #[test]
    fn installed_chrome_icon_keeps_case() {
        let name = "chrome-cmkncekebbebpfilplodngbpllndjkfo-Default";
        let installed = dirs::data_dir()
            .map(|root| root.join(format!("icons/hicolor/48x48/apps/{name}.png")))
            .is_some_and(|path| path.exists());
        if installed {
            assert!(desktop_entry_icon(name).is_some());
        }
    }

    #[test]
    fn installed_svg_rasterizer_writes_png_to_stdout() {
        let path = Path::new("/usr/share/icons/Papirus/24x24/apps/chrome-cmkncekebbebpfilplodngbpllndjkfo-Default.svg");
        if path.exists() && Path::new("/usr/bin/rsvg-convert").exists() {
            let bytes = super::rasterize_svg(path).expect("SVG must be returned on stdout");
            assert!(bytes.starts_with(b"\x89PNG\r\n\x1a\n"));
        }
    }

    #[test]
    fn installed_png_desktop_icons_resolve_through_icon_theme_walk() {
        for name in ["aether", "basecamp", "chatgpt"] {
            let installed = [
                format!("/usr/share/icons/{name}.png"),
                format!("/usr/share/pixmaps/{name}.png"),
                format!("/usr/share/icons/hicolor/256x256/apps/{name}.png"),
                format!("/usr/share/icons/hicolor/512x512/apps/{name}.png"),
            ]
            .iter()
            .any(|path| Path::new(path).exists());
            if installed {
                assert!(
                    desktop_entry_icon(name).is_some(),
                    "failed to resolve {name}"
                );
            }
        }
    }

    #[test]
    fn desktop_catalog_matches_startup_class_before_generic_tokens() {
        let fields = super::desktop_entry_fields(
            "[Desktop Entry]\nName=Foot\nIcon=foot\nExec=foot\nStartupWMClass=foot\n",
        );
        let entry = super::DesktopEntry {
            path: Path::new("/usr/share/applications/foot.desktop").to_owned(),
            startup_wm_class: fields.startup_wm_class,
            icon: fields.icon,
            exec: fields.exec,
            name: fields.name,
        };
        assert_eq!(super::desktop_entry_score("foot", &entry), Some(1_000));
    }

    #[test]
    fn desktop_catalog_matches_web_app_class_by_shared_exec_tokens() {
        let fields = super::desktop_entry_fields(
            "[Desktop Entry]\nName=Basecamp\nIcon=basecamp\nExec=omarchy-launch-webapp https://launchpad.37signals.com\n",
        );
        let entry = super::DesktopEntry {
            path: Path::new("/home/ber/.local/share/applications/Basecamp.desktop").to_owned(),
            startup_wm_class: fields.startup_wm_class,
            icon: fields.icon,
            exec: fields.exec,
            name: fields.name,
        };
        assert!(
            super::desktop_entry_score("chrome-launchpad.37signals.com__-Default", &entry)
                .is_some()
        );
    }

    #[test]
    fn desktop_entry_ignores_action_group_values() {
        let fields = super::desktop_entry_fields(
            "[Desktop Entry]\nName=Main\nIcon=right\nExec=main\n[Desktop Action New]\nName=New\nIcon=wrong\nExec=wrong\n",
        );
        assert_eq!(fields.name, "Main");
        assert_eq!(fields.icon, "right");
        assert_eq!(fields.exec, "main");
    }

    #[test]
    fn desktop_catalog_rejects_weak_or_unrelated_token_matches() {
        let fields = super::desktop_entry_fields(
            "[Desktop Entry]\nName=Chrome Default\nIcon=chrome\nExec=chrome\n",
        );
        let entry = super::DesktopEntry {
            path: Path::new("/usr/share/applications/chrome.desktop").to_owned(),
            startup_wm_class: fields.startup_wm_class,
            icon: fields.icon,
            exec: fields.exec,
            name: fields.name,
        };
        assert_eq!(super::desktop_entry_score("org.foo.Default", &entry), None);
    }
}

/// Capture only on an explicit authenticated request. The crop is the
/// currently visible portion of the focused window; occluded pixels remain
/// occluded because grim captures the compositor output.
pub(super) fn focused_preview(
    active: Option<&Value>,
    monitors: Option<&Value>,
) -> CompanionPreview {
    let window_address = active
        .and_then(|value| value.get("address"))
        .and_then(Value::as_str)
        .map(str::to_owned);
    #[cfg(not(target_os = "linux"))]
    {
        let _ = (active, monitors);
        return preview("unsupported", window_address, None);
    }
    #[cfg(target_os = "linux")]
    {
        let Some((x, y, width, height)) = visible_crop_geometry(active, monitors) else {
            return preview("empty", window_address, None);
        };
        let deadline = Instant::now() + PREVIEW_TIMEOUT;
        let path = match capture_with_grim(x, y, width, height, deadline) {
            Ok(path) => path,
            Err(failure) => return preview(preview_failure_status(failure), window_address, None),
        };
        let asset = load_preview(&path, deadline);
        let _ = std::fs::remove_file(&path);
        if let Some(parent) = path.parent() {
            let _ = std::fs::remove_dir(parent);
        }
        match asset {
            Ok(asset) => preview("ready", window_address, Some(asset)),
            Err(failure) => preview(preview_failure_status(failure), window_address, None),
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum PreviewFailure {
    DeadlineExceeded,
    InvalidSource,
    OutputBudgetExceeded,
    Unavailable,
}

fn preview_failure_status(failure: PreviewFailure) -> &'static str {
    match failure {
        PreviewFailure::DeadlineExceeded => "timeout",
        PreviewFailure::InvalidSource => "unsupported",
        PreviewFailure::OutputBudgetExceeded => "too_large",
        PreviewFailure::Unavailable => "unsupported",
    }
}

fn preview(
    status: &str,
    window_address: Option<String>,
    asset: Option<CompanionAsset>,
) -> CompanionPreview {
    CompanionPreview {
        status: status.into(),
        window_address,
        asset,
    }
}

pub(super) fn same_window(before: Option<&Value>, after: Option<&Value>) -> bool {
    let fields = ["address", "at", "size"];
    before.zip(after).is_some_and(|(before, after)| {
        fields
            .iter()
            .all(|field| before.get(*field) == after.get(*field))
    })
}

#[cfg(target_os = "linux")]
fn visible_crop_geometry(
    active: Option<&Value>,
    monitors: Option<&Value>,
) -> Option<(i32, i32, u32, u32)> {
    let active = active?;
    let at = active.get("at")?.as_array()?;
    let size = active.get("size")?.as_array()?;
    let x = at.first()?.as_i64().and_then(|n| i32::try_from(n).ok())?;
    let y = at.get(1)?.as_i64().and_then(|n| i32::try_from(n).ok())?;
    let right = x.checked_add(size.first()?.as_i64().and_then(|n| i32::try_from(n).ok())?)?;
    let bottom = y.checked_add(size.get(1)?.as_i64().and_then(|n| i32::try_from(n).ok())?)?;
    let monitor = monitors?.as_array()?.iter().find_map(|monitor| {
        let mx = monitor
            .get("x")?
            .as_i64()
            .and_then(|n| i32::try_from(n).ok())?;
        let my = monitor
            .get("y")?
            .as_i64()
            .and_then(|n| i32::try_from(n).ok())?;
        let raw_mw = monitor
            .get("width")?
            .as_u64()
            .and_then(|n| i32::try_from(n).ok())?;
        let raw_mh = monitor
            .get("height")?
            .as_u64()
            .and_then(|n| i32::try_from(n).ok())?;
        let scale = monitor
            .get("scale")
            .and_then(Value::as_f64)
            .filter(|scale| *scale > 0.0)
            .unwrap_or(1.0);
        let mut mw = (f64::from(raw_mw) / scale).round() as i32;
        let mut mh = (f64::from(raw_mh) / scale).round() as i32;
        let transform = monitor
            .get("transform")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        if transform.rem_euclid(2) == 1 {
            std::mem::swap(&mut mw, &mut mh);
        }
        let mr = mx.checked_add(mw)?;
        let mb = my.checked_add(mh)?;
        let left = x.max(mx);
        let top = y.max(my);
        let clipped_right = right.min(mr);
        let clipped_bottom = bottom.min(mb);
        (clipped_right > left && clipped_bottom > top).then_some((
            left,
            top,
            clipped_right - left,
            clipped_bottom - top,
        ))
    })?;
    Some((monitor.0, monitor.1, monitor.2 as u32, monitor.3 as u32))
}

fn preview_scale(width: u32, height: u32) -> f32 {
    (PREVIEW_MAX_PX as f32 / width.max(height) as f32).min(1.0)
}

#[cfg(target_os = "linux")]
fn capture_with_grim(
    x: i32,
    y: i32,
    width: u32,
    height: u32,
    deadline: Instant,
) -> Result<PathBuf, PreviewFailure> {
    let nonce = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map_err(|_| PreviewFailure::Unavailable)?
        .as_nanos();
    let dir = std::env::temp_dir().join(format!(
        "lumina-companion-preview-{}-{nonce}",
        std::process::id()
    ));
    use std::os::unix::fs::DirBuilderExt;
    std::fs::DirBuilder::new()
        .mode(0o700)
        .create(&dir)
        .map_err(|_| PreviewFailure::Unavailable)?;
    let path = dir.join("preview.png");
    let geometry = format!("{x},{y} {width}x{height}");
    let scale = format!("{:.4}", preview_scale(width, height));
    let Some(path_string) = path.to_str() else {
        let _ = std::fs::remove_dir(&dir);
        return Err(PreviewFailure::Unavailable);
    };
    let spawned = std::process::Command::new("/usr/bin/grim")
        .args(["-g", geometry.as_str(), "-s", scale.as_str(), path_string])
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn();
    let mut child = match spawned {
        Ok(child) => child,
        Err(_) => {
            let _ = std::fs::remove_dir(&dir);
            return Err(PreviewFailure::Unavailable);
        }
    };
    loop {
        match child.try_wait() {
            Err(_) => {
                let _ = child.kill();
                let _ = child.wait();
                let _ = std::fs::remove_file(&path);
                let _ = std::fs::remove_dir(&dir);
                return Err(PreviewFailure::Unavailable);
            }
            Ok(Some(status)) if status.success() => return Ok(path),
            Ok(Some(_)) => {
                let _ = std::fs::remove_file(&path);
                let _ = std::fs::remove_dir(&dir);
                return Err(PreviewFailure::Unavailable);
            }
            Ok(None) if Instant::now() >= deadline => {
                let _ = child.kill();
                let _ = child.wait();
                let _ = std::fs::remove_file(&path);
                let _ = std::fs::remove_dir(&dir);
                return Err(PreviewFailure::DeadlineExceeded);
            }
            Ok(None) => std::thread::sleep(Duration::from_millis(10)),
        }
    }
}

fn load_preview(path: &Path, deadline: Instant) -> Result<CompanionAsset, PreviewFailure> {
    if Instant::now() >= deadline {
        return Err(PreviewFailure::DeadlineExceeded);
    }
    let metadata = std::fs::metadata(path).map_err(|_| PreviewFailure::InvalidSource)?;
    if metadata.len() == 0 || metadata.len() > PREVIEW_MAX_BYTES {
        return Err(PreviewFailure::InvalidSource);
    }
    let bytes = std::fs::read(path).map_err(|_| PreviewFailure::InvalidSource)?;
    if Instant::now() >= deadline {
        return Err(PreviewFailure::DeadlineExceeded);
    }
    let reader = image::ImageReader::new(std::io::Cursor::new(&bytes))
        .with_guessed_format()
        .map_err(|_| PreviewFailure::InvalidSource)?;
    let (source_width, source_height) = reader
        .into_dimensions()
        .map_err(|_| PreviewFailure::InvalidSource)?;
    if source_width == 0
        || source_height == 0
        || source_width > PREVIEW_MAX_SOURCE_PX
        || source_height > PREVIEW_MAX_SOURCE_PX
        || u64::from(source_width) * u64::from(source_height)
            > u64::from(PREVIEW_MAX_SOURCE_PX) * u64::from(PREVIEW_MAX_SOURCE_PX)
    {
        return Err(PreviewFailure::InvalidSource);
    }
    let image = image::load_from_memory(&bytes).map_err(|_| PreviewFailure::InvalidSource)?;
    encode_preview(&image, deadline)
}

fn encode_preview(
    source: &image::DynamicImage,
    deadline: Instant,
) -> Result<CompanionAsset, PreviewFailure> {
    let mut max_dimension = source.width().max(source.height()).min(PREVIEW_MAX_PX);
    for _ in 0..PREVIEW_MAX_ENCODE_ATTEMPTS {
        if Instant::now() >= deadline {
            return Err(PreviewFailure::DeadlineExceeded);
        }
        let image = source
            .thumbnail(max_dimension.max(1), max_dimension.max(1))
            .to_rgba8();
        let width = image.width();
        let height = image.height();
        let mut encoded = Vec::new();
        image
            .write_to(
                &mut std::io::Cursor::new(&mut encoded),
                image::ImageFormat::Png,
            )
            .map_err(|_| PreviewFailure::InvalidSource)?;
        if encoded.len() <= PREVIEW_MAX_OUTPUT_BYTES {
            return Ok(CompanionAsset {
                kind: "visible_window_crop".into(),
                mime_type: "image/png".into(),
                data_base64: base64::engine::general_purpose::STANDARD.encode(encoded),
                width,
                height,
            });
        }
        if max_dimension <= 1 {
            break;
        }
        max_dimension = (max_dimension.saturating_mul(3) / 4).max(1);
    }
    Err(PreviewFailure::OutputBudgetExceeded)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_asset(data: &str) -> CompanionAsset {
        CompanionAsset {
            kind: "app_icon".into(),
            mime_type: "image/png".into(),
            data_base64: data.into(),
            width: 1,
            height: 1,
        }
    }

    #[test]
    fn content_address_is_stable_and_distinguishes_payloads() {
        assert_eq!(asset_digest(b"same"), asset_digest(b"same"));
        assert_ne!(asset_digest(b"same"), asset_digest(b"different"));
        assert_ne!(asset_digest(b"a"), asset_digest(b"aa"));
    }

    #[test]
    fn content_cache_reuses_entries_and_stays_within_count_and_byte_bounds() {
        let mut cache = BoundedAssetCache::new(2, 8);
        let first = asset_digest(b"first");
        let second = asset_digest(b"second");
        let third = asset_digest(b"third");
        cache.insert(first, test_asset("1234"));
        cache.insert(second, test_asset("5678"));
        assert_eq!(cache.get(first).unwrap().data_base64, "1234");
        cache.insert(third, test_asset("9"));
        assert!(cache.entries.len() <= 2);
        assert!(cache.total_bytes() <= 8);
        assert_eq!(cache.get(third).unwrap().data_base64, "9");
    }

    #[test]
    fn rejects_path_traversal_and_shell_like_names() {
        for value in ["", "/tmp/icon", "../icon", "foo bar", "foo;rm", "foo\\bar"] {
            assert!(safe_name(value).is_none(), "accepted {value:?}");
        }
        assert_eq!(safe_name("Firefox.desktop"), Some("firefox".into()));
    }

    #[test]
    fn rejects_malformed_or_oversized_png_headers_before_decode() {
        let mut png = b"\x89PNG\r\n\x1a\n".to_vec();
        png.extend_from_slice(&13u32.to_be_bytes());
        png.extend_from_slice(b"IHDR");
        png.extend_from_slice(&10_000u32.to_be_bytes());
        png.extend_from_slice(&10_000u32.to_be_bytes());
        png.extend_from_slice(&[8, 6, 0, 0, 0]);
        png.extend_from_slice(&[0; 4]);
        assert!(safe_source_dimensions(&png).is_none());
        assert!(safe_source_dimensions(b"not an image").is_none());
    }

    #[test]
    fn adaptive_preview_encoding_handles_deterministic_high_entropy_png() {
        use std::sync::atomic::{AtomicU64, Ordering};

        let width = 512u32;
        let height = 288u32;
        let mut state = 0x9e37_79b9u32;
        let mut pixels = Vec::with_capacity((width * height * 4) as usize);
        for _ in 0..(width * height) {
            state ^= state << 13;
            state ^= state >> 17;
            state ^= state << 5;
            pixels.extend_from_slice(&[state as u8, (state >> 8) as u8, (state >> 16) as u8, 255]);
        }
        let source = image::DynamicImage::ImageRgba8(
            image::RgbaImage::from_raw(width, height, pixels).expect("test pixels"),
        );
        let mut source_png = Vec::new();
        source
            .write_to(
                &mut std::io::Cursor::new(&mut source_png),
                image::ImageFormat::Png,
            )
            .expect("encode source png");
        assert!(source_png.len() > PREVIEW_MAX_OUTPUT_BYTES);

        static NEXT_PATH: AtomicU64 = AtomicU64::new(0);
        let path = std::env::temp_dir().join(format!(
            "lumina-companion-preview-regression-{}-{}-{}.png",
            std::process::id(),
            std::thread::current().name().unwrap_or("test"),
            NEXT_PATH.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::write(&path, source_png).expect("write source png");
        let asset = load_preview(&path, Instant::now() + Duration::from_secs(5))
            .expect("high entropy preview should adapt");
        let _ = std::fs::remove_file(&path);

        let encoded = base64::engine::general_purpose::STANDARD
            .decode(asset.data_base64)
            .expect("asset base64");
        assert!(encoded.len() <= PREVIEW_MAX_OUTPUT_BYTES);
        assert!(asset.width < width || asset.height < height);
        assert_eq!(
            u64::from(asset.width) * u64::from(height),
            u64::from(asset.height) * u64::from(width),
            "adaptive resize must preserve aspect ratio"
        );
        let decoded = image::load_from_memory(&encoded).expect("encoded preview");
        assert_eq!(
            (decoded.width(), decoded.height()),
            (asset.width, asset.height)
        );
    }

    #[test]
    fn preview_encoding_honors_expired_deadline() {
        let source = image::DynamicImage::new_rgba8(32, 32);
        let deadline = Instant::now() - Duration::from_millis(1);
        assert_eq!(
            encode_preview(&source, deadline),
            Err(PreviewFailure::DeadlineExceeded)
        );
    }

    #[test]
    fn preview_is_discarded_when_focused_window_geometry_changes() {
        let before = serde_json::json!({"address":"0xabc","at":[1,2],"size":[300,200]});
        assert!(same_window(Some(&before), Some(&before)));
        assert!(!same_window(
            Some(&before),
            Some(&serde_json::json!({"address":"0xabc","at":[1,2],"size":[301,200]}))
        ));
        assert!(!same_window(Some(&before), None));
    }

    #[cfg(target_os = "linux")]
    #[test]
    fn preview_scale_and_monitor_transform_preserve_full_crop() {
        assert!((preview_scale(1920, 1080) - 0.266).abs() < 0.01);
        assert!((preview_scale(400, 300) - 1.0).abs() < f32::EPSILON);
        let active = serde_json::json!({"at":[0,0],"size":[500,300],"address":"0x1"});
        let monitors =
            serde_json::json!([{"x":0,"y":0,"width":2560,"height":1440,"scale":2.0,"transform":1}]);
        let crop = visible_crop_geometry(Some(&active), Some(&monitors)).unwrap();
        assert_eq!(crop, (0, 0, 500, 300));
    }
}
