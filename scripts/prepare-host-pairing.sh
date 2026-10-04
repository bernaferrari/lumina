#!/usr/bin/env bash
# Caller supplies HOST_COMMAND (array) and HOST_BIND. Never exports a credential.
prepare_host_pairing() {
  # A persistent host identity and an independently enrolled pairing grant.
  # Credentials stay in private files; none are printed or passed in argv/env.
  umask 077
  SHARING_DIR="${LUMINA_SHARING_DIR:-$HOME/.lumina/quick-share}"
  mkdir -p "$SHARING_DIR"
  chmod 700 "$SHARING_DIR"
  PAIRING_FILE="$SHARING_DIR/pairing.lumina"
  IDENTITY_DIR="$SHARING_DIR/identity"
  TRUST_STORE="$SHARING_DIR/device-trust.json"
  PORT="${HOST_BIND##*:}"
  if [[ -z "${ADVERTISE_ADDRESS:-}" ]]; then
    case "$HOST_BIND" in
      0.0.0.0:*|\[::\]:*)
        LOCAL_IP=""
        if command -v ip >/dev/null 2>&1; then
          LOCAL_IP="$(ip -4 route get 1.1.1.1 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i=="src") {print $(i+1); exit}}' || true)"
        elif command -v ipconfig >/dev/null 2>&1 && command -v route >/dev/null 2>&1; then
          INTERFACE="$(route -n get default 2>/dev/null | awk '/interface:/ {print $2; exit}' || true)"
          [[ -z "$INTERFACE" ]] || LOCAL_IP="$(ipconfig getifaddr "$INTERFACE" 2>/dev/null || true)"
        fi
        if [[ -z "$LOCAL_IP" ]]; then
          echo "Set ADVERTISE_ADDRESS to this computer's reachable IP and port (for example 192.168.1.20:${PORT})." >&2
          exit 1
        fi
        ADVERTISE_ADDRESS="${LOCAL_IP}:${PORT}"
        ;;
      *) ADVERTISE_ADDRESS="$HOST_BIND" ;;
    esac
  fi
  HOST_AUTH=(--identity-dir "$IDENTITY_DIR" --trust-store "$TRUST_STORE" --cert-out "$SHARING_DIR/host-cert.der")
  if [[ -s "$PAIRING_FILE" && (! -s "$IDENTITY_DIR/host-cert.der" || ! -s "$IDENTITY_DIR/host-key.der" || ! -s "$TRUST_STORE") ]]; then
    echo "Sharing identity is incomplete. Restore the private quick-share folder, or use a new LUMINA_SHARING_DIR and import its new pairing profile." >&2
    exit 1
  fi
  if [[ ! -s "$PAIRING_FILE" ]]; then
    "${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" --export-pairing "$PAIRING_FILE" \
      --advertise-address "$ADVERTISE_ADDRESS" --pairing-device-id quick-share --pairing-device-name "Quick share viewer"
  fi
  chmod 600 "$PAIRING_FILE"
}
