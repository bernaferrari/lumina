#!/usr/bin/env bash
set -euo pipefail

# Install the host agent for the current user. This never uses sudo and is
# safe to preview with --dry-run.
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DRY_RUN=0
ACTION="install"
DELETE_TRUST=0
ADDRESS=""
PAIRING=""
HOST_BINARY=""
BIND="0.0.0.0:4433"
HOST_LABEL="${LUMINA_HOST_NAME:-$(hostname)}"
for arg in "$@"; do
  case "$arg" in
    --binary=*) HOST_BINARY="${arg#*=}" ;;
    --bind=*) BIND="${arg#*=}" ;;
    --dry-run) DRY_RUN=1 ;;
    --uninstall) ACTION="uninstall" ;;
    --delete-trust) DELETE_TRUST=1 ;;
    --address=*) ADDRESS="${arg#*=}" ;;
    --pairing=*) PAIRING="${arg#*=}" ;;
    *) echo "usage: $0 [--dry-run] [--uninstall [--delete-trust]] [--binary=PATH] [--bind=IP:PORT] [--address=HOST:PORT] [--pairing=PATH]" >&2; exit 2 ;;
  esac
done

BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
DATA_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/lumina"
IDENTITY_DIR="$DATA_DIR/host-identity"
PASSWORD_FILE="$DATA_DIR/host-password"
SERVICE_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
run() { if ((DRY_RUN)); then printf '+ %q' "$@"; printf '\n'; else "$@"; fi; }
run_optional() { if ((DRY_RUN)); then printf '+ %q' "$@"; printf '\n'; else "$@" || true; fi; }

if [[ -n "$PAIRING" && -z "$ADDRESS" || -z "$PAIRING" && -n "$ADDRESS" ]]; then
  echo "Use --address and --pairing together." >&2; exit 2
fi

SERVICE="$SERVICE_DIR/lumina-host-agent.service"
if [[ "$ACTION" == "uninstall" ]]; then
  [[ -z "$ADDRESS" && -z "$PAIRING" && -z "$HOST_BINARY" ]] || {
    echo "--uninstall cannot be combined with --binary, --address, or --pairing." >&2
    exit 2
  }
  run_optional systemctl --user disable --now lumina-host-agent.service
  run_optional rm -f "$SERVICE" "$BIN_DIR/lumina-host-agent"
  if ((DELETE_TRUST)); then
    run rm -f "$PASSWORD_FILE"
    run rm -rf "$IDENTITY_DIR"
    echo "Omarchy host service and trust data removed."
  else
    echo "Omarchy host service removed; trust data retained at $DATA_DIR."
    echo "Run again with --uninstall --delete-trust to remove the host identity and password."
  fi
  run_optional systemctl --user daemon-reload
  exit 0
fi

run mkdir -p "$BIN_DIR" "$IDENTITY_DIR" "$SERVICE_DIR"
if (( ! DRY_RUN )); then
  if [[ -z "$HOST_BINARY" ]]; then
    cargo build --manifest-path "$ROOT/rust/Cargo.toml" --release -p lumina-host-agent
    HOST_BINARY="$ROOT/rust/target/release/lumina-host-agent"
  fi
  # Replace the inode atomically so upgrading a running host cannot truncate it.
  if [[ -x "$BIN_DIR/lumina-host-agent" ]]; then
    cp -f "$BIN_DIR/lumina-host-agent" "$BIN_DIR/lumina-host-agent.previous"
  fi
  install -m 0755 "$HOST_BINARY" "$BIN_DIR/lumina-host-agent.next"
  mv -f "$BIN_DIR/lumina-host-agent.next" "$BIN_DIR/lumina-host-agent"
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

# systemd expands both specifiers and environment references in ExecStart.
unit_quote() {
  local value="$1"
  [[ "$value" != *$'\n'* && "$value" != *$'\r'* ]] || { echo "Paths cannot contain newlines" >&2; return 2; }
  value="${value//\\/\\\\}"
  value="${value//\"/\\\"}"
  value="${value//%/%%}"
  value="${value//\$/\$\$}"
  printf '"%s"' "$value"
}
EXECUTABLE=$(unit_quote "$BIN_DIR/lumina-host-agent")
IDENTITY_ARG=$(unit_quote "$IDENTITY_DIR")
PASSWORD_ARG=$(unit_quote "$PASSWORD_FILE")
BIND_ARG=$(unit_quote "$BIND")
NAME_ARG=$(unit_quote "$HOST_LABEL")
if ((DRY_RUN)); then
  printf 'Would write user service: %s\n' "$SERVICE"
else
  cat > "$SERVICE" <<UNIT
[Unit]
Description=Lumina Omarchy host companion
After=graphical-session.target
PartOf=graphical-session.target

[Service]
ExecStart=$EXECUTABLE --companion-only --bind $BIND_ARG --host-name $NAME_ARG --identity-dir $IDENTITY_ARG --device-password-file $PASSWORD_ARG
Restart=on-failure

[Install]
WantedBy=graphical-session.target
UNIT
fi
if [[ -n "$PAIRING" && -n "$ADDRESS" ]]; then
  run "$BIN_DIR/lumina-host-agent" --identity-dir "$IDENTITY_DIR" --device-password-file "$PASSWORD_FILE" --advertise-address "$ADDRESS" --host-name "$HOST_LABEL" --export-pairing "$PAIRING"
fi
run systemctl --user daemon-reload
session_vars=()
for session_var in DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR HYPRLAND_INSTANCE_SIGNATURE DBUS_SESSION_BUS_ADDRESS; do
  [[ -z "${!session_var:-}" ]] || session_vars+=("$session_var")
done
if ((${#session_vars[@]})); then
  run systemctl --user import-environment "${session_vars[@]}"
fi
run systemctl --user enable lumina-host-agent.service
run systemctl --user restart lumina-host-agent.service
if (( ! DRY_RUN )); then
  if ! systemctl --user is-active --quiet lumina-host-agent.service; then
    echo "Host service failed its post-update health check; attempting rollback." >&2
    if [[ -x "$BIN_DIR/lumina-host-agent.previous" ]]; then
      mv -f "$BIN_DIR/lumina-host-agent.previous" "$BIN_DIR/lumina-host-agent"
      systemctl --user restart lumina-host-agent.service || true
    fi
    exit 1
  fi
  rm -f "$BIN_DIR/lumina-host-agent.previous"
else
  run systemctl --user is-active --quiet lumina-host-agent.service
  run rm -f "$BIN_DIR/lumina-host-agent.previous"
fi
echo "Omarchy host setup complete. Pairing export requires --address and --pairing."
