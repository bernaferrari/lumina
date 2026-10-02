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
BUILD_FROM_SOURCE=0
BIND="0.0.0.0:4433"
HOST_LABEL="${LUMINA_HOST_NAME:-$(hostname)}"
for arg in "$@"; do
  case "$arg" in
    --binary=*) HOST_BINARY="${arg#*=}" ;;
    --build-from-source) BUILD_FROM_SOURCE=1 ;;
    --bind=*) BIND="${arg#*=}" ;;
    --dry-run) DRY_RUN=1 ;;
    --uninstall) ACTION="uninstall" ;;
    --delete-trust) DELETE_TRUST=1 ;;
    --address=*) ADDRESS="${arg#*=}" ;;
    --pairing=*) PAIRING="${arg#*=}" ;;
    *) echo "usage: $0 [--dry-run] [--uninstall [--delete-trust]] [--binary=PATH | --build-from-source] [--bind=IP:PORT] [--address=HOST:PORT] [--pairing=PATH]" >&2; exit 2 ;;
  esac
done

BIN_DIR="${XDG_BIN_HOME:-$HOME/.local/bin}"
DATA_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/lumina"
IDENTITY_DIR="$DATA_DIR/host-identity"
PASSWORD_FILE="$DATA_DIR/host-password"
TRUST_STORE="$IDENTITY_DIR/device-trust.json"
INSTALL_METADATA="$DATA_DIR/install-metadata.json"
SERVICE_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
ACTIVE_BINARY="$BIN_DIR/lumina-host-agent"
PREVIOUS_BINARY="$BIN_DIR/lumina-host-agent.previous"
BINARY_REPLACED=0
PREVIOUS_BINARY_SAVED=0
PREVIOUS_SERVICE=""
SERVICE_REPLACED=0
SERVICE_WAS_ACTIVE=0
SERVICE_WAS_ENABLED=0
run() { if ((DRY_RUN)); then printf '+ %q' "$@"; printf '\n'; else "$@"; fi; }
run_optional() { if ((DRY_RUN)); then printf '+ %q' "$@"; printf '\n'; else "$@" || true; fi; }

write_install_metadata() {
  local installed_binary="$1"
  local previous_version="${2:-}"
  python3 - "$INSTALL_METADATA" "$installed_binary" "$previous_version" "$BIND" "$HOST_LABEL" "$DATA_DIR" <<'PY'
import hashlib
import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path

destination, binary, previous_version, bind, host_label, data_dir = sys.argv[1:]
binary_path = Path(binary)
if not binary_path.is_file():
    raise SystemExit(f"FAIL: installed binary is missing: {binary}")
metadata = {
    "schema": "lumina.install-metadata/v1",
    "product": "Lumina",
    "release_version": os.environ["LUMINA_INSTALL_VERSION"],
    "updated_at_utc": datetime.now(timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z"),
    "binary": {
        "path": str(binary_path),
        "size_bytes": binary_path.stat().st_size,
        "sha256": hashlib.sha256(binary_path.read_bytes()).hexdigest(),
    },
    "service": {
        "name": "lumina-host-agent.service",
        "manager": "systemd --user",
        "unit_path": str(Path(data_dir).parent / "systemd/user/lumina-host-agent.service"),
        "bind": bind,
        "host_name": host_label,
    },
    "trust": {
        "identity_dir": str(Path(data_dir) / "host-identity"),
        "credential_path": str(Path(data_dir) / "host-password"),
        "trust_store": str(Path(data_dir) / "host-identity/device-trust.json"),
        "legacy_migration": "host-password -> device-trust.json:legacy",
        "retained_on_update": True,
    },
    "previous_release_version": previous_version or None,
    "validation": {
        "post_update_service_health": "active",
        "rollback_binary": "removed_after_health_check",
        "signing": "unknown",
        "physical_device": "unknown",
    },
}
path = Path(destination)
path.parent.mkdir(parents=True, exist_ok=True)
path.write_text(json.dumps(metadata, indent=2, sort_keys=True) + "\n", encoding="utf-8")
os.chmod(path, 0o600)
PY
}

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
  run_optional rm -f "$SERVICE" "$BIN_DIR/lumina-host-agent" "$INSTALL_METADATA"
  if ((DELETE_TRUST)); then
    run rm -f "$PASSWORD_FILE"
    run rm -f "$TRUST_STORE" "$TRUST_STORE.tmp"
    run rm -rf "$IDENTITY_DIR"
    echo "Omarchy host service and trust data removed."
  else
    echo "Omarchy host service removed; trust data retained at $DATA_DIR."
    echo "Run again with --uninstall --delete-trust to remove the host identity and password."
  fi
  run_optional systemctl --user daemon-reload
  exit 0
fi

if [[ -n "$HOST_BINARY" && "$BUILD_FROM_SOURCE" == "1" ]]; then
  echo "--binary and --build-from-source are mutually exclusive." >&2
  exit 2
fi
if [[ -z "$HOST_BINARY" && "$BUILD_FROM_SOURCE" == "0" && "$DRY_RUN" == "0" ]]; then
  echo "A versioned release binary is required. Pass --binary=/path/to/lumina-host-agent; use --build-from-source only for development." >&2
  exit 2
fi

INSTALL_VERSION="$("$ROOT/scripts/release-metadata.sh" --version-only)"
export LUMINA_INSTALL_VERSION="$INSTALL_VERSION"

validate_binary_version() {
  local binary="$1" reported actual
  [[ -f "$binary" && -x "$binary" ]] || {
    echo "FAIL: host binary is missing or not executable: $binary" >&2
    exit 1
  }
  reported="$("$binary" --version 2>/dev/null || true)"
  actual="$(printf '%s\n' "$reported" | sed -nE 's/.* ([0-9]+\.[0-9]+\.[0-9]+)$/\1/p' | tail -n 1)"
  if [[ -z "$actual" || "$actual" != "$INSTALL_VERSION" ]]; then
    echo "FAIL: host binary version '${actual:-unreported}' does not match release ${INSTALL_VERSION}." >&2
    echo "Use the matching packaged host binary or explicitly opt into --build-from-source." >&2
    exit 1
  fi
}

service_diagnostics() {
  echo "Inspect the failure with: systemctl --user status lumina-host-agent.service" >&2
  echo "Then review logs with: journalctl --user -u lumina-host-agent.service -n 50 --no-pager" >&2
}

rollback_binary() {
  local reason="$1"
  echo "FAIL: $reason." >&2
  if (( ! BINARY_REPLACED )); then
    if (( PREVIOUS_BINARY_SAVED )); then
      rm -f "$PREVIOUS_BINARY"
    fi
    echo "The existing host binary was not replaced; no binary rollback was needed." >&2
    service_diagnostics
    return 0
  fi

  if (( SERVICE_REPLACED )); then
    if [[ -n "$PREVIOUS_SERVICE" ]]; then
      mv -f "$PREVIOUS_SERVICE" "$SERVICE" || return 1
    else
      rm -f "$SERVICE"
    fi
    systemctl --user daemon-reload || return 1
    if (( SERVICE_WAS_ENABLED )); then
      systemctl --user enable lumina-host-agent.service || return 1
    else
      systemctl --user disable lumina-host-agent.service || return 1
    fi
  fi
  echo "Attempting to restore the previous host binary." >&2
  if (( PREVIOUS_BINARY_SAVED )); then
    if ! mv -f "$PREVIOUS_BINARY" "$ACTIVE_BINARY"; then
      echo "FAIL: rollback could not restore $ACTIVE_BINARY." >&2
      service_diagnostics
      return 1
    fi
    if (( SERVICE_WAS_ACTIVE )) && { ! systemctl --user restart lumina-host-agent.service ||
       ! systemctl --user is-active --quiet lumina-host-agent.service; }; then
      echo "FAIL: the previous binary was restored, but the service did not recover." >&2
      service_diagnostics
      return 1
    fi
    if (( ! SERVICE_WAS_ACTIVE )); then
      systemctl --user stop lumina-host-agent.service || return 1
    fi
    echo "Rollback restored the previous host binary and service configuration." >&2
  else
    if ! rm -f "$ACTIVE_BINARY"; then
      echo "FAIL: rollback could not remove the failed first installation at $ACTIVE_BINARY." >&2
      service_diagnostics
      return 1
    fi
    systemctl --user stop lumina-host-agent.service || true
    echo "Rollback removed the failed first installation; no previous binary existed." >&2
  fi
  service_diagnostics
  return 0
}

PREVIOUS_VERSION=""
if [[ -f "$INSTALL_METADATA" ]]; then
  PREVIOUS_VERSION="$(python3 - "$INSTALL_METADATA" <<'PY'
import json
import sys
try:
    value = json.load(open(sys.argv[1], encoding="utf-8")).get("release_version")
except (OSError, ValueError, TypeError):
    value = None
print(value or "")
PY
)"
fi

run mkdir -p "$BIN_DIR" "$IDENTITY_DIR" "$SERVICE_DIR"
if (( ! DRY_RUN )); then
  if [[ -z "$HOST_BINARY" ]]; then
    cargo build --manifest-path "$ROOT/rust/Cargo.toml" --release -p lumina-host-agent
    HOST_BINARY="$ROOT/rust/target/release/lumina-host-agent"
  fi
  validate_binary_version "$HOST_BINARY"
  # Replace the inode atomically so upgrading a running host cannot truncate it.
  if [[ -x "$ACTIVE_BINARY" ]]; then
    cp -f "$ACTIVE_BINARY" "$PREVIOUS_BINARY"
    PREVIOUS_BINARY_SAVED=1
  fi
  install -m 0755 "$HOST_BINARY" "$BIN_DIR/lumina-host-agent.next"
  mv -f "$BIN_DIR/lumina-host-agent.next" "$ACTIVE_BINARY"
  BINARY_REPLACED=1
  if [[ ! -s "$PASSWORD_FILE" ]]; then
    umask 077
    head -c 32 /dev/urandom | base64 | tr -d '\n' > "$PASSWORD_FILE"
    chmod 600 "$PASSWORD_FILE"
  fi
else
  if [[ -n "$HOST_BINARY" ]]; then
    validate_binary_version "$HOST_BINARY"
    run install -m 0755 "$HOST_BINARY" "$BIN_DIR/lumina-host-agent"
  elif [[ "$BUILD_FROM_SOURCE" == "1" ]]; then
    run cargo build --manifest-path "$ROOT/rust/Cargo.toml" --release -p lumina-host-agent
    run install -m 0755 rust/target/release/lumina-host-agent "$BIN_DIR/lumina-host-agent"
  else
    echo "Dry run: provide --binary=/path/to/lumina-host-agent to validate a matching release binary." >&2
  fi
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
TRUST_STORE_ARG=$(unit_quote "$TRUST_STORE")
BIND_ARG=$(unit_quote "$BIND")
NAME_ARG=$(unit_quote "$HOST_LABEL")
if ((DRY_RUN)); then
  printf 'Would write user service: %s\n' "$SERVICE"
else
  if [[ -f "$SERVICE" ]]; then
    PREVIOUS_SERVICE=$(mktemp "$SERVICE_DIR/lumina-host-agent.previous.XXXXXX")
    cp -f "$SERVICE" "$PREVIOUS_SERVICE"
    if systemctl --user is-active --quiet lumina-host-agent.service; then SERVICE_WAS_ACTIVE=1; fi
    case "$(systemctl --user is-enabled lumina-host-agent.service 2>/dev/null || true)" in
      enabled|enabled-runtime) SERVICE_WAS_ENABLED=1 ;;
    esac
  fi
  SERVICE_REPLACED=1
  cat > "$SERVICE" <<UNIT
[Unit]
Description=Lumina Omarchy host companion
After=graphical-session.target
PartOf=graphical-session.target
StartLimitIntervalSec=0

[Service]
ExecStart=$EXECUTABLE --companion-only --bind $BIND_ARG --host-name $NAME_ARG --identity-dir $IDENTITY_ARG --trust-store $TRUST_STORE_ARG --device-password-file $PASSWORD_ARG
Restart=on-failure
RestartSec=10s

[Install]
WantedBy=graphical-session.target
UNIT
fi
if [[ -n "$PAIRING" && -n "$ADDRESS" ]]; then
  if ! run "$ACTIVE_BINARY" --identity-dir "$IDENTITY_DIR" --trust-store "$TRUST_STORE" --device-password-file "$PASSWORD_FILE" --advertise-address "$ADDRESS" --host-name "$HOST_LABEL" --export-pairing "$PAIRING"; then
    rollback_binary "pairing export failed"
    exit 1
  fi
fi
if ! run systemctl --user daemon-reload; then
  rollback_binary "the user service manager could not reload the unit"
  exit 1
fi
session_vars=()
for session_var in DISPLAY WAYLAND_DISPLAY XDG_RUNTIME_DIR HYPRLAND_INSTANCE_SIGNATURE DBUS_SESSION_BUS_ADDRESS; do
  [[ -z "${!session_var:-}" ]] || session_vars+=("$session_var")
done
if ((${#session_vars[@]})); then
  if ! run systemctl --user import-environment "${session_vars[@]}"; then
    rollback_binary "the graphical-session environment could not be imported into the user service manager"
    exit 1
  fi
fi
if ! run systemctl --user enable lumina-host-agent.service; then
  rollback_binary "the user service could not be enabled"
  exit 1
fi
if ! run systemctl --user restart lumina-host-agent.service; then
  rollback_binary "the new host service could not be restarted"
  exit 1
fi
if (( ! DRY_RUN )); then
  if ! systemctl --user is-active --quiet lumina-host-agent.service; then
    rollback_binary "the new host service failed its post-update health check"
    exit 1
  fi
  rm -f "$PREVIOUS_BINARY"
  [[ -z "$PREVIOUS_SERVICE" ]] || rm -f "$PREVIOUS_SERVICE"
else
  run systemctl --user is-active --quiet lumina-host-agent.service
  run rm -f "$PREVIOUS_BINARY"
  echo "Would write install metadata: $INSTALL_METADATA (release $INSTALL_VERSION)"
fi
if (( ! DRY_RUN )); then
  write_install_metadata "$BIN_DIR/lumina-host-agent" "$PREVIOUS_VERSION"
fi
echo "Omarchy host setup complete. Pairing export requires --address and --pairing."
