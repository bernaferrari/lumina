#!/usr/bin/env bash
# Lumina for Omarchy, in one command:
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
sudo pacman -S --needed --noconfirm "${rust[@]}" \
  git base-devel clang pkgconf nasm yasm wayland libxcb libxrandr dbus pipewire \
  libvpx opus dav1d openssl mesa libglvnd alsa-lib qrencode

if [[ -d "$SRC/.git" ]]; then
  say "Updating Lumina in $SRC"
  git -C "$SRC" fetch --depth 1 origin "$BRANCH"
  git -C "$SRC" reset --hard "origin/$BRANCH"
else
  say "Downloading Lumina to $SRC"
  mkdir -p "$(dirname "$SRC")"
  git clone --depth 1 --branch "$BRANCH" "$REPO" "$SRC"
fi

say "Building the host (a few minutes the first time)"
cargo build --release --locked \
  --manifest-path "$SRC/rust/Cargo.toml" \
  -p lumina-host-agent --features linux-software-h264

install -Dm755 "$SRC/rust/target/release/lumina-host-agent" "$BIN/lumina-host-agent"
ln -sf "$SRC/omarchy/bin/lumina-omarchy" "$BIN/lumina-omarchy"
case ":$PATH:" in
  *":$BIN:"*) ;;
  *) export PATH="$BIN:$PATH" ;;
esac

say "Checking capture, input and network"
lumina-host-agent doctor || say "doctor found something to fix; Lumina's bar panel will show it too"

if command -v omarchy >/dev/null 2>&1; then
  say "Adding Lumina to Omarchy's bar and menu"
  lumina-omarchy install
  say "Done. Click Lumina in the bar, turn sharing on, and scan the code with your phone."
else
  say "Done. Start sharing with: lumina-host-agent share start"
fi
