//! Bounded JSONC parser for Omarchy's menu definition files.

use std::io::Read;
use std::path::Path;

use serde_json::{Map, Value};

use super::{MAX_BYTES, valid_menu_id};

pub(super) fn read_jsonc(path: &Path) -> Option<Map<String, Value>> {
    let mut bytes = Vec::new();
    std::fs::File::open(path)
        .ok()?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    if bytes.len() as u64 > MAX_BYTES {
        return None;
    }
    parse_jsonc(std::str::from_utf8(&bytes).ok()?).ok()
}

pub(super) fn parse_jsonc(raw: &str) -> Result<Map<String, Value>, String> {
    let clean = strip_comments(raw.as_bytes())?;
    let json = strip_trailing_commas(&clean);
    let value: Value = serde_json::from_slice(&json).map_err(|e| e.to_string())?;
    let map = value
        .get("items")
        .filter(|v| v.is_object())
        .unwrap_or(&value)
        .as_object()
        .ok_or("menu must be an object")?;
    if map.len() > 1024 {
        return Err("menu has too many entries".into());
    }
    Ok(map
        .iter()
        .filter(|(id, n)| n.is_object() && valid_menu_id(id))
        .map(|(id, n)| (id.clone(), n.clone()))
        .collect())
}

fn strip_comments(bytes: &[u8]) -> Result<Vec<u8>, String> {
    let mut clean = Vec::with_capacity(bytes.len());
    let (mut i, mut quoted, mut escaped) = (0, false, false);
    while i < bytes.len() {
        let b = bytes[i];
        if quoted {
            clean.push(b);
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                quoted = false;
            }
            i += 1;
            continue;
        }
        if b == b'"' {
            quoted = true;
            clean.push(b);
            i += 1;
        } else if bytes.get(i..i + 2) == Some(b"//") {
            clean.push(b' ');
            i += 2;
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
        } else if bytes.get(i..i + 2) == Some(b"/*") {
            clean.push(b' ');
            i += 2;
            while i + 1 < bytes.len() && &bytes[i..i + 2] != b"*/" {
                i += 1;
            }
            if i + 1 >= bytes.len() {
                return Err("unterminated JSONC comment".into());
            }
            i += 2;
        } else {
            clean.push(b);
            i += 1;
        }
    }
    Ok(clean)
}

fn strip_trailing_commas(clean: &[u8]) -> Vec<u8> {
    let mut json = Vec::with_capacity(clean.len());
    let (mut quoted, mut escaped) = (false, false);
    for (i, &b) in clean.iter().enumerate() {
        if quoted {
            json.push(b);
            if escaped {
                escaped = false;
            } else if b == b'\\' {
                escaped = true;
            } else if b == b'"' {
                quoted = false;
            }
        } else if b == b'"' {
            quoted = true;
            json.push(b);
        } else if b == b','
            && clean[i + 1..]
                .iter()
                .find(|b| !b.is_ascii_whitespace())
                .is_some_and(|b| matches!(b, b'}' | b']'))
        {
        } else {
            json.push(b);
        }
    }
    json
}
