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
    let path = Path::new(
        "/usr/share/icons/Papirus/24x24/apps/chrome-cmkncekebbebpfilplodngbpllndjkfo-Default.svg",
    );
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
        super::desktop_entry_score("chrome-launchpad.37signals.com__-Default", &entry).is_some()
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
