#!/usr/bin/env bash
# Developer source installation of Lumina for Omarchy:
#
#   curl -fsSL https://raw.githubusercontent.com/bernaferrari/luminaflex/main/omarchy/install.sh | bash
#
# Installs the build packages, builds the host from source (there are no binary
# releases yet), puts lumina-host-agent on PATH, checks the machine, and adds
# Lumina to Omarchy's bar and menu. Run it again to update.
set -euo pipefail

REPO="${LUMINA_REPO:-https://github.com/bernaferrari/luminaflex.git}"
BRANCH="${LUMINA_BRANCH:-main}"
SRC="${LUMINA_SRC:-$HOME/.local/share/lumina/src}"
BIN="$HOME/.local/bin"

say() { printf '\033[1;32m==>\033[0m %s\n' "$*"; }
fail() { printf '\033[1;31merror:\033[0m %s\n' "$*" >&2; exit 1; }

command -v omarchy >/dev/null 2>&1 || command -v hyprctl >/dev/null 2>&1 ||
  fail "this installer is for Omarchy (omarchy.org) or another Hyprland desktop"
command -v pacman >/dev/null 2>&1 || fail "pacman wasn't found; this installer expects Arch Linux"

# rustup users keep their toolchain; everyone else gets Arch's Rust.
rust=()
command -v cargo >/dev/null 2>&1 || rust=(rust)
say "Installing build packages (asks for your password once)"
sudo pacman -S --needed --noconfirm ${rust[@]+"${rust[@]}"} \
  git base-devel clang pkgconf nasm yasm wayland libxcb libxrandr dbus pipewire \
  libvpx opus dav1d openssl mesa libglvnd alsa-lib qrencode wl-clipboard python

if [[ -d "$SRC/.git" ]]; then
  say "Updating Lumina in $SRC"
  git -C "$SRC" fetch --depth 1 origin "$BRANCH"
  git -C "$SRC" reset --hard "origin/$BRANCH"
else
  say "Downloading Lumina to $SRC"
  mkdir -p "$(dirname "$SRC")"
  git clone --depth 1 --branch "$BRANCH" "$REPO" "$SRC"
fi

# The graphics card encodes the screen when VA-API is there (AMD and Intel on Omarchy):
# sharper text in motion, less delay, almost no CPU. Software H.264 stays as the fallback.
FEATURES=linux-software-h264
if pkg-config --exists libva libva-drm 2>/dev/null; then
  FEATURES="$FEATURES,linux-vaapi"
fi

say "Building the host (a few minutes the first time)"
cargo build --release --locked --jobs 2 \
  --manifest-path "$SRC/rust/Cargo.toml" \
  -p lumina-host-agent --features "$FEATURES"

mkdir -p "$BIN"
python3 "$SRC/omarchy/install-updater.py" --install-binary "$SRC/rust/target/release/lumina-host-agent"
ln -sf "$SRC/omarchy/bin/lumina-omarchy" "$BIN/lumina-omarchy"
case ":$PATH:" in
  *":$BIN:"*) ;;
  *) export PATH="$BIN:$PATH" ;;
esac

if command -v omarchy >/dev/null 2>&1; then
  say "Adding Lumina to Omarchy's bar and menu"
  lumina-omarchy install
fi

say "Checking capture, input and network"
say "Setting up signed release updates"
python3 "$SRC/omarchy/install-updater.py" --source "$SRC/omarchy"
if python3 "$SRC/omarchy/check-readiness.py" "$BIN/lumina-host-agent"; then
  if command -v omarchy >/dev/null 2>&1; then
    say "Installed. Click Lumina in the bar to share and pair your phone."
  else
    say "Installed. Start sharing with: lumina-host-agent share start"
  fi
else
  say "Lumina is installed; finish the setup above before using remote control."
  exit 2
fi
