#!/usr/bin/env bash
# Build and install from your checkout: bash omarchy/install-source.sh --from-checkout
# Or fetch a source revision:
#
#   curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | LUMINA_INSTALL_FROM_SOURCE=1 bash
#
# Installs missing build packages, builds the developer host, puts it on PATH,
# checks the machine, and adds Lumina to Omarchy's bar and menu. Run it again to
# update; it is safe to repeat.
#
#   LUMINA_REF     tag, branch or full 40-character commit to build. Defaults to the
#                  newest vX.Y.Z release tag, or main when there is no release yet.
#                  (LUMINA_BRANCH is still accepted as an older name for it.)
#   LUMINA_REPO    Git URL to build from.
#   LUMINA_HOST_ONLY=1 skips the Omarchy GPUI desktop application.
#   LUMINA_SRC     where the shallow source checkout lives.
#
# Everything runs inside main(), called on the last line, so a truncated download
# does nothing.
set -euo pipefail

say() { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
fail() { printf '\033[1;31merror:\033[0m %s\n' "$@" >&2; exit 1; }

refuse_root() {
  if [[ ${EUID:-$(id -u)} -eq 0 ]]; then
    fail "run the Lumina installer as your desktop user, not as root or with sudo." \
      "Lumina installs into your home folder and runs in your desktop session;" \
      "it asks for administrator approval itself, only for the steps that need it."
  fi
}

valid_ref() {
  [[ $1 =~ ^[A-Za-z0-9][A-Za-z0-9._/-]*$ && $1 != *..* && $1 != */ && $1 != *.lock ]]
}

# Prints the newest vX.Y.Z tag, or nothing when there is none or Git cannot reach
# the repository.
latest_release_tag() {
  { GIT_TERMINAL_PROMPT=0 git ls-remote --tags --refs "$1" 2>/dev/null || true; } |
    sed -n 's#^[0-9a-f]*[[:space:]]*refs/tags/v\([0-9][0-9]*\.[0-9][0-9]*\.[0-9][0-9]*\)$#\1#p' |
    sort -t. -k1,1n -k2,2n -k3,3n | tail -n 1 | sed 's/^./v&/'
}

# Installs only what is missing. Never refreshes the package database on its own:
# `pacman -Sy` without upgrading is a partial upgrade, which Arch does not support.
install_packages() {
  local missing log
  missing="$(pacman -T "$@" || true)"
  [[ -n $missing ]] || return 0
  local -a needed=()
  read -r -d '' -a needed <<<"$missing" || true
  say "Installing build packages: ${needed[*]} (asks for your password)"
  log="$(mktemp)"
  if sudo pacman -S --needed --noconfirm "${needed[@]}" 2>&1 | tee "$log"; then
    rm -f "$log"
    return 0
  fi
  if grep -Eqi 'target not found|failed retrieving file|failed to retrieve|error 404|returned error: 404' "$log"; then
    rm -f "$log"
    fail "pacman could not find or download some packages: this computer's package database is out of date." \
      "Update the whole system first, then run this installer again:" \
      "" "    sudo pacman -Syu" "" \
      "(Lumina does not run 'pacman -Sy' for you; refreshing without upgrading is a partial upgrade.)"
  fi
  rm -f "$log"
  fail "installing build packages failed; see pacman's message above."
}

# Works for a fresh checkout and for re-runs with a different LUMINA_REF: the
# requested ref is always fetched explicitly into the shallow clone.
checkout_source() {
  local repo="$1" ref="$2" src="$3"
  if [[ ! -d $src/.git ]]; then
    if [[ -e $src ]] && [[ -n $(ls -A "$src" 2>/dev/null) ]]; then
      fail "$src already exists and is not a Lumina checkout; move it or set LUMINA_SRC."
    fi
    say "Downloading Lumina $ref to $src"
    mkdir -p "$src"
    git -C "$src" -c init.defaultBranch=main init -q
  else
    say "Updating Lumina in $src to $ref"
  fi
  git -C "$src" remote set-url origin "$repo" 2>/dev/null || git -C "$src" remote add origin "$repo"
  if ! git -C "$src" fetch --depth 1 origin "$ref"; then
    if [[ $ref =~ ^[0-9a-f]{7,39}$ ]]; then
      fail "could not fetch $ref; use the full 40-character commit hash."
    fi
    fail "could not fetch $ref from $repo."
  fi
  git -C "$src" checkout -q --force --detach FETCH_HEAD
}

main() {
  refuse_root

  local repo="${LUMINA_REPO:-https://github.com/bernaferrari/lumina.git}"
  local src="${LUMINA_SRC:-$HOME/.local/share/lumina/src}"
  local bin="$HOME/.local/bin"

  command -v omarchy >/dev/null 2>&1 || command -v hyprctl >/dev/null 2>&1 ||
    fail "this installer is for Omarchy (omarchy.org) or another Hyprland desktop"
  command -v pacman >/dev/null 2>&1 || fail "pacman wasn't found; this installer expects Arch Linux"

  # rustup users keep their toolchain; everyone else gets Arch's Rust.
  local -a rust=() desktop_deps=()
  local desktop=0
  if command -v omarchy >/dev/null && [[ ${LUMINA_HOST_ONLY:-0} != 1 ]]; then
    desktop=1
    desktop_deps=(fontconfig libxkbcommon vulkan-icd-loader)
  fi
  command -v cargo >/dev/null 2>&1 || rust=(rust)
  install_packages ${rust[@]+"${rust[@]}"} \
    git base-devel clang pkgconf nasm yasm wayland libxcb libxrandr dbus pipewire \
    libvpx opus dav1d openssl mesa libglvnd alsa-lib qrencode wl-clipboard python ${desktop_deps[@]+"${desktop_deps[@]}"}

  local ref
  if [[ ${1:-} == --from-checkout ]]; then
    src="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
    [[ -f $src/rust/Cargo.toml ]] || fail "Run --from-checkout from a Lumina source tree."
    ref="the local checkout"
  else
    ref="${LUMINA_REF:-${LUMINA_BRANCH:-}}"
    [[ -n $ref ]] || ref="$(latest_release_tag "$repo")"
    ref="${ref:-main}"
    valid_ref "$ref" || fail "LUMINA_REF is not a valid Git tag, branch or commit: $ref"
    checkout_source "$repo" "$ref" "$src"
  fi

  # The graphics card encodes the screen when VA-API is there (AMD and Intel on Omarchy):
  # sharper text in motion, less delay, almost no CPU. Software H.264 stays as the fallback.
  local features=linux-software-h264
  if pkg-config --exists libva libva-drm 2>/dev/null; then
    features="$features,linux-vaapi"
  fi

  say "Building the host from $ref (a few minutes the first time)"
  cargo build --release --locked --jobs 2 \
    --manifest-path "$src/rust/Cargo.toml" \
    -p lumina-host-agent --features "$features"

  if (( desktop )); then
    say "Building Lumina Sharing with Omarchy UI"
    bash "$src/app/omarchy/sdk.sh"
    cargo build --release --locked --jobs 2 --target-dir "$src/app/omarchy/target" \
      --manifest-path "$src/app/omarchy/Cargo.toml"
  fi

  mkdir -p "$bin"
  say "Installing the host and signed update integration"
  python3 "$src/omarchy/install-updater.py" --install-binary "$src/rust/target/release/lumina-host-agent" --source "$src/omarchy"
  if (( desktop )); then
    local data="${XDG_DATA_HOME:-$HOME/.local/share}"
    [[ $data == /* ]] || data="$HOME/.local/share"
    local app=lumina-omarchy-desktop
    install -m 0755 "$src/app/omarchy/target/release/$app" "$bin/.$app-next"
    mv -f "$bin/.$app-next" "$bin/$app"
    mkdir -p "$data/icons/hicolor/scalable/apps" "$data/applications"
    install -m 0644 "$src/assets/icon.svg" "$data/icons/hicolor/scalable/apps/$app.svg"
    install -m 0644 "$src/app/omarchy/$app.desktop" "$data/applications/$app.desktop"
  fi
  case ":$PATH:" in
    *":$bin:"*) ;;
    *) export PATH="$bin:$PATH" ;;
  esac

  if command -v omarchy >/dev/null 2>&1 && ! lumina-omarchy install; then
    echo 'The sharing host is installed. Run lumina-omarchy install to finish Omarchy integration.' >&2
    exit 1
  fi
  say "Checking capture, input and network"
  if python3 "$src/omarchy/check-readiness.py" "$bin/lumina-host-agent"; then
    if command -v omarchy >/dev/null 2>&1; then
      say "Installed. Click Lumina in the bar to share and pair your phone."
    else
      say "Installed. Start sharing with: lumina-host-agent share start"
    fi
  else
    say "Lumina is installed; finish the setup above before using remote control."
    exit 2
  fi
}

main "$@"
