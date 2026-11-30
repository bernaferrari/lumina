#!/usr/bin/env bash
# Reject stale Android artifacts and incomplete exported APIs before packaging.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/native-build-env.sh"
JNI_ROOT="${LUMINA_ANDROID_JNI_ROOT:-$ROOT/shared/engine/src/androidMain/jniLibs}"

find_readelf() {
  if command -v llvm-readelf >/dev/null 2>&1; then
    command -v llvm-readelf
    return
  fi
  if command -v readelf >/dev/null 2>&1; then
    command -v readelf
    return
  fi

  local android_home="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  local ndk="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
  if [[ -n "$ndk" ]]; then
    find -L "$ndk/toolchains/llvm/prebuilt" -path '*/bin/llvm-readelf' -type f -print -quit
  elif [[ -d "$android_home/ndk" ]]; then
    find -L "$android_home/ndk" -path '*/toolchains/llvm/prebuilt/*/bin/llvm-readelf' -type f -print | sort -V | tail -1
  fi
}

READELF="$(find_readelf)"
if [[ -z "$READELF" ]]; then
  echo "error: llvm-readelf/readelf is required to verify Android JNI libraries" >&2
  exit 1
fi

python3 - "$ROOT" "$JNI_ROOT" "$READELF" <<'PY'
import os
from pathlib import Path
import re
import subprocess
import sys

root, jni_root, readelf = sys.argv[1:]
expected = tuple(os.environ[name].encode() for name in
                 ("LUMINA_SOURCE_REVISION", "LUMINA_BUILD_ID", "LUMINA_ABI_ID"))
identity = re.compile(rb"lumina-native-identity/v1\|([^|\x00]+)\|([^|\x00]+)\|([^|\x00]+)\x00")
bindings = Path(root) / "shared/engine/generated/uniffi/android/uniffi/lumina_ffi/lumina_ffi.kt"

def reject(message):
    sys.exit(f"error: {message}; regenerate with scripts/build-rust-mobile.sh")

if not bindings.is_file():
    reject("missing generated Kotlin bindings")
required = set(re.findall(r"\bexternal fun ((?:uniffi|ffi)_lumina_ffi_\w+)\b",
                          bindings.read_text()))
critical = {
    "uniffi_lumina_ffi_fn_func_runtime_identity",
    "uniffi_lumina_ffi_fn_func_create_host_invitation",
    "uniffi_lumina_ffi_fn_func_host_relay_authorization",
    "uniffi_lumina_ffi_fn_func_revoke_host_invitation",
    "uniffi_lumina_ffi_fn_func_configure_host_video",
    "uniffi_lumina_ffi_fn_func_host_take_keyframe_request",
    "uniffi_lumina_ffi_fn_method_nativehostinputadmission_is_current",
    "uniffi_lumina_ffi_fn_method_nativemobilevideodecoder_release",
    "uniffi_lumina_ffi_fn_method_nativeviewersession_webrtc_connect_viewer",
    "uniffi_lumina_ffi_fn_method_nativeviewersession_request_video_recovery",
    "uniffi_lumina_ffi_fn_constructor_nativevncsession_open",
    "uniffi_lumina_ffi_fn_method_nativerdpsession_disconnect",
    "uniffi_lumina_ffi_fn_method_rdpconnectattempt_connect",
}
if not critical.issubset(required):
    reject("generated Kotlin bindings omit current owned host/viewer APIs")

for abi in ("arm64-v8a", "x86_64"):
    library = Path(jni_root) / abi / "liblumina_ffi.so"
    if not library.is_file():
        reject(f"missing Android JNI library: {library}")
    stamps = {match.groups() for match in identity.finditer(library.read_bytes())}
    if stamps != {expected}:
        reject(f"{abi} native source/build/ABI identity does not match this build")
    environment = dict(os.environ, LC_ALL="C")
    listing = subprocess.check_output([readelf, "--dyn-syms", "--wide", str(library)],
                                      text=True, env=environment)
    headers = subprocess.check_output([readelf, "--program-headers", "--wide", str(library)],
                                      text=True, env=environment)
    alignments = []
    for line in headers.splitlines():
        fields = line.split()
        if fields and fields[0] == "LOAD":
            alignments.append(int(fields[-1], 16))
    if not alignments or min(alignments) < 0x4000:
        reject(f"{abi} has ELF LOAD alignment below 16 KB: {alignments}")
    print(f"verified Android JNI 16 KB ELF LOAD alignment ({', '.join(hex(value) for value in alignments)}): {abi}")
    exported = set()
    for line in listing.splitlines():
        fields = line.split()
        if len(fields) < 8 or not fields[0].endswith(":"):
            continue
        name = fields[7].split("@", 1)[0]
        if fields[6] == "UND":
            if name.startswith(("opus_", "vpx_")):
                reject(f"{abi} contains unresolved codec symbol: {name}")
        elif fields[4] in ("GLOBAL", "WEAK"):
            exported.add(name)
    for legacy in (
        "uniffi_lumina_ffi_fn_func_vnc_connect",
        "uniffi_lumina_ffi_fn_func_rdp_connect_config",
    ):
        if legacy in exported:
            reject(f"{abi} still exports removed legacy session API: {legacy}")
    missing = sorted(required - exported)
    if missing:
        reject(f"{abi} is missing exported Kotlin API: {missing[0]}")
    print(f"verified Android JNI identity and {len(required)} current API exports: {abi}")
PY
