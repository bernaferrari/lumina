import QtQuick

// One texture per invitation. The host supplies the four-module quiet zone.
// Keep the logical size fixed through refreshes, including on fractional scales.
Canvas {
  id: code
  required property var rows
  smooth: false
  Accessible.role: Accessible.Graphic
  Accessible.name: "Scan with Lumina to pair this computer"
  onRowsChanged: requestPaint()
  onAvailableChanged: if (available) requestPaint()
  onVisibleChanged: if (visible) requestPaint()

  onPaint: {
    var ctx = getContext("2d")
    ctx.clearRect(0, 0, width, height)
    var count = rows.length
    if (!count) return
    var cell = Math.floor(Math.min(width, height) / count)
    var left = Math.floor((width - cell * count) / 2)
    var top = Math.floor((height - cell * count) / 2)
    ctx.fillStyle = "#ffffff"
    ctx.fillRect(0, 0, width, height)
    ctx.fillStyle = "#000000"
    for (var y = 0; y < count; y++) {
      var line = rows[y]
      for (var x = 0; x < count; x++) {
        if (line.charAt(x) === "1") ctx.fillRect(left + x * cell, top + y * cell, cell, cell)
      }
    }
  }
}
