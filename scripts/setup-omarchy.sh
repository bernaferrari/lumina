#!/usr/bin/env bash
set -euo pipefail

# Install the host agent for the current user. This never uses sudo and is
# safe to preview with --dry-run.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DRY_RUN=0
ADDRESS=""
PAIRING=""
for arg in "$@"; do
  case "$arg" in
    --dry-run) DRY_RUN=1 ;;
    --address=*) ADDRESS="${arg#*=}" ;;
    --pairing=*) PAIRING="${arg#*=}" ;;
    *) echo "usage: $0 [--dry-run] [--address=HOST:PORT] [--pairing=PATH]" >&2; exit 2 ;;
  esac
done

BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
DATA_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/lumina"
IDENTITY_DIR="$DATA_DIR/host-identity"
PASSWORD_FILE="$DATA_DIR/host-password"
SERVICE_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
run() { if ((DRY_RUN)); then printf '+ %q' "$@"; printf '\n'; else "$@"; fi; }

run mkdir -p "$BIN_DIR" "$IDENTITY_DIR" "$SERVICE_DIR"
if (( ! DRY_RUN )); then
  cargo build --manifest-path "$ROOT/rust/Cargo.toml" --release -p lumina-host-agent
  install -m 0755 "$ROOT/rust/target/release/lumina-host-agent" "$BIN_DIR/lumina-host-agent"
  if [[ ! -s "$PASSWORD_FILE" ]]; then
    umask 077
    head -c 32 /dev/urandom | base64 | tr -d '\n' > "$PASSWORD_FILE"
    chmod 600 "$PASSWORD_FILE"
  fi
else
  run cargo build --manifest-path "$ROOT/rust/Cargo.toml" --release -p lumina-host-agent
  run install -m 0755 rust/target/release/lumina-host-agent "$BIN_DIR/lumina-host-agent"
  run head -c 32 /dev/urandom '>' "$PASSWORD_FILE"
fi

SERVICE="$SERVICE_DIR/lumina-host-agent.service"
run sh -c "cat > '$SERVICE' <<'UNIT'
[Unit]
Description=Lumina Omarchy host companion
After=graphical-session.target

[Service]
ExecStart="$BIN_DIR/lumina-host-agent" --companion-only --identity-dir "$IDENTITY_DIR" --device-password-file "$PASSWORD_FILE"
Restart=on-failure

[Install]
WantedBy=default.target
UNIT"
if [[ -n "$PAIRING" && -n "$ADDRESS" ]]; then
  run "$BIN_DIR/lumina-host-agent" --identity-dir "$IDENTITY_DIR" --device-password-file "$PASSWORD_FILE" --advertise-address "$ADDRESS" --export-pairing "$PAIRING"
fi
run systemctl --user daemon-reload
run systemctl --user import-environment DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR HYPRLAND_INSTANCE_SIGNATURE DBUS_SESSION_BUS_ADDRESS
run systemctl --user enable --now lumina-host-agent.service
echo "Omarchy host setup complete. Pairing export requires --address and --pairing."
