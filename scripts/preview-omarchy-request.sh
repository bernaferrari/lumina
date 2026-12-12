#!/usr/bin/env bash
# Render the actual request using Omarchy's exported Qt modules and theme fixture.
set -euo pipefail
root=$(cd "$(dirname "$0")/.." && pwd)
theme=${1:-tokyo-night}
output=${2:-"$root/build/omarchy/request-$theme.png"}
[[ $theme =~ ^[a-z0-9-]+$ ]] || exit 2
bash "$root/app/omarchy/sdk.sh"
export OMARCHY_UI_THEME_DIR="$root/app/omarchy/target/omarchy-ui/fixtures/themes/$theme"
[[ -s $OMARCHY_UI_THEME_DIR/colors.toml ]] || { echo "Unknown theme: $theme" >&2; exit 2; }
mkdir -p "$(dirname "$output")"
tmp=$(mktemp -d)
trap 'rm -r -- "$tmp"' EXIT
# Only the namespaces change between the built-in shell and the SDK.
sed -e 's/^import qs.Commons$/import Omarchy.Theme/' -e 's/^import qs.Ui as Ui$/import Omarchy.Ui as Ui/' \
    "$root/omarchy/plugin/ConnectionRequest.qml" >"$tmp/ConnectionRequest.qml"
cat >"$tmp/Preview.qml" <<'QML'
import QtQuick
import Omarchy.Theme as Theme

Window {
  id: window
  visible: true
  width: Theme.Style.space(380) + 2 * margin
  height: panel.implicitHeight + 2 * margin
  readonly property int margin: Theme.Style.spacing.panelPadding
  Rectangle {
    id: surface
    anchors.fill: parent
    color: Theme.Color.background
    ConnectionRequest {
      id: panel
      x: window.margin
      y: window.margin
      width: parent.width - 2 * window.margin
      question: ({name: "Phone", from: "192.0.2.14", code: "123 456"})
      waiting: 1
      grant: "view"
      cursorKey: "decline"
      busy: false
      foreground: Theme.Color.foreground
      accent: Theme.Color.accent
      fontFamily: Theme.Style.font.family
    }
  }
  Timer {
    running: true
    interval: 350
    onTriggered: surface.grabToImage(function(result) {
      Qt.exit(result.saveToFile("preview.png") ? 0 : 1)
    })
  }
  Timer { running: true; interval: 10000; onTriggered: Qt.exit(2) }
}
QML
runner=${QML:-$(command -v qml6 || command -v qml || echo /usr/lib/qt6/bin/qml)}
(cd "$tmp" && QT_QPA_PLATFORM=offscreen QT_QUICK_BACKEND=software "$runner" Preview.qml)
test -s "$tmp/preview.png"
cp "$tmp/preview.png" "$output"
