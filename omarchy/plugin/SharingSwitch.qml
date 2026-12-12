import QtQuick
import qs.Commons

// Same geometry and state colors as Omarchy's switch, with fill-only emphasis.
// Keyboard focus stays visible without putting another frame in the panel hero.
Item {
  id: root

  property bool checked: false
  property bool busy: false
  property bool hasCursor: false
  property color foreground: Color.foreground
  property color accent: Color.accent
  readonly property alias containsMouse: mouse.containsMouse
  readonly property bool hot: hasCursor || mouse.containsMouse
  readonly property int trackHeight: Math.max(22, Math.round(Style.spacing.controlHeight * 0.55))
  readonly property int trackWidth: Math.round(trackHeight * 1.9)
  readonly property int knobSize: Math.max(6, Math.round(trackHeight * 0.72))
  readonly property int knobInset: Math.max(1, Math.round((trackHeight - knobSize) / 2))
  readonly property int pad: Style.space(6)

  Accessible.role: Accessible.CheckBox
  Accessible.name: "Share this computer"
  Accessible.checked: checked
  Accessible.onPressAction: if (!busy) toggled()

  signal toggled()
  signal hovered(bool isHovered)

  implicitWidth: trackWidth + pad * 2
  implicitHeight: trackHeight + pad * 2

  Rectangle {
    id: track
    width: root.trackWidth
    height: root.trackHeight
    anchors.centerIn: parent
    radius: Style.cornerRadius > 0 ? height / 2 : 0
    color: root.checked
      ? Style.selectedFillFor(root.foreground, root.accent)
      : root.hot ? Style.hoverFillFor(root.foreground, root.accent) : Style.normalFillFor(root.foreground, root.accent)
    Behavior on color { ColorAnimation { duration: Style.duration(120) } }

    Rectangle {
      width: root.knobSize
      height: root.knobSize
      radius: Style.cornerRadius > 0 ? height / 2 : 0
      x: root.checked ? track.width - width - root.knobInset : root.knobInset
      anchors.verticalCenter: parent.verticalCenter
      color: root.checked ? Style.selectedStateColor(root.foreground, root.accent) : Qt.darker(root.foreground, 1.25)
      Behavior on x { NumberAnimation { duration: Style.duration(120); easing.type: Easing.OutCubic } }
      Behavior on color { ColorAnimation { duration: Style.duration(120) } }
    }
  }

  MouseArea {
    id: mouse
    anchors.fill: parent
    hoverEnabled: true
    cursorShape: Qt.PointingHandCursor
    onContainsMouseChanged: root.hovered(containsMouse)
    onClicked: if (!root.busy) root.toggled()
  }
}
