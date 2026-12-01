// Package the same public files as the web viewer's offline cache and release image.
use std::{env, fs, path::PathBuf};

fn main() {
    let web = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../app/web");
    let worker = fs::read_to_string(web.join("sw.js")).expect("read web viewer asset list");
    let mut source = String::from(
        "fn asset(path: &str) -> Option<(&'static str, &'static [u8])> { match path {\n",
    );
    let paths = worker
        .lines()
        .filter_map(|line| line.trim().strip_prefix("'")?.strip_suffix("',"));
    for path in paths
        .filter(|path| path.starts_with('/') && *path != "/")
        .chain(["/sw.js"])
    {
        let file = web.join(&path[1..]);
        let mime = match file.extension().and_then(|ext| ext.to_str()) {
            Some("html") => "text/html; charset=utf-8",
            Some("js") => "text/javascript; charset=utf-8",
            Some("css") => "text/css; charset=utf-8",
            Some("woff2") => "font/woff2",
            Some("png") => "image/png",
            Some("webmanifest") => "application/manifest+json",
            _ => panic!("missing public asset content type for {path}"),
        };
        println!("cargo:rerun-if-changed={}", file.display());
        source.push_str(&format!(
            "{path:?} => Some(({mime:?}, include_bytes!({file:?}))),\n"
        ));
    }
    source.push_str("_ => None, } }\n");
    fs::write(
        PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("assets.rs"),
        source,
    )
    .unwrap();
}
