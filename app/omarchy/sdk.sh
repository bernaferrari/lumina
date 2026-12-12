#!/usr/bin/env bash
# Cargo's git package discovery skips the SDK's nested GPUI workspace.
# Use its documented path dependency with a verified checkout instead.
set -euo pipefail
cd "$(dirname "$0")"
rev=9d853abd78c1f34fb9fa6de6b03cc3ca550266cf
sdk=target/omarchy-ui
if [[ ! -e $sdk ]]; then
  mkdir -p target
  tmp=$(mktemp -d target/sdk.XXXXXXXX)
  trap 'rm -r -- "$tmp"' EXIT
  git init -q "$tmp/sdk"
  git -C "$tmp/sdk" fetch -q --depth=1 https://github.com/omacom/omarchy-ui.git "$rev"
  git -C "$tmp/sdk" checkout -q --detach FETCH_HEAD
  mv "$tmp/sdk" "$sdk"
fi
if [[ $(git -C "$sdk" rev-parse HEAD) != "$rev" || -n $(git -C "$sdk" status --porcelain) ]]; then
  echo "Unexpected SDK checkout in app/omarchy/target/omarchy-ui. Move it aside and retry." >&2
  exit 1
fi
