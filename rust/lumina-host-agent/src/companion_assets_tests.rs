use super::*;

fn test_asset(data: &str) -> CompanionAsset {
    CompanionAsset {
        kind: "app_icon".into(),
        mime_type: "image/png".into(),
        data_base64: data.into(),
        width: 1,
        height: 1,
        hash: None,
        revision: None,
    }
}

#[test]
fn content_address_is_stable_and_distinguishes_payloads() {
    assert_eq!(asset_digest(b"same"), asset_digest(b"same"));
    assert_ne!(asset_digest(b"same"), asset_digest(b"different"));
    assert_ne!(asset_digest(b"a"), asset_digest(b"aa"));
}

#[test]
fn icon_png_preserves_pixels_with_a_smaller_cached_payload() {
    let pixels = image::RgbaImage::from_fn(64, 64, |x, y| {
        image::Rgba([
            (x * 4) as u8,
            (y * 4) as u8,
            ((x + y) * 2) as u8,
            if x < 8 || y < 8 { 0 } else { 255 },
        ])
    });
    let mut source = Vec::new();
    pixels
        .write_to(
            &mut std::io::Cursor::new(&mut source),
            image::ImageFormat::Png,
        )
        .unwrap();
    let asset = icon_from_bytes(&source, AssetVariant::Icon, "app_icon").unwrap();
    let encoded = base64::engine::general_purpose::STANDARD
        .decode(&asset.data_base64)
        .unwrap();
    assert_eq!(
        image::load_from_memory(&encoded).unwrap().to_rgba8(),
        pixels
    );
    assert_eq!((asset.width, asset.height), (64, 64));
    assert_eq!(asset.hash, Some(asset_digest(&encoded).hex()));
    assert!(
        encoded.len() < source.len() * 4 / 5,
        "lossless icon bytes {} must be smaller than fast PNG {}",
        encoded.len(),
        source.len()
    );
    assert_eq!(
        icon_from_bytes(&source, AssetVariant::Icon, "app_icon"),
        Some(asset)
    );
}

#[test]
fn content_cache_reuses_entries_and_stays_within_count_and_byte_bounds() {
    let mut cache = BoundedAssetCache::new(2, 16);
    let first = asset_digest(b"first");
    let second = asset_digest(b"second");
    let third = asset_digest(b"third");
    cache.insert(first, test_asset("1234"));
    cache.insert(second, test_asset("5678"));
    assert_eq!(cache.get(first).unwrap().data_base64, "1234");
    cache.insert(third, test_asset("9"));
    assert!(cache.content.len() <= 2);
    assert!(cache.total_bytes() <= 16);
    assert_eq!(cache.get(third).unwrap().data_base64, "9");
}

#[test]
fn named_cache_hits_are_revision_scoped_and_explicitly_invalidatable() {
    let mut cache = BoundedAssetCache::with_named_limit(4, 128, 4);
    let content = content_key(b"icon", AssetVariant::Icon);
    let asset = test_asset("aWNvbg==");
    cache.bind_named(
        "app:terminal".into(),
        "mtime:1".into(),
        content,
        asset.clone(),
    );
    assert_eq!(cache.get_named("app:terminal", "mtime:1"), Some(asset));
    assert!(cache.get_named("app:terminal", "mtime:2").is_none());
    cache.bind_named(
        "app:terminal".into(),
        "mtime:1".into(),
        content,
        test_asset("aWNvbg=="),
    );
    cache.invalidate_identity("app:terminal");
    assert!(cache.get_named("app:terminal", "mtime:1").is_none());

    cache.bind_named(
        "glyph:font:power".into(),
        "theme:light".into(),
        content,
        test_asset("aWNvbg=="),
    );
    cache.invalidate_prefix("glyph:");
    assert!(cache.get_named("glyph:font:power", "theme:light").is_none());
    assert!(cache.get_named("app:terminal", "mtime:1").is_none());
}

#[test]
fn cache_rejects_oversized_resident_assets_and_preserves_limits() {
    let mut cache = BoundedAssetCache::with_named_limit(2, 16, 2);
    let key = content_key(b"too-large", AssetVariant::Icon);
    let oversized = test_asset("x".repeat(32).as_str());
    assert!(!cache.insert_content(key, oversized));
    assert!(cache.content.is_empty());
    assert_eq!(cache.total_bytes(), 0);

    cache.insert(asset_digest(b"one"), test_asset("1234"));
    cache.insert(asset_digest(b"two"), test_asset("5678"));
    assert!(cache.content.len() <= 2);
    assert!(cache.total_bytes() <= 16);
}

#[test]
fn malformed_assets_are_rejected_before_image_decode() {
    assert!(icon_from_bytes(b"not an image", AssetVariant::Icon, "app_icon").is_none());
    let oversized = vec![0u8; MAX_ICON_BYTES as usize + 1];
    assert!(icon_from_bytes(&oversized, AssetVariant::Icon, "app_icon").is_none());
    assert!(read_bounded(std::io::Cursor::new([0u8; 9]), 8).is_none());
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

#[test]
fn preview_uses_largest_visible_area_and_breaks_ties_by_window_monitor() {
    let mut active = serde_json::json!({"at":[-8,100],"size":[808,400],"monitor":1});
    let left = serde_json::json!({"id":0,"x":-1280,"y":0,"width":1600,"height":900,"scale":1.25});
    let right = serde_json::json!({"id":1,"x":0,"y":0,"width":1920,"height":1080});
    let disabled = serde_json::json!({"disabled":true,"x":-100,"y":0,"width":1920,"height":1080});
    let monitors = serde_json::json!([disabled, left, right]);
    assert_eq!(
        visible_crop_geometry(Some(&active), Some(&monitors)),
        Some((0, 100, 800, 400))
    );
    active["at"] = serde_json::json!([-404, 100]);
    let reversed = serde_json::json!([right, left]);
    for outputs in [&monitors, &reversed] {
        assert_eq!(
            visible_crop_geometry(Some(&active), Some(outputs)),
            Some((0, 100, 404, 400))
        );
    }
    active["at"] = serde_json::json!([-2000, 100]);
    assert_eq!(
        visible_crop_geometry(Some(&active), Some(&monitors)),
        Some((-1280, 100, 88, 400))
    );
    active["size"] = serde_json::json!([-1, 400]);
    assert!(visible_crop_geometry(Some(&active), Some(&monitors)).is_none());
}
