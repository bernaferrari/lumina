//! File transfer metadata and paths: start/chunk/list/download payloads, the
//! on-disk leaf name derived from wire fields, and home-relative path
//! resolution. Invariant: nothing a peer sends can name a path outside the
//! intended directory.
#![no_main]

use std::path::{Component, Path, PathBuf};
use std::sync::LazyLock;

use libfuzzer_sys::fuzz_target;
use lumina_core::control::{
    ControlMessage, FileStartPayload, MSG_FILE_CHUNK, MSG_FILE_DOWNLOAD_REQUEST, MSG_FILE_START,
    MSG_LIST_DIR,
};
use lumina_core::file_browser::{resolve_safe_path, validate_remote_file_path};
use lumina_core::file_transfer::incoming_leaf_name;

/// A canonical scratch home with a little structure for paths to resolve into.
static HOME: LazyLock<PathBuf> = LazyLock::new(|| {
    let home = std::env::temp_dir().join("lumina-fuzz-home");
    for dir in ["Documents/nested", ".ssh", "Library"] {
        std::fs::create_dir_all(home.join(dir)).expect("scratch home");
    }
    std::fs::write(home.join("Documents/report.pdf"), b"x").expect("scratch file");
    home.canonicalize().expect("canonical scratch home")
});

fuzz_target!(|data: &[u8]| {
    let Some((&mode, rest)) = data.split_first() else {
        return;
    };
    let kind = match mode % 4 {
        0 => MSG_FILE_START,
        1 => MSG_FILE_CHUNK,
        2 => MSG_LIST_DIR,
        _ => MSG_FILE_DOWNLOAD_REQUEST,
    };
    let message = ControlMessage {
        kind,
        payload: rest.to_vec(),
    };
    if let Ok(start) = message.parse_file_start() {
        check_leaf(&start);
    }
    if let Ok((transfer_id, _offset, _eof, data)) = message.parse_file_chunk() {
        assert!(!transfer_id.is_empty() && !transfer_id.chars().any(char::is_control));
        assert!(data.len() <= lumina_core::FILE_CHUNK_SIZE);
    }
    if let Ok(list) = message.parse_list_dir() {
        check_resolution(&list.path);
    }
    if let Ok(download) = message.parse_file_download_request() {
        check_resolution(&download.path);
    }
    // Leaf names from raw strings too, bypassing the start validation, since
    // the sanitizer is the last line of defence.
    if let Ok(text) = std::str::from_utf8(rest) {
        let (transfer_id, file_name) = text.split_once('\n').unwrap_or(("t", text));
        check_leaf(&FileStartPayload {
            transfer_id: transfer_id.into(),
            file_name: file_name.into(),
            total_bytes: 0,
            direction: "upload".into(),
            remote_path: None,
        });
        if text.len() <= 4096 {
            check_resolution(text);
        }
    }
});

/// The created file is always exactly one normal component inside its directory.
fn check_leaf(start: &FileStartPayload) {
    for custom_dir in [false, true] {
        let leaf = incoming_leaf_name(start, custom_dir);
        let components: Vec<_> = Path::new(&leaf).components().collect();
        assert!(
            matches!(components.as_slice(), [Component::Normal(_)]),
            "unsafe leaf {leaf:?} from {start:?}"
        );
        assert!(
            !leaf.contains(['/', '\\', '\0']),
            "separator in leaf {leaf:?}"
        );
        assert!(
            !leaf.chars().any(char::is_control),
            "control in leaf {leaf:?}"
        );
        let joined = HOME.join(&leaf);
        assert_eq!(joined.parent(), Some(HOME.as_path()));
    }
}

/// A resolved path stays inside home, has no parent components, and passes
/// the private-file policy it was checked against.
fn check_resolution(requested: &str) {
    if let Ok(resolved) = resolve_safe_path(requested, &HOME) {
        assert!(
            resolved.starts_with(&*HOME),
            "{requested:?} escaped to {resolved:?}"
        );
        assert!(
            !resolved
                .components()
                .any(|component| matches!(component, Component::ParentDir))
        );
        assert!(validate_remote_file_path(&resolved, &HOME).is_ok());
    }
}
