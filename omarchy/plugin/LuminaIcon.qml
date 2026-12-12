import QtQuick
import qs.Commons
import qs.Commons as Commons

// A pixel monitor drawn natively, like the Tailscale mark: hollow when sharing is
// off, lit when it's on, and a dot in the corner while someone is watching.
Item {
  id: root

  property real iconSize: Style.font.icon
  property color color: Commons.Color.foreground
  property color badgeColor: Commons.Color.accent
  property bool sharing: false
  property bool watched: false

  width: iconSize
  height: iconSize
  implicitWidth: iconSize
  implicitHeight: iconSize

  // Leave room for the lit screen even on a compact bar.
  readonly property int stroke: Math.max(1, Math.round(iconSize / 11))

  // Screen
  Rectangle {
    id: screen
    x: 0
    y: Math.round(root.iconSize * 0.08)
    width: root.iconSize
    height: Math.round(root.iconSize * 0.64)
    color: "transparent"
    // Explicit edges keep the outline the same thickness at small bar sizes.
    Rectangle { x: 0; y: 0; width: parent.width; height: root.stroke; color: root.color }
    Rectangle { x: 0; y: parent.height - root.stroke; width: parent.width; height: root.stroke; color: root.color }
    Rectangle { x: 0; y: root.stroke; width: root.stroke; height: parent.height - 2 * root.stroke; color: root.color }
    Rectangle { x: parent.width - root.stroke; y: root.stroke; width: root.stroke; height: parent.height - 2 * root.stroke; color: root.color }

    Rectangle {
      visible: root.sharing
      anchors.fill: parent
      anchors.margins: root.stroke + Math.max(1, Math.round(root.iconSize / 16))
      color: root.color
      opacity: 0.85
    }
  }

  // Stand
  Rectangle {
    x: Math.round((root.iconSize - width) / 2)
    y: screen.y + screen.height
    width: root.stroke
    height: Math.max(1, root.iconSize - root.stroke - y)
    color: root.color
  }
  Rectangle {
    x: Math.round((root.iconSize - width) / 2)
    y: root.iconSize - root.stroke
    width: Math.round(root.iconSize * 0.5)
    height: root.stroke
    color: root.color
  }

  // Someone is watching
  Rectangle {
    visible: root.watched
    width: Math.max(3, Math.round(root.iconSize * 0.34))
    height: width
    radius: width / 2
    x: root.iconSize - width
    y: 0
    color: root.badgeColor
  }
}
