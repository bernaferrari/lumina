import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import qs.Commons
import qs.Commons as Commons
import qs.Ui

// Lumina in the Omarchy bar. Left click opens the panel, right click turns sharing
// on or off, the dot means someone is watching. Built from the same parts as the
// Tailscale widget so it behaves like the rest of Omarchy: j/k to move, Enter to act.
Panel {
  id: root
  moduleName: "lumina"
  ipcTarget: "lumina"
  manageIpc: false

  property int cursor: 0
  property bool cursorActive: false
  // Forget asks once: the first press arms it, the second within a few seconds confirms.
  property string armedForget: ""
  property real minimumOpenHeight: 0

  readonly property color foreground: bar ? bar.foreground : Commons.Color.foreground
  readonly property color urgent: bar ? bar.urgent : Commons.Color.urgent
  readonly property color accent: Commons.Color.accent
  readonly property color dim: Qt.darker(foreground, 1.55)
  readonly property string fontFamily: bar ? bar.fontFamily : Style.font.family
  readonly property color barIconColor: lumina.active ? barForeground : Qt.darker(barForeground, 1.55)

  // Tailscale reaches it from anywhere, so it wins over the local address.
  readonly property string address: lumina.tailscaleAddress !== "" ? lumina.tailscaleAddress : lumina.lanAddress

  // Updates stay out of sight until there is one to install.
  readonly property bool updateShown: {
    var state = String(lumina.updateState.state || "")
    return lumina.installed && (state === "available" || state === "downloaded" || state === "waiting")
  }

  // One flat list of actionable rows; the panel's sections are views over it.
  readonly property var rows: {
    var list = []
    if (!lumina.installed) return list
    // Decline is row 0, where `ask()` puts the cursor.
    if (lumina.asking) { list.push({ key: "decline" }); list.push({ key: "view" }); list.push({ key: "control" }); list.push({ key: "control_with_files" }) }
    list.push({ key: "toggle" })
    if (lumina.active && !lumina.asking && lumina.pairLink) list.push({ key: "link" })
    if (lumina.active && !lumina.asking && root.address !== "") list.push({ key: "address" })
    for (var i = 0; i < lumina.devices.length; i++) list.push({ key: "device:" + lumina.devices[i].id })
    if (lumina.appInstalled) list.push({ key: "app" })
    if (root.updateShown) list.push({ key: "update" })
    return list
  }

  function rowIndex(key) {
    for (var i = 0; i < rows.length; i++) if (rows[i].key === key) return i
    return -1
  }

  function hasCursor(key) {
    return cursorActive && selectedRowKey() === key
  }

  function selectedRowKey() {
    return rows.length > 0 ? rows[Math.max(0, Math.min(cursor, rows.length - 1))].key : ""
  }

  function activateCursor() {
    var key = selectedRowKey()
    if (cursorActive && key !== "") activate(key)
  }

  function activate(key) {
    if (key === "decline" || key === "view" || key === "control" || key === "control_with_files") lumina.answer(key)
    else if (key === "toggle") lumina.toggleSharing()
    else if (key === "link") lumina.copy(lumina.pairLink)
    else if (key === "address") lumina.copy(root.address)
    else if (key === "app") { lumina.openApp(); close() }
    else if (key === "update") lumina.update()
    else if (key.indexOf("device:") === 0) {
      if (lumina.actionBusy) return
      var id = key.substr(7)
      if (root.armedForget === id) { root.armedForget = ""; lumina.forget(id) }
      else { root.armedForget = id; disarm.restart() }
    }
  }

  Timer { id: disarm; interval: 4000; onTriggered: root.armedForget = "" }

  // The pairing code shows itself while sharing, like Omarchy's Wi‑Fi share card.
  function showPairing() {
    if (root.opened) lumina.ensurePairing()
  }

  Connections {
    target: lumina
    function onActiveChanged() { root.showPairing() }
    function onAskingChanged() { root.showPairing(); root.followQuestion() }
    // Another device still waiting keeps the panel open for its question.
    function onAnswerSent() { if (lumina.askingCount <= 1) root.close() }
  }

  // A different device's question starts back on Decline, so a choice made for one
  // request can't land on the next one that replaced it.
  property string shownQuestionId: ""
  function followQuestion() {
    var id = lumina.asking ? String(lumina.asking.id || "") : ""
    if (id === shownQuestionId) return
    shownQuestionId = id
    cursor = 0
    if (id === "") cursorActive = false
  }

  function reveal(item) {
    if (!root.opened || !item.visible || flick.height <= 0) return
    var top = item.mapToItem(column, 0, 0).y
    var bottom = top + item.height
    if (top < flick.contentY) flick.contentY = Math.max(0, top)
    else if (bottom > flick.contentY + flick.height) flick.contentY = Math.max(0, bottom - flick.height)
  }

  function moveCursor(dy) {
    if (rows.length === 0) return
    cursorActive = true
    cursor = Math.max(0, Math.min(rows.length - 1, cursor + dy))
  }

  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  onOpenedChanged: {
    lumina.pairingVisible = opened
    if (opened) {
      flick.contentY = 0
      minimumOpenHeight = column.implicitHeight
      cursorActive = false
      cursor = 0
      lumina.refresh()
      root.showPairing()
      Qt.callLater(function() { keyCatcher.forceActiveFocus() })
    } else {
      minimumOpenHeight = 0
      // The pairing link is a credential: it never outlives the panel.
      lumina.clearPairing()
      root.armedForget = ""
    }
  }

  Service {
    id: lumina
    settings: root.settings
  }

  IpcHandler {
    target: root.ipcTarget
    function open(): void { root.open() }
    function close(): void { root.close() }
    function show(): void { root.open() }
    function hide(): void { root.close() }
    function toggle(): void { root.toggle() }
    function refresh(): string { lumina.refresh(); return "ok" }
    function start(): string { lumina.start(); return "ok" }
    function stop(): string { lumina.stop(); return "ok" }
    function toggleSharing(): string { lumina.toggleSharing(); return "ok" }
    function pair(): string { root.open(); lumina.pair(); return "ok" }
    // The host calls this when a device asks to connect: show the question right away.
    function ask(): string { root.open(); lumina.refresh(); root.cursorActive = true; root.cursor = 0; return "ok" }
    function status(): string { return lumina.summary }
  }

  BarIconButton {
    id: button
    tooltipText: "Lumina · " + lumina.summary
    Accessible.role: Accessible.Button
    Accessible.name: tooltipText
    Accessible.onPressAction: root.toggle()
    anchors.fill: parent
    bar: root.bar
    iconComponent: Component {
      Item {
        LuminaIcon {
          anchors.centerIn: parent
          iconSize: Style.space(11)
          color: root.barIconColor
          badgeColor: root.accent
          sharing: lumina.active
          watched: lumina.viewers > 0
        }
      }
    }
    onPressed: function(buttonCode) {
      if (buttonCode === Qt.RightButton) lumina.toggleSharing()
      else if (buttonCode === Qt.MiddleButton) lumina.refresh()
      else root.toggle()
    }
  }

  KeyboardPanel {
    id: panel
    anchorItem: button
    owner: root
    bar: root.bar
    open: root.opened
    focusTarget: keyCatcher
    contentWidth: panel.fittedContentWidth(Style.space(380))
    contentHeight: panel.fittedContentHeight(Math.max(column.implicitHeight, root.minimumOpenHeight), Style.space(640))

    PanelKeyCatcher {
      id: keyCatcher
      anchors.fill: parent
      onMoveRequested: function(dx, dy) {
        if (!root.cursorActive) { root.cursorActive = true; return }
        root.moveCursor(dy || dx)
      }
      onActivateRequested: root.activateCursor()
      onCloseRequested: root.close()
      onTabRequested: function(direction) { root.switchPanel(direction) }
      onTextKey: function(t) {
        if (t === "t" || t === "T") lumina.toggleSharing()
        else if (t === "p" || t === "P") lumina.pair()
        else if (t === "c" || t === "C") lumina.copy(root.address)
        else if (t === "y" || t === "Y") { if (lumina.pairLink !== "") lumina.copy(lumina.pairLink) }
        else if (t === "n" || t === "N") lumina.setNearby(!lumina.nearbyEnabled)
        else if (t === "r" || t === "R") lumina.refresh()
      }

      Flickable {
        id: flick
        anchors.fill: parent
        contentWidth: width
        contentHeight: column.implicitHeight
        clip: true
        boundsBehavior: Flickable.StopAtBounds
        interactive: contentHeight > height
        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

        Column {
          id: column
          width: flick.width
          spacing: Style.space(12)
          onImplicitHeightChanged: if (root.opened) root.minimumOpenHeight = Math.max(root.minimumOpenHeight, implicitHeight)

          Item {
            id: header
            width: parent.width
            implicitHeight: hero.implicitHeight
            readonly property bool ringVisible: root.hasCursor("toggle")
            onRingVisibleChanged: if (ringVisible) Qt.callLater(function() { if (header.ringVisible) root.reveal(header) })

            PanelHero {
              id: hero
              width: parent.width
              title: "Lumina"
              meta: lumina.summary
              foreground: root.foreground
              fontFamily: root.fontFamily
              iconOpacity: lumina.active ? 1.0 : 0.5
              iconComponent: Component {
                LuminaIcon {
                  iconSize: Style.font.display
                  color: root.foreground
                  badgeColor: root.accent
                  sharing: lumina.active
                  watched: lumina.viewers > 0
                }
              }
              trailingControl: Component {
                SharingSwitch {
                  id: sharingSwitch
                  visible: lumina.installed
                  checked: lumina.active
                  busy: lumina.busy
                  hasCursor: header.ringVisible
                  foreground: hero.foreground
                  onHovered: function(on) { if (on) { root.cursorActive = true; root.cursor = root.rowIndex("toggle") } }
                  onToggled: lumina.toggleSharing()

                  PanelToolTip {
                    visible: sharingSwitch.containsMouse
                    text: lumina.active ? "Stop sharing this computer" : "Share this computer"
                    fontFamily: hero.fontFamily
                  }
                }
              }
            }
          }

          // Someone asks to connect: the one thing that matters until it's answered.
          Rectangle {
            visible: lumina.installed && lumina.asking !== null
            width: parent.width
            implicitHeight: askColumn.implicitHeight + Style.space(24)
            color: "transparent"
            border.width: 1
            border.color: root.accent

            Column {
              id: askColumn
              anchors.left: parent.left
              anchors.right: parent.right
              anchors.top: parent.top
              anchors.margins: Style.space(12)
              spacing: Style.space(6)

              Text {
                textFormat: Text.PlainText
                width: parent.width
                text: lumina.asking ? "“" + lumina.asking.name + "” wants to connect" : ""
                color: root.foreground
                font.family: root.fontFamily
                font.pixelSize: Style.font.heading
                font.bold: true
                wrapMode: Text.WordWrap
              }

              // The name is whatever the device said about itself.
              Text {
                textFormat: Text.PlainText
                width: parent.width
                text: lumina.asking
                  ? "Name sent by the device, not verified · " + lumina.asking.from
                    + (lumina.askingCount > 1 ? " · " + (lumina.askingCount - 1) + " more waiting" : "")
                  : ""
                color: root.dim
                font.family: root.fontFamily
                font.pixelSize: Style.font.bodySmall
                wrapMode: Text.WordWrap
              }

              Text {
                textFormat: Text.PlainText
                width: parent.width
                text: "Allow only if your device shows this code"
                color: root.dim
                font.family: root.fontFamily
                font.pixelSize: Style.font.bodySmall
                wrapMode: Text.WordWrap
              }

              Text {
                textFormat: Text.PlainText
                width: parent.width
                text: lumina.asking ? lumina.asking.code : ""
                color: root.foreground
                font.family: root.fontFamily
                font.pixelSize: Style.font.heading
                font.bold: true
                wrapMode: Text.NoWrap
                maximumLineCount: 1
              }

              // Decline first, where the cursor lands: a stray Enter never lets anyone in.
              Flow {
                width: parent.width
                spacing: Style.space(8)
                topPadding: Style.space(4)
                AskButton { rowKey: "decline"; label: "Decline" }
                AskButton { rowKey: "view"; label: "View only" }
                AskButton { rowKey: "control"; label: "Full control" }
                AskButton { rowKey: "control_with_files"; label: "Full control + files" }
              }
            }
          }

          Text {
            textFormat: Text.PlainText
            visible: lumina.actionStatus !== "" || lumina.lastError !== ""
            width: parent.width
            text: lumina.actionStatus !== "" ? lumina.actionStatus : lumina.lastError
            color: lumina.lastError !== "" && lumina.actionStatus === "" ? root.urgent : root.dim
            font.family: root.fontFamily
            font.pixelSize: Style.font.bodySmall
            wrapMode: Text.WordWrap
          }

          CursorSurface {
            visible: !lumina.installed
            width: parent.width
            implicitHeight: missing.implicitHeight + Style.spacing.rowPaddingX
            foreground: root.foreground

            Text {
              id: missing
              anchors.left: parent.left
              anchors.right: parent.right
              anchors.verticalCenter: parent.verticalCenter
              anchors.margins: Style.space(12)
              text: "lumina-host-agent isn’t installed or isn’t on PATH. Run Lumina’s Omarchy installer, then reopen this panel."
              color: root.dim
              font.family: root.fontFamily
              font.pixelSize: Style.font.body
              wrapMode: Text.WordWrap
            }
          }

          // Sharing: the code to scan, big enough to scan from across the desk. It steps
          // aside while someone asks to connect, so the question is all there is to read.
          Column {
            visible: lumina.installed && lumina.active && lumina.asking === null
            width: parent.width
            spacing: Style.space(10)
            topPadding: Style.space(4)

            Rectangle {
              id: qrCard
              readonly property int modules: lumina.pairRows.length
              readonly property real side: Math.min(parent.width, Style.space(248))
              width: Math.floor(side)
              height: width
              anchors.horizontalCenter: parent.horizontalCenter
              color: "transparent"
              border.width: modules > 0 ? 0 : 1
              border.color: root.dim

              PairingCode {
                anchors.fill: parent
                rows: lumina.pairRows
                visible: qrCard.modules > 0
              }

              Text {
                visible: qrCard.modules === 0
                anchors.centerIn: parent
                width: parent.width - Style.space(32)
                horizontalAlignment: Text.AlignHCenter
                wrapMode: Text.WordWrap
                text: lumina.pairing ? "Making a code…" : lumina.pairLink ? "QR code unavailable. Copy the pairing link below." : (lumina.lastError !== "" ? lumina.lastError + "\nClick to try again" : "Click for a code")
                color: root.dim
                font.family: root.fontFamily
                font.pixelSize: Style.font.bodySmall
              }

              // The code makes itself; a click is the way back when it couldn't.
              MouseArea {
                anchors.fill: parent
                enabled: qrCard.modules === 0 && !lumina.pairing
                cursorShape: enabled ? Qt.PointingHandCursor : Qt.ArrowCursor
                onClicked: lumina.pair()
              }
            }

            Text {
              width: parent.width
              horizontalAlignment: Text.AlignHCenter
              text: qrCard.modules ? "Scan with Lumina on your phone" : "Pair this computer"
              color: root.foreground
              font.family: root.fontFamily
              font.pixelSize: Style.font.body
            }
          }

          ActionRow {
            visible: lumina.installed && lumina.active && !lumina.asking && lumina.pairLink !== ""
            rowKey: "link"
            glyph: "󰌷"
            title: "Pairing link"
            subtitle: "Share only with a trusted device"
            trailing: lumina.copied === "link" ? "Copied" : "Copy"
            trailingReserve: "Copied"
            trailingButton: true
          }

          ActionRow {
            visible: lumina.installed && lumina.active && root.address !== "" && lumina.asking === null
            rowKey: "address"
            glyph: lumina.tailscaleAddress !== "" ? "󰖂" : "󰈀"
            title: root.address
            subtitle: lumina.tailscaleAddress !== "" ? "Or type this address · Tailscale" : "Or type this address · this network"
            trailing: lumina.copied === "address" ? "Copied" : "Copy"
            trailingReserve: "Copied"
            trailingButton: true
          }

          Text {
            visible: lumina.installed && !lumina.active
            width: parent.width
            text: "Turn sharing on, then scan the code with Lumina on your phone."
            color: root.dim
            font.family: root.fontFamily
            font.pixelSize: Style.font.bodySmall
            wrapMode: Text.WordWrap
          }

          // Who can connect, and a way to take that back.
          Column {
            visible: lumina.installed && lumina.devices.length > 0
            width: parent.width
            spacing: Style.space(4)

            PanelSeparator { foreground: root.foreground }

            Text {
              width: parent.width
              topPadding: Style.space(4)
              text: lumina.devices.length === 1 ? "1 device can connect" : lumina.devices.length + " devices can connect"
              color: root.dim
              font.family: root.fontFamily
              font.pixelSize: Style.font.caption
            }

            Repeater {
              model: lumina.devicesModel
              ActionRow {
                required property string deviceId
                required property string deviceName
                required property real lastUsedMs
                rowKey: "device:" + deviceId
                glyph: "󰄜"
                title: deviceName
                subtitle: root.armedForget === deviceId ? "It won’t be able to connect until you pair it again" : lumina.lastUsedLabel({ lastUsedMs: lastUsedMs })
                trailing: lumina.forgettingId === deviceId ? "Forgetting…" : root.armedForget === deviceId ? "Forget it" : "Forget"
                trailingReserve: "Forgetting…"
                trailingButton: true
                enabled: !lumina.actionBusy
              }
            }
          }

          PanelSeparator { visible: lumina.installed && lumina.appInstalled; foreground: root.foreground }

          ActionRow {
            visible: lumina.installed && lumina.appInstalled
            rowKey: "app"
            glyph: "󰍹"
            title: "Open Lumina"
            subtitle: "Connect to your other computers"
            trailing: ""
          }

          Text {
            visible: lumina.installed && lumina.active && lumina.asking === null && lumina.shortFingerprint !== ""
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            textFormat: Text.PlainText
            text: "Security code · " + lumina.shortFingerprint
            color: root.dim
            font.family: root.fontFamily
            font.pixelSize: Style.font.caption
          }

          PanelSeparator { visible: root.updateShown; foreground: root.foreground }

          ActionRow {
            visible: root.updateShown
            rowKey: "update"
            glyph: "󰑐"
            title: lumina.updateState.available ? "Lumina " + lumina.updateState.available + " is ready" : "Lumina update"
            subtitle: lumina.updateState.message || ""
            trailing: lumina.updateBusy ? "Working…" : lumina.updateState.state === "waiting" ? "Cancel" : "Update"
            trailingReserve: "Checking…"
            trailingButton: true
            enabled: !lumina.updateBusy
          }
        }
      }
    }
  }

  component AskButton: Rectangle {
    id: askButton
    property string rowKey: ""
    property string label: ""
    property bool primary: false
    enabled: !lumina.actionBusy
    opacity: enabled ? 1 : 0.6
    readonly property bool focused: root.hasCursor(rowKey)
    onFocusedChanged: if (focused) Qt.callLater(function() { if (askButton.focused) root.reveal(askButton) })
    Accessible.role: Accessible.Button
    Accessible.name: label
    Accessible.onPressAction: if (enabled) root.activate(rowKey)
    implicitWidth: askLabel.implicitWidth + Style.space(28)
    implicitHeight: askLabel.implicitHeight + Style.space(14)
    color: primary || focused ? root.accent : "transparent"
    border.width: 1
    border.color: root.accent

    Text {
      id: askLabel
      anchors.centerIn: parent
      text: askButton.label
      color: askButton.primary || askButton.focused ? Commons.Color.background : root.accent
      font.family: root.fontFamily
      font.pixelSize: Style.font.body
      font.bold: true
    }

    MouseArea {
      id: askMouse
      anchors.fill: parent
      hoverEnabled: true
      cursorShape: Qt.PointingHandCursor
      onPositionChanged: { root.cursorActive = true; root.cursor = root.rowIndex(askButton.rowKey) }
      onClicked: root.activate(askButton.rowKey)
    }
  }

  component ActionRow: CursorSurface {
    id: actionRow
    property string rowKey: ""
    property string glyph: ""
    property string title: ""
    property string subtitle: ""
    property string trailing: ""
    property string trailingReserve: ""
    property bool trailingButton: false

    width: parent ? parent.width : 0
    hasCursor: root.hasCursor(rowKey)
    onHasCursorChanged: if (hasCursor) Qt.callLater(function() { if (actionRow.hasCursor) root.reveal(actionRow) })
    Accessible.role: Accessible.Button
    Accessible.name: title + (trailing ? ", " + trailing : "")
    Accessible.description: subtitle
    Accessible.onPressAction: if (enabled) root.activate(rowKey)
    foreground: root.foreground
    implicitHeight: inner.implicitHeight + Style.spacing.rowPaddingX

    RowLayout {
      id: inner
      anchors.left: parent.left
      anchors.right: parent.right
      anchors.verticalCenter: parent.verticalCenter
      anchors.leftMargin: Style.space(10)
      anchors.rightMargin: Style.space(10)
      spacing: Style.space(10)

      Text {
        text: actionRow.glyph
        color: actionRow.hasCursor ? root.foreground : root.dim
        font.family: root.fontFamily
        font.pixelSize: Style.font.heading
        Layout.preferredWidth: Style.space(22)
        horizontalAlignment: Text.AlignHCenter
        Layout.alignment: Qt.AlignVCenter
      }

      ColumnLayout {
        Layout.fillWidth: true
        spacing: Style.space(1)

        Text {
          textFormat: Text.PlainText
          Layout.fillWidth: true
          text: actionRow.title
          color: root.foreground
          font.family: root.fontFamily
          font.pixelSize: Style.font.body
          elide: Text.ElideRight
        }

        Text {
          textFormat: Text.PlainText
          Layout.fillWidth: true
          visible: actionRow.subtitle !== ""
          text: actionRow.subtitle
          color: root.dim
          font.family: root.fontFamily
          font.pixelSize: Style.font.caption
          elide: Text.ElideRight
        }
      }

      Text {
        visible: actionRow.trailing !== "" && !actionRow.trailingButton
        text: actionRow.trailing
        color: root.dim
        font.family: root.fontFamily
        font.pixelSize: Style.font.caption
        Layout.alignment: Qt.AlignVCenter
      }

      // A real button, not a whisper: the row's one action, in the accent.
      Rectangle {
        visible: actionRow.trailingButton
        Layout.alignment: Qt.AlignVCenter
        implicitWidth: Math.max(buttonLabel.implicitWidth, buttonMetrics.advanceWidth(actionRow.trailingReserve)) + Style.space(20)
        implicitHeight: buttonLabel.implicitHeight + Style.space(10)
        color: actionRow.hasCursor ? root.accent : "transparent"
        border.width: 1
        border.color: root.accent

        FontMetrics {
          id: buttonMetrics
          font: buttonLabel.font
        }

        Text {
          id: buttonLabel
          anchors.centerIn: parent
          text: actionRow.trailing
          color: actionRow.hasCursor ? Commons.Color.background : root.accent
          font.family: root.fontFamily
          font.pixelSize: Style.font.bodySmall
          font.bold: true
        }
      }
    }

    MouseArea {
      anchors.fill: parent
      hoverEnabled: true
      cursorShape: Qt.PointingHandCursor
      onPositionChanged: { root.cursorActive = true; root.cursor = Math.max(0, root.rowIndex(actionRow.rowKey)) }
      onClicked: root.activate(actionRow.rowKey)
    }
  }
}
