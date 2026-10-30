use super::*;
use serde_json::{Value, json};

fn icon(data: &str) -> Value {
    json!({
        "kind":"app_icon", "mime_type":"image/png", "data_base64":data,
        "width":64, "height":64, "hash":"0123456789abcdef0123456789abcdef00000003",
        "revision":"source:1"
    })
}

fn snapshot_response(asset: Value) -> CompanionResponse {
    serde_json::from_value(json!({
        "request_id":"asset-reference",
        "snapshot":{
            "schema":1, "supported":true, "video_enabled":true,
            "workspaces":[], "windows":[], "shortcuts":[], "capabilities":[],
            "menu":[{"id":"app", "label":"App", "icon":asset, "action":{"type":"menu_action", "target":"app:test"}}]
        }
    }))
    .unwrap()
}

#[test]
fn bounded_menu_icon_references_cross_the_native_validation_boundary() {
    let response = snapshot_response(icon(""));
    assert!(
        response.validate().is_ok(),
        "metadata must carry an icon reference without its PNG bytes"
    );
    let wire = serde_json::to_value(response).unwrap();
    assert!(
        wire["snapshot"]["menu"][0]["icon"]
            .get("data_base64")
            .is_none()
    );
}

#[test]
fn reference_validation_does_not_admit_paths_previews_or_unbounded_images() {
    for (field, value) in [
        ("hash", json!("/etc/passwd")),
        ("hash", Value::Null),
        ("mime_type", json!("image/svg+xml")),
        ("kind", json!("focused_preview")),
        ("width", json!(2048)),
    ] {
        let mut invalid = icon("");
        invalid[field] = value;
        assert!(
            snapshot_response(invalid).validate().is_err(),
            "invalid reference field {field}"
        );
    }
}

#[test]
fn populated_asset_batches_survive_native_response_reserialization() {
    let wire = json!({
        "request_id":"assets",
        "asset_batch":{"assets":[icon("AQID")], "deferred":[]}
    });
    let response: CompanionResponse = serde_json::from_value(wire.clone()).unwrap();
    assert!(response.validate().is_ok());
    let returned = serde_json::to_value(response).unwrap();
    assert_eq!(
        returned["asset_batch"], wire["asset_batch"],
        "the native bridge must retain the asset reply"
    );
}

#[test]
fn asset_loading_requires_view_permission_without_an_input_lease() {
    assert_eq!(
        CompanionActionKind::from_wire("assets").policy().permission,
        CompanionPermission::View
    );
}

#[test]
fn reference_projection_preserves_canonical_assets_and_menu_actions() {
    let full = snapshot_response(icon("AQID"));
    let mut sent = full.clone();
    sent.project_menu_asset_references();
    sent.validate().unwrap();
    let original = serde_json::to_value(full).unwrap();
    let wire = serde_json::to_value(sent).unwrap();
    assert_eq!(
        original["snapshot"]["menu"][0]["icon"]["data_base64"],
        "AQID"
    );
    assert_eq!(
        wire["snapshot"]["menu"][0]["id"],
        original["snapshot"]["menu"][0]["id"]
    );
    assert_eq!(
        wire["snapshot"]["menu"][0]["action"],
        original["snapshot"]["menu"][0]["action"]
    );
    assert_eq!(
        wire["snapshot"]["menu"][0]["icon"]["hash"],
        original["snapshot"]["menu"][0]["icon"]["hash"]
    );
    assert!(
        wire["snapshot"]["menu"][0]["icon"]
            .get("data_base64")
            .is_none()
    );
}

#[test]
fn batches_defer_known_icons_that_do_not_fit_and_reject_invalid_requests() {
    use assets::{CompanionAssetBatch, parse_hashes};
    for target in ["[]", "[\"/etc/passwd\"]", "{}"] {
        assert!(parse_hashes(Some(target)).is_err());
    }
    let first: CompanionAsset = serde_json::from_value(icon(&"AQID".repeat(10_000))).unwrap();
    let mut second = first.clone();
    second.hash = Some("0123456789abcdef0123456789abcdef00000004".into());
    let hashes = vec![first.hash.clone().unwrap(), second.hash.clone().unwrap()];
    let batch = CompanionAssetBatch::select(&hashes, |hash| {
        if Some(hash) == first.hash.as_deref() {
            Some(&first)
        } else {
            Some(&second)
        }
    })
    .unwrap();
    batch.validate().unwrap();
    assert_eq!(batch.assets, vec![first]);
    assert_eq!(batch.deferred, vec![hashes[1].clone()]);
    let malformed: CompanionResponse = serde_json::from_value(json!({
        "request_id":"empty-asset", "asset_batch":{"assets":[icon("")], "deferred":[]}
    }))
    .unwrap();
    assert!(
        malformed.validate().is_err(),
        "An asset reply cannot return another empty reference"
    );
}
