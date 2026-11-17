#!/usr/bin/env bash
# Check local documentation contracts without network access or production builds.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

python3 - "$ROOT" <<'PY'
import json
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import unquote, urlsplit

root = Path(sys.argv[1]).resolve()

required_files = [
    "README.md",
    "docs/CONTRIBUTING.md",
    "docs/ARCHITECTURE.md",
    "docs/CONTRIBUTOR_OPERATOR_GUIDE.md",
    "docs/DISTRIBUTION.md",
    "docs/REPOSITORY_MAP.md",
    "app/web/extension/README.md",
]
for relative in required_files:
    path = root / relative
    if not path.is_file():
        raise SystemExit(f"FAIL: required documentation is missing: {relative}")

markdown = []
tracked = subprocess.run(
    ["git", "ls-files", "*.md"],
    cwd=root,
    check=True,
    capture_output=True,
    text=True,
).stdout.splitlines()
for relative in tracked:
    path = root / relative
    if path.is_file():
        markdown.append(path)

def slug(text):
    text = re.sub(r"<[^>]+>", "", text)
    text = re.sub(r"[`*_~]", "", text)
    text = re.sub(r"[^\w\s-]", "", text, flags=re.UNICODE)
    return re.sub(r"\s+", "-", text.strip().lower())

link_pattern = re.compile(r"(?<!!)\[[^\]]+\]\(([^)]+)\)")
missing_links = []
unbalanced_fences = []
for path in markdown:
    text = path.read_text(encoding="utf-8")
    fence = None
    for line in text.splitlines():
        fence_match = re.match(r"^\s*(`{3,}|~{3,})", line)
        if fence_match:
            marker = fence_match.group(1)[0]
            if fence is None:
                fence = marker
            elif marker == fence:
                fence = None
    if fence is not None:
        unbalanced_fences.append(str(path.relative_to(root)))

    for raw_target in link_pattern.findall(text):
        target = raw_target.strip().strip("<>")
        parsed = urlsplit(target)
        if parsed.scheme or target.startswith("//"):
            continue
        target_path = unquote(parsed.path)
        if target_path:
            candidate = (path.parent / target_path).resolve()
            try:
                candidate.relative_to(root)
            except ValueError:
                missing_links.append(f"{path.relative_to(root)} -> {target} (outside repository)")
                continue
            if not candidate.is_file() and not candidate.is_dir():
                missing_links.append(f"{path.relative_to(root)} -> {target}")
                continue
            anchor_path = candidate
        else:
            anchor_path = path
        if parsed.fragment:
            anchor = unquote(parsed.fragment)
            if not anchor_path.is_file():
                missing_links.append(f"{path.relative_to(root)} -> {target} (anchor requires a file)")
                continue
            lines = anchor_path.read_text(encoding="utf-8").splitlines()
            line_span = re.fullmatch(r"L([1-9][0-9]*)(?:-L([1-9][0-9]*))?", anchor)
            if target_path and line_span:
                first = int(line_span[1])
                last = int(line_span[2] or line_span[1])
                if not 1 <= first <= last <= len(lines):
                    missing_links.append(f"{path.relative_to(root)} -> {target} (line outside file)")
                continue
            anchors = set()
            for line in lines:
                heading_match = re.match(r"^#{1,6}\s+(.+?)\s*#*\s*$", line)
                if heading_match:
                    anchors.add(slug(heading_match.group(1)))
            if anchor.lower() not in anchors:
                missing_links.append(f"{path.relative_to(root)} -> {target} (missing anchor)")

if unbalanced_fences:
    raise SystemExit("FAIL: unbalanced Markdown fence(s): " + ", ".join(unbalanced_fences))
if missing_links:
    raise SystemExit("FAIL: broken local Markdown link(s):\n  " + "\n  ".join(missing_links))

map_text = (root / "docs/REPOSITORY_MAP.md").read_text(encoding="utf-8")
required_map_tokens = [
    "settings.gradle.kts",
    "rust/Cargo.toml",
    "./scripts/build-rust.sh",
    "./scripts/build-rust-mobile.sh",
    "make test",
    "./scripts/package-desktop.sh",
    "docker compose -f deploy/compose.yml up --build",
    "app/web/extension",
    "MOBILE_SCOPE=android",
    ":shared:eventlog",
    "unknown",
]
for token in required_map_tokens:
    if token not in map_text:
        raise SystemExit(f"FAIL: repository map is missing required contract text: {token}")

settings = (root / "settings.gradle.kts").read_text(encoding="utf-8")
map_required_modules = [
    ":shared:domain", ":shared:engine", ":shared:network", ":shared:connectivity",
    ":shared:plugins", ":shared:ui", ":shared:eventlog", ":app:android",
    ":app:desktop", ":app:ios", ":host-agent",
]
for module in map_required_modules:
    if f'include("{module}")' not in settings:
        raise SystemExit(f"FAIL: expected Gradle module is absent from settings: {module}")
    if module not in map_text:
        raise SystemExit(f"FAIL: repository map omits Gradle module: {module}")
if 'project(":shared:eventlog").projectDir = file("app/eventlog")' not in settings:
    raise SystemExit("FAIL: eventlog projectDir override changed unexpectedly")
if "app/eventlog" not in map_text:
    raise SystemExit("FAIL: repository map omits the eventlog source override")

manifest_path = root / "app/web/extension/manifest.json"
manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
if manifest.get("manifest_version") != 3:
    raise SystemExit("FAIL: extension is not Manifest V3")
if manifest.get("background", {}).get("service_worker") != "background.js":
    raise SystemExit("FAIL: extension background service worker contract changed")
if manifest.get("action", {}).get("default_popup") != "popup.html":
    raise SystemExit("FAIL: extension popup contract changed")
if "storage" not in manifest.get("permissions", []):
    raise SystemExit("FAIL: extension storage permission is missing")
if manifest.get("host_permissions") or manifest.get("optional_host_permissions"):
    raise SystemExit("FAIL: extension requests host permissions for a tab-only workflow")

for relative in ("app/web/extension/popup.js", "app/web/extension/background.js"):
    source = (root / relative).read_text(encoding="utf-8")
    if relative.endswith(("popup.js", "background.js")):
        if 'from "./connection.js"' not in source or "buildConnectUrl(" not in source:
            raise SystemExit("FAIL: extension no longer uses validated connection URL builder")
        source += (root / "app/web/extension/connection.js").read_text(encoding="utf-8")
    for token in ("chrome.storage.sync", 'searchParams.set("connect", "1")', "viewerUrl", "host"):
        if token not in source:
            raise SystemExit(f"FAIL: extension source {relative} omits contract token: {token}")
connect_source = (root / "app/web/src/connect.js").read_text(encoding="utf-8")
for token in ('params.get("host")', 'params.get("connect")', 'url.searchParams.set("host"'):
    if token not in connect_source:
        raise SystemExit(f"FAIL: web viewer no longer consumes extension URL contract: {token}")

print(f"docs check OK — {len(markdown)} Markdown files, local links/fences, module map, and extension contract")
PY
