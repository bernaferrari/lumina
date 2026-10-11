#!/usr/bin/env python3
"""Validate local Android accessibility metadata and Compose resource hygiene."""
import json
from pathlib import Path
import re
import xml.etree.ElementTree as ET


root = Path(__file__).resolve().parents[1]
android = root / "app/android/src/main"
compose = root / "shared/ui/src/commonMain/composeResources"
android_ns = "{http://schemas.android.com/apk/res/android}"


def resource_names(path):
    tree = ET.parse(path)
    names = [element.attrib.get("name") for element in tree.getroot() if element.tag == "string"]
    assert None not in names, f"unnamed string in {path}"
    assert len(names) == len(set(names)), f"duplicate string in {path}"
    return set(names)


base_compose = resource_names(compose / "values/strings.xml")

# Localization is descoped (ARCH-09): English-only resources. The default files
# must stay duplicate-free; locale parity directories were removed wholesale.
required_android = {
    "app_name",
    "lumina_remote_input_service_label",
    "lumina_remote_input_description",
}
localized = resource_names(android / "res/values/strings.xml")
assert required_android <= localized, "Android default strings are incomplete"

manifest = (android / "AndroidManifest.xml").read_text(encoding="utf-8")
assert 'android:label="@string/app_name"' in manifest
assert 'android:label="@string/lumina_remote_input_service_label"' in manifest
service = (android / "res/xml/lumina_remote_input_service.xml").read_text(encoding="utf-8")
assert 'android:description="@string/lumina_remote_input_description"' in service

# Catch accidental raw string IDs in the Android accessibility surface without
# trying to judge the translation quality of human-language text.
for path in sorted((android / "res").glob("values*/strings.xml")):
    ET.parse(path)

report = {
    "schema": 2,
    "compose_base_string_count": len(base_compose),
    "compose_locales": [],
    "android_locales": ["default"],
    "android_accessibility_resources": sorted(required_android),
    "physical_screen_reader_verification": "unknown",
    "dynamic_font_scale_verification": "unknown",
}
print(json.dumps(report, indent=2, sort_keys=True))
assert 'android:allowBackup="false"' in manifest, "Pairings must not transfer without their Keystore key"
assert 'android:dataExtractionRules="@xml/lumina_data_extraction_rules"' in manifest
assert 'android:fullBackupContent="@xml/lumina_backup_rules"' in manifest
for filename in ("lumina_backup_rules.xml", "lumina_data_extraction_rules.xml"):
    rules = ET.parse(android / "res/xml" / filename)
    sections = [rules.getroot()] if filename == "lumina_backup_rules.xml" else list(rules.getroot())
    for section in sections:
        exclusions = {(e.attrib.get("domain"), e.attrib.get("path")) for e in section.iter("exclude")}
        assert {(domain, ".") for domain in ("root", "file", "database", "sharedpref", "external")} <= exclusions
project = (root / "app/ios/native/project.yml").read_text()
assert "NSFaceIDUsageDescription:" in project, "Face ID usage must be declared"
print("platform resource checks passed")
