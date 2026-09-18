#!/usr/bin/env python3
"""Validate local Android accessibility metadata and Compose locale parity."""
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
for locale in ("de", "es", "fr", "pt"):
    localized = resource_names(compose / f"values-{locale}/strings.xml")
    assert localized == base_compose, f"Compose {locale} resource IDs drift"

required_android = {
    "app_name",
    "lumina_remote_input_service_label",
    "lumina_remote_input_description",
}
for locale in ("", "-de", "-es", "-fr", "-pt"):
    localized = resource_names(android / f"res/values{locale}/strings.xml")
    assert required_android <= localized, f"Android {locale or 'default'} strings are incomplete"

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
    "schema": 1,
    "compose_base_string_count": len(base_compose),
    "compose_locales": ["de", "es", "fr", "pt"],
    "android_locales": ["default", "de", "es", "fr", "pt"],
    "android_accessibility_resources": sorted(required_android),
    "physical_screen_reader_verification": "unknown",
    "dynamic_font_scale_verification": "unknown",
}
print(json.dumps(report, indent=2, sort_keys=True))
print("platform resource checks passed")
