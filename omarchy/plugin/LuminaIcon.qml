import QtQuick
import QtQuick.Shapes
import qs.Commons
import qs.Commons as Commons

// The same open frame and four-point star as assets/icon.svg, without the
// launcher tile or glow. Keep the frame visible when the host is offline.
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

  Shape {
    width: 48
    height: 48
    transformOrigin: Item.TopLeft
    scale: root.iconSize / 48
    preferredRendererType: Shape.CurveRenderer

    ShapePath {
      strokeColor: root.color
      strokeWidth: 6
      capStyle: ShapePath.RoundCap
      fillColor: "transparent"
      PathSvg { path: "M36 3 H15 Q3 3 3 15 V36 M12 45 H33 Q45 45 45 33 V12" }
    }

    ShapePath {
      strokeWidth: -1
      fillColor: root.sharing ? root.color : "transparent"
      PathSvg { path: "M24 10 Q26 22 38 24 Q26 26 24 38 Q22 26 10 24 Q22 22 24 10 Z" }
    }
  }

  Rectangle {
    visible: root.watched
    width: Math.max(4, Math.round(root.iconSize * 0.36))
    height: width
    radius: width / 2
    anchors.right: parent.right
    anchors.top: parent.top
    color: root.badgeColor
  }
}
