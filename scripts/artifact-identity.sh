#!/usr/bin/env bash
# Record local source/toolchain/artifact identity without building or fetching.
#
# This collector is intentionally observation-only. It never invokes Cargo's
# build/run commands, Gradle, package managers, or network tools.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
OUTPUT="$ROOT/dist/artifact-identity.json"
ARTIFACT_SPECS=()

usage() {
  sed -n '2,10p' "$0"
  cat <<'EOF'

Usage:
  scripts/artifact-identity.sh [--root DIR] [--output FILE] \
    --artifact NAME=PATH [--artifact NAME=PATH ...]

The output is a stable JSON observation of the current checkout. NAME=PATH
may be repeated; paths must be files inside --root. The collector also records
known Android JNI and UniFFI generated-binding identities when present.
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --root)
      ROOT="$(cd "${2:?--root requires a directory}" && pwd)"
      shift
      ;;
    --output)
      OUTPUT="${2:?--output requires a file}"
      shift
      ;;
    --artifact)
      ARTIFACT_SPECS+=("${2:?--artifact requires NAME=PATH}")
      shift
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
  shift
done

if ((${#ARTIFACT_SPECS[@]} == 0)); then
  echo "FAIL: at least one --artifact NAME=PATH is required" >&2
  usage >&2
  exit 2
fi

case "$OUTPUT" in
  /*) ;;
  *) OUTPUT="$ROOT/$OUTPUT" ;;
esac

python3 - "$ROOT" "$OUTPUT" "${ARTIFACT_SPECS[@]}" <<'PY'
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path


root = Path(sys.argv[1]).resolve()
output = Path(sys.argv[2]).resolve()
specs = sys.argv[3:]


def run_git(*args):
    result = subprocess.run(
        ["git", "-C", str(root), *args],
        check=True,
        capture_output=True,
        text=True,
    )
    return result.stdout.strip()


def inside(path):
    path = path.resolve()
    try:
        path.relative_to(root)
    except ValueError:
        raise SystemExit(f"FAIL: path is outside --root: {path}")
    return path


def relative(path):
    return path.relative_to(root).as_posix()


def digest_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def file_record(path):
    path = inside(path)
    if not path.is_file():
        raise SystemExit(f"FAIL: expected a regular file: {relative(path)}")
    return {
        "path": relative(path),
        "size_bytes": path.stat().st_size,
        "sha256": digest_file(path),
    }


def tree_records(path):
    path = inside(path)
    if not path.is_dir():
        return []
    return [file_record(candidate) for candidate in sorted(path.rglob("*")) if candidate.is_file()]


def records_digest(records):
    payload = "".join(f"{record['sha256']}  {record['path']}\n" for record in records)
    return hashlib.sha256(payload.encode("utf-8")).hexdigest() if records else None


def command_version(command):
    try:
        result = subprocess.run(
            command,
            cwd=root,
            check=False,
            capture_output=True,
            text=True,
        )
    except OSError:
        return {"available": False, "version": None, "source": " ".join(command)}
    version = (result.stdout or result.stderr).strip().splitlines()
    return {
        "available": result.returncode == 0 and bool(version),
        "version": version[0] if result.returncode == 0 and version else None,
        "source": " ".join(command),
    }


def gradle_wrapper():
    path = root / "gradle/wrapper/gradle-wrapper.properties"
    if not path.is_file():
        return {"available": False, "version": None, "source": relative(path)}
    text = path.read_text(encoding="utf-8")
    match = re.search(r"distributionUrl=.*gradle-([0-9][^/-]*)-(?:bin|all)\.zip", text)
    version = match.group(1) if match else None
    return {
        "available": version is not None,
        "version": version,
        "source": relative(path),
        "distribution_url": next(
            (line.split("=", 1)[1].replace(r"\:", ":") for line in text.splitlines()
             if line.startswith("distributionUrl=")),
            None,
        ),
        "execution": "not-run",
    }


def git_sha256(data):
    return hashlib.sha256(data).hexdigest() if data else None


status = run_git("status", "--porcelain=v1", "--untracked-files=all")
tracked_diff = subprocess.run(
    ["git", "-C", str(root), "diff", "--binary", "HEAD"],
    check=True,
    capture_output=True,
).stdout
untracked = [
    line
    for line in run_git("ls-files", "--others", "--exclude-standard").splitlines()
    if line
]

artifacts = []
names = set()
for spec in specs:
    name, separator, raw_path = spec.partition("=")
    if not separator:
        raw_path = name
        name = Path(raw_path).name
    if not name or not raw_path:
        raise SystemExit(f"FAIL: invalid artifact specification: {spec!r}")
    if name in names:
        raise SystemExit(f"FAIL: duplicate artifact name: {name}")
    names.add(name)
    artifact_path = Path(raw_path)
    if not artifact_path.is_absolute():
        artifact_path = root / artifact_path
    record = file_record(artifact_path)
    record["name"] = name
    artifacts.append(record)
artifacts.sort(key=lambda record: record["name"])

abi_records = []
abi_root = root / "shared/engine/src/androidMain/jniLibs"
if abi_root.is_dir():
    for path in sorted(abi_root.rglob("*")):
        if path.is_file():
            record = file_record(path)
            relative_to_abi = path.relative_to(abi_root)
            record["abi"] = relative_to_abi.parts[0] if relative_to_abi.parts else "unknown"
            record["scope"] = "android-jni"
            abi_records.append(record)

host_native_root = root / "rust/target/release"
if host_native_root.is_dir():
    for path in sorted(host_native_root.iterdir()):
        if path.is_file() and (
            path.name.startswith("liblumina_ffi.") or path.name == "lumina_ffi.dll"
        ):
            record = file_record(path)
            record["scope"] = "host-release"
            abi_records.append(record)
abi_records.sort(key=lambda record: (record["scope"], record["path"]))

generation_root = root / "shared/engine/generated/uniffi"
generation_files = tree_records(generation_root)
generation_inputs = []
for path in (
    root / "scripts/build-rust.sh",
    root / "scripts/build-rust-mobile.sh",
    root / "scripts/bindgen-kotlin.sh",
    root / "scripts/release-metadata.sh",
    root / "rust/Cargo.toml",
    root / "rust/Cargo.lock",
):
    if path.is_file():
        generation_inputs.append(file_record(path))
generation_inputs.sort(key=lambda record: record["path"])
generation_identity_records = generation_inputs + generation_files

ios_source_root = root / "shared/engine/lumina-ffi-ios/Sources"
ios_xcframework_root = root / "shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework"
ios_source_files = [
    file_record(path)
    for path in sorted(ios_source_root.iterdir())
    if path.is_file() and path.suffix in {".swift", ".h", ".modulemap"}
] if ios_source_root.is_dir() else []
ios_xcframework_files = tree_records(ios_xcframework_root)
ios_mismatches = []
ios_slices = {}
if ios_xcframework_root.is_dir():
    source_by_name = {record["path"].rsplit("/", 1)[-1]: record for record in ios_source_files}
    for slice_name in ("ios-arm64", "ios-arm64-simulator"):
        headers_root = ios_xcframework_root / slice_name / "Headers"
        header_records = tree_records(headers_root)
        header_by_name = {record["path"].rsplit("/", 1)[-1]: record for record in header_records}
        missing = sorted(set(source_by_name) - set(header_by_name))
        if missing:
            ios_mismatches.append(f"{slice_name}:missing=" + ",".join(missing))
        for name, source_record in source_by_name.items():
            header_record = header_by_name.get(name)
            if header_record and header_record["sha256"] != source_record["sha256"]:
                ios_mismatches.append(f"{slice_name}:stale={name}")
        binary = ios_xcframework_root / slice_name / "liblumina_ffi.a"
        binary_bytes = binary.read_bytes() if binary.is_file() else b""
        ios_slices[slice_name] = {
            "binary": file_record(binary) if binary.is_file() else None,
            "contract_symbol_present": b"ffi_lumina_ffi_uniffi_contract_version" in binary_bytes,
            "headers": header_records,
            "headers_sha256": records_digest(header_records),
        }
ios_status = (
    "aligned" if ios_source_files and ios_xcframework_files and not ios_mismatches
    else "stale" if ios_source_files and ios_xcframework_files
    else "missing"
)

manifest = {
    "schema": "luminaflex.artifact-identity/v1",
    "collection": {
        "mode": "local-filesystem-observation-only",
        "build_status": "not-recorded",
        "network_access": "not-used-by-collector",
        "notes": "This manifest does not assert that a build, test, packaging, or signing step ran.",
    },
    "source": {
        "commit": run_git("rev-parse", "HEAD"),
        "root": ".",
        "worktree_dirty": bool(status),
        "tracked_diff_sha256": git_sha256(tracked_diff),
        "untracked_paths": untracked,
    },
    "toolchain": {
        "cargo": command_version(["cargo", "--version"]),
        "rustc": command_version(["rustc", "--version"]),
        "gradle": gradle_wrapper(),
    },
    "identity": {
        "abi": {
            "files": abi_records,
            "sha256": records_digest(abi_records),
        },
        "generation": {
            "name": "uniffi-kotlin",
            "output": relative(generation_root),
            "status": "present" if generation_root.is_dir() else "absent",
            "files": generation_files,
            "output_sha256": records_digest(generation_files),
            "inputs": generation_inputs,
            "sha256": records_digest(generation_identity_records),
        },
        "ios": {
            "status": ios_status,
            "source": {
                "output": relative(ios_source_root),
                "files": ios_source_files,
                "sha256": records_digest(ios_source_files),
            },
            "xcframework": {
                "output": relative(ios_xcframework_root),
                "files": ios_xcframework_files,
                "sha256": records_digest(ios_xcframework_files),
                "slices": ios_slices,
            },
            "mismatches": ios_mismatches,
            "diagnostic": (
                "local iOS source/header/static-library consistency only; "
                "signing and device validation are unknown"
            ),
        },
    },
    "artifacts": artifacts,
}

output.parent.mkdir(parents=True, exist_ok=True)
output.write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n", encoding="utf-8")
print(f"artifact identity manifest: {output}")
PY
