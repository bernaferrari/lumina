#!/usr/bin/env bash
# Runs on the Omarchy computer (copied to ~/lumina-shots by the capture script). Opens the
# fictional desktop for Lumina's store screenshots: a Python project and its tests on workspace 1,
# a local web page and weekend notes on workspace 2, the page's server and btop on workspace 3.
# Nothing personal is shown; cleanup.sh closes every window it opened.
set -euo pipefail
export HYPRLAND_INSTANCE_SIGNATURE=$(ls -t "/run/user/$(id -u)/hypr" | head -1)
S="$(cd "$(dirname "$0")" && pwd)"
hyprctl activeworkspace -j | python3 -c 'import json,sys;print(json.load(sys.stdin)["id"])' > "$S/.previous-workspace"
open() { hyprctl dispatch "hl.dsp.exec_cmd(\"$1\", {workspace = \"$2 silent\"})" >/dev/null; sleep "${3:-1.5}"; }
open "foot -T 'site — http.server' bash --rcfile $S/rc-server -i" 3 2
open "foot -a btop -T 'btop' btop" 3
open "foot -a nvim -T 'forecast.py — trailhead' nvim $S/trailhead/trailhead/forecast.py" 1 2
open "foot -T '~/code/trailhead' bash --rcfile $S/rc-tests -i" 1
open "chromium --user-data-dir=$S/chromium --no-first-run --no-default-browser-check --new-window http://trailhead.localhost:8765/" 2 5
open "foot -a nvim -T 'weekend.md — notes' nvim $S/notes/weekend.md" 2 2
hyprctl dispatch "hl.dsp.focus({workspace = 1})" >/dev/null 2>&1 || true
