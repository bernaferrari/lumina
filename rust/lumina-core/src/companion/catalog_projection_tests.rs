use super::*;

fn desktop() -> DesktopCompanionSnapshot {
    serde_json::from_value(serde_json::json!({
        "schema":1,"supported":true,"video_enabled":true,
        "workspaces":[],"windows":[],"shortcuts":[],
        "menu":[{"id":"app","label":"App"}],
        "capabilities":["remote_navigation"],"generation":7,"revision":10
    }))
    .unwrap()
}

#[test]
fn acknowledged_catalog_omits_static_sections_but_keeps_fresh_desktop_tokens() {
    let mut first = desktop();
    first.project_catalog(None).unwrap();
    let revision = first.catalog_revision.clone().unwrap();
    assert!(!first.catalog_unchanged);
    assert_eq!(first.menu.len(), 1);
    let mut next = desktop();
    next.revision = 11;
    next.locked = true;
    next.workspaces.push(CompanionWorkspace {
        id: 2,
        name: "Work".into(),
        active: true,
        windows: 3,
        monitor: None,
        layout: None,
        visible: false,
    });
    next.project_catalog(Some(&revision)).unwrap();
    assert!(next.catalog_unchanged);
    assert_eq!(next.catalog_revision.as_deref(), Some(revision.as_str()));
    assert!(next.menu.is_empty());
    assert!(next.capabilities.is_empty());
    assert_eq!(next.revision, 11);
    assert!(next.locked);
    assert_eq!(next.workspaces[0].id, 2);
}

#[test]
fn changed_catalog_is_transmitted_and_unrequested_snapshots_remain_complete() {
    let mut first = desktop();
    let original = serde_json::to_value(&first).unwrap();
    assert!(original.get("catalog_revision").is_none());
    assert!(original.get("catalog_unchanged").is_none());
    first.project_catalog(None).unwrap();
    let mut changed = desktop();
    changed.menu[0].label = "New app".into();
    changed
        .project_catalog(first.catalog_revision.as_deref())
        .unwrap();
    assert!(!changed.catalog_unchanged);
    assert_ne!(changed.catalog_revision, first.catalog_revision);
    assert_eq!(changed.menu[0].label, "New app");
    let mut capabilities = desktop();
    capabilities.capabilities.push("paste_text".into());
    capabilities
        .project_catalog(first.catalog_revision.as_deref())
        .unwrap();
    assert!(!capabilities.catalog_unchanged);
    assert!(!capabilities.capabilities.is_empty());
}
