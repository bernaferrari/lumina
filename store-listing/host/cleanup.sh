#!/usr/bin/env bash
# Closes the windows arrange.sh opened (by their titles and the browser's own profile), returns to
# the workspace that was active before, and removes this folder.
export HYPRLAND_INSTANCE_SIGNATURE=$(ls -t "/run/user/$(id -u)/hypr" | head -1)
S="$(cd "$(dirname "$0")" && pwd)"
hyprctl clients -j | python3 -c '
import json, os, signal, sys
titles = {"site — http.server", "btop", "forecast.py — trailhead", "~/code/trailhead", "weekend.md — notes"}
for client in json.load(sys.stdin):
    if client["class"] in ("foot", "nvim", "btop") and client["title"] in titles:
        os.kill(client["pid"], signal.SIGTERM)
'
pkill -f -- "--user-data-dir=$S/chromium" || true
sleep 1
previous=$(cat "$S/.previous-workspace" 2>/dev/null || echo 1)
hyprctl dispatch "hl.dsp.focus({workspace = $previous})" >/dev/null 2>&1 || true
case "$S" in */lumina-shots) rm -rf "$S" ;; esac
