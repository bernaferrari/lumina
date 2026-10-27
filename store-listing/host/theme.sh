#!/usr/bin/env bash
# Switches the Omarchy theme for the "wears your theme" shots and puts the original back.
#   theme.sh set "Flexoki Light"   remembers the current theme and background once, then switches
#   theme.sh restore               switches back to what `set` remembered (safe to run any time)
set -uo pipefail
S="$(cd "$(dirname "$0")" && pwd)"
STATE="$HOME/.local/state/omarchy/current"
session() {
  # Run inside the graphical session's environment, as the bar's own theme menu would.
  local pid
  pid=$(pgrep -u "$(id -u)" -x Hyprland | head -1)
  env $(tr '\0' '\n' < "/proc/$pid/environ" | grep -E '^(WAYLAND_DISPLAY|XDG_RUNTIME_DIR|HYPRLAND_INSTANCE_SIGNATURE|OMARCHY_PATH|DBUS_SESSION_BUS_ADDRESS|PATH|DISPLAY|XDG_CURRENT_DESKTOP)=') LANG=C.UTF-8 "$@"
}
case "${1:-}" in
  set)
    if [[ ! -f "$S/.original-theme" ]]; then
      omarchy-theme-current > "$S/.original-theme"
      basename -- "$(readlink -f "$STATE/background")" > "$S/.original-background"
    fi
    session omarchy-theme-set "$2" >/dev/null 2>&1
    ;;
  restore)
    [[ -f "$S/.original-theme" ]] || exit 0
    original=$(cat "$S/.original-theme")
    if [[ "$(omarchy-theme-current)" != "$original" ]]; then
      session omarchy-theme-set "$original" >/dev/null 2>&1
    fi
    background="$STATE/theme/backgrounds/$(cat "$S/.original-background")"
    if [[ -f "$background" && "$(readlink -f "$STATE/background")" != "$(readlink -f "$background")" ]]; then
      session omarchy-theme-bg-set "$background" >/dev/null 2>&1
    fi
    rm -f "$S/.original-theme" "$S/.original-background"
    ;;
  *) echo "usage: theme.sh set <theme name> | restore" >&2; exit 2 ;;
esac
