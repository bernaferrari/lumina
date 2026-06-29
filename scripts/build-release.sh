#!/usr/bin/env bash
#
# build-release.sh — Build LuminaFlex release binaries and stage a platform
# package for the *current* host into ./dist/.
#
#   macOS   → lumina-host-agent + lumina-relay, staged into a DMG
#   Linux   → full release build, staged into an AppImage (AppDir) structure
#   Windows → full release build, staged into an MSI structure (WiX if found)
#
# The version is read from rust/Cargo.toml ([workspace.package].version).
# Output names embed that version.
#
# Optional signing (macOS only):
#   CODESIGN_IDENTITY  "Developer ID Application: …" — if set, every staged
#                      binary is signed with `codesign`.
#
# Usage:
#   scripts/build-release.sh
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
MANIFEST="$ROOT_DIR/rust/Cargo.toml"

cd "$ROOT_DIR"

# ── helpers ──────────────────────────────────────────────────────────────────
log() { printf '\033[1;34m▶\033[0m %s\n' "$*"; }
err() { printf '\033[1;31m✖\033[0m %s\n' "$*" >&2; }

require() {
    command -v "$1" >/dev/null 2>&1 || { err "Required command not found: $1"; exit 1; }
}

# Read the workspace version from Cargo.toml.
read_version() {
    local ver
    ver=$(awk -F'"' '
        /^\[workspace\.package\]/ { in_pkg = 1; next }
        /^\[/                       { in_pkg = 0 }
        in_pkg && /^[[:space:]]*version[[:space:]]*=/ { print $2; exit }
    ' "$MANIFEST")
    if [[ -z "${ver:-}" ]]; then
        err "Could not determine workspace version from $MANIFEST"
        exit 1
    fi
    printf '%s' "$ver"
}

# Detect the host platform.
host_os() {
    case "$(uname -s)" in
        Darwin) echo macos   ;;
        Linux)  echo linux   ;;
        MINGW*|MSYS*|CYGWIN*|*Windows*) echo windows ;;
        *) err "Unsupported host: $(uname -s)"; exit 1 ;;
    esac
}

host_arch() {
    case "$(uname -m)" in
        arm64|aarch64) echo arm64 ;;
        x86_64|amd64)  echo x86_64 ;;
        *) echo "$(uname -m)" ;;
    esac
}

# ── build + stage per platform ───────────────────────────────────────────────

stage_macos() {
    local version="$1" arch="$2"
    log "Building release binaries for macOS ($arch)…"
    cargo build --release -p lumina-host-agent -p lumina-relay --manifest-path "$MANIFEST"

    local staging="$DIST/LuminaFlex-$version-macos-$arch"
    rm -rf "$staging"
    mkdir -p "$staging"

    local bin
    for bin in lumina-host-agent lumina-relay; do
        cp "$ROOT_DIR/rust/target/release/$bin" "$staging/$bin"
        sign_if_needed "$staging/$bin"
    done

    # DMG structure: build a real DMG when hdiutil is available (always on macOS),
    # otherwise leave the staging folder in place.
    local dmg="$DIST/LuminaFlex-$version-macos-$arch.dmg"
    if command -v hdiutil >/dev/null 2>&1; then
        log "Creating DMG…"
        # Symlink /Applications so users can drag-to-install.
        ln -sf /Applications "$staging/Applications"
        hdiutil create -volname "LuminaFlex $version" \
            -srcfolder "$staging" -ov -format UDZO "$dmg"
        log "Created $dmg"
    else
        err "hdiutil not found; left staging dir at $staging"
    fi
}

stage_linux() {
    local version="$1" arch="$2"
    log "Building release binaries for Linux ($arch)…"
    cargo build --release --manifest-path "$MANIFEST"

    local appdir="$DIST/LuminaFlex-$version-linux-$arch.AppDir"
    rm -rf "$appdir"
    mkdir -p "$appdir/usr/bin"

    local bin
    for bin in lumina-host-agent lumina-relay; do
        cp "$ROOT_DIR/rust/target/release/$bin" "$appdir/usr/bin/$bin"
        chmod +x "$appdir/usr/bin/$bin"
    done

    # AppImage metadata + entry points.
    cat > "$appdir/luminaflex.desktop" <<EOF
[Desktop Entry]
Name=LuminaFlex
Comment=LuminaFlex remote desktop host & relay
Exec=lumina-host-agent
Icon=luminaflex
Terminal=true
Type=Application
Categories=Network;RemoteAccess;
EOF
    cat > "$appdir/AppRun" <<'EOF'
#!/usr/bin/env bash
SELF="$(dirname "$(readlink -f "$0")")"
exec "$SELF/usr/bin/${1:-lumina-host-agent}" "${@:2}"
EOF
    chmod +x "$appdir/AppRun"

    # Convert to a real AppImage if appimagetool is on PATH.
    if command -v appimagetool >/dev/null 2>&1; then
        log "Packing AppImage with appimagetool…"
        appimagetool "$appdir" "$DIST/LuminaFlex-$version-linux-$arch.AppImage"
        log "Created $DIST/LuminaFlex-$version-linux-$arch.AppImage"
    else
        log "appimagetool not found; left AppDir structure at $appdir"
        log "  (install appimagetool to produce a .AppImage)"
    fi
}

stage_windows() {
    local version="$1" arch="$2"
    log "Building release binaries for Windows ($arch)…"
    cargo build --release --manifest-path "$MANIFEST"

    local staging="$DIST/LuminaFlex-$version-windows-$arch"
    rm -rf "$staging"
    mkdir -p "$staging"

    local bin
    for bin in lumina-host-agent lumina-relay; do
        cp "$ROOT_DIR/rust/target/release/$bin.exe" "$staging/$bin.exe"
    done

    # WiX detection: candle/light produce a real .msi when available.
    if command -v candle >/dev/null 2>&1 && command -v light >/dev/null 2>&1; then
        log "WiX toolset detected — generating MSI…"
        local wxs="$staging/luminaflex.wxs"
        cat > "$wxs" <<EOF
<?xml version='1.0' encoding='windows-1252'?>
<Wix xmlns='http://schemas.microsoft.com/wix/2006/wi'>
  <Product Name='LuminaFlex $version' Id='*' UpgradeCode='$(uuidgen 2>/dev/null || echo "00000000-0000-0000-0000-000000000000")'
           Language='1033' Codepage='1252' Version='$version' Manufacturer='LuminaFlex'>
    <Package Id='*' Keywords='Installer' Description='LuminaFlex $version Installer'
             Manufacturer='LuminaFlex' InstallerVersion='200' Compressed='yes' />
    <Media Id='1' Cabinet='luminaflex.cab' EmbedCab='yes' />
    <Directory Id='TARGETDIR' Name='SourceDir'>
      <Directory Id='ProgramFilesFolder' Name='PFiles'>
        <Directory Id='LUMINAFLEX' Name='LuminaFlex'>
          <Component Id='HostAgent' Guid='*'>
            <File Id='HostAgentExe' Name='lumina-host-agent.exe' Source='lumina-host-agent.exe' KeyPath='yes' />
          </Component>
          <Component Id='Relay' Guid='*'>
            <File Id='RelayExe' Name='lumina-relay.exe' Source='lumina-relay.exe' KeyPath='yes' />
          </Component>
        </Directory>
      </Directory>
    </Directory>
    <Feature Id='Complete' Level='1'>
      <ComponentRef Id='HostAgent' />
      <ComponentRef Id='Relay' />
    </Feature>
  </Product>
</Wix>
EOF
        ( cd "$staging" \
          && candle luminaflex.wxs -o luminaflex.wixobj \
          && light luminaflex.wixobj -o "LuminaFlex-$version-windows-$arch.msi" )
        log "Created $staging/LuminaFlex-$version-windows-$arch.msi"
    else
        log "WiX toolset (candle/light) not found; left MSI staging structure at $staging"
        log "  (install WiX to produce a .msi)"
    fi
}

# Sign a single artifact if CODESIGN_IDENTITY is set (macOS).
sign_if_needed() {
    local target="$1"
    if [[ -n "${CODESIGN_IDENTITY:-}" ]]; then
        log "Signing $target with identity '$CODESIGN_IDENTITY'…"
        codesign --force --sign "$CODESIGN_IDENTITY" "$target"
    fi
}

# ── main ─────────────────────────────────────────────────────────────────────

main() {
    require cargo
    require awk

    local version arch os
    version="$(read_version)"
    arch="$(host_arch)"
    os="$(host_os)"

    DIST="$ROOT_DIR/dist"
    rm -rf "$DIST"
    mkdir -p "$DIST"

    log "LuminaFlex release build"
    log "  version : $version"
    log "  platform: $os ($arch)"
    log "  output  : $DIST"
    echo

    case "$os" in
        macos)   stage_macos   "$version" "$arch" ;;
        linux)   stage_linux   "$version" "$arch" ;;
        windows) stage_windows "$version" "$arch" ;;
    esac

    echo
    log "Done. Artifacts in $DIST"
    # shellcheck disable=SC2012
    ls -1 "$DIST" 2>/dev/null | sed 's/^/    /' || true
}

main "$@"
