import QtQuick
import QtQuick.Controls
import QtQuick.Layouts
import Quickshell
import Quickshell.Io
import qs.Commons
import qs.Commons as Commons
import qs.Ui
import qs.Ui as Ui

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

  readonly property color foreground: bar ? bar.foreground : Commons.Color.foreground
  readonly property color urgent: bar ? bar.urgent : Commons.Color.urgent
  readonly property color accent: Commons.Color.accent
  readonly property color dim: Qt.rgba(foreground.r, foreground.g, foreground.b, 0.85)
  readonly property string fontFamily: bar ? bar.fontFamily : Style.font.family
  readonly property color barIconColor: lumina.active ? barForeground : Qt.darker(barForeground, 1.55)

  // Tailscale reaches it from anywhere, so it wins over the local address.
  readonly property string address: lumina.statusError !== "" || !lumina.running ? "" : lumina.tailscaleAddress !== "" ? lumina.tailscaleAddress : lumina.lanAddress

  // Updates stay out of sight until there is one to install.
  readonly property bool updateShown: {
    var state = String(lumina.updateState.state || "")
    return lumina.installed && (state === "available" || state === "downloaded" || state === "waiting")
  }

  // One flat list of actionable rows; the panel's sections are views over it.
  readonly property var rows: {
    var list = []
    if (!lumina.installed) return list
    if (lumina.asking) {
      list.push({ key: "decline" }, { key: "control" })
      if (requestGrant !== "view") list.push({ key: "files" })
      list.push({ key: "pair" })
      return list
    }
    list.push({ key: "toggle" }, { key: "nearby" })
    if (lumina.active && lumina.pairLink) list.push({ key: "link" })
    if (lumina.active && root.address !== "") list.push({ key: "address" })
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
    if (lumina.asking) {
      if (lumina.actionBusy || shownQuestionId !== lumina.asking.id) return
      if (key === "decline") lumina.answer("decline")
      else if (key === "control") {
        cursor = 1
        requestGrant = requestGrant === "view" ? "control" : "view"
      } else if (key === "files" && requestGrant !== "view") {
        cursor = 2
        requestGrant = requestGrant === "control" ? "control_with_files" : "control"
      } else if (key === "pair") lumina.answer(requestGrant)
      return
    }
    if (key === "toggle") lumina.toggleSharing()
    else if (key === "nearby") lumina.setNearby(!lumina.nearbyEnabled)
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
  property string requestGrant: "view"
  property string shownQuestionId: ""
  function followQuestion() {
    var id = lumina.asking ? String(lumina.asking.id || "") : ""
    if (id === shownQuestionId) return
    shownQuestionId = id
    requestGrant = "view"
    cursor = 0
    cursorActive = id !== ""
  }

  function reveal(item) {
    var flick = panel.loadedContent ? panel.loadedContent.viewport : null
    if (!root.opened || !item.visible || !flick || flick.height <= 0) return
    flick.cancelFlick()
    var top = item.mapToItem(flick.contentItem, 0, 0).y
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
      if (panel.loadedContent) {
        panel.loadedContent.viewport.cancelFlick()
        panel.loadedContent.viewport.contentY = 0
      }
      cursorActive = !!lumina.asking
      requestGrant = "view"
      cursor = 0
      lumina.refresh()
      root.showPairing()
    } else {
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
          x: (parent.width - width) / 2
          y: (parent.height - height) / 2
          iconSize: button.iconSize
          color: root.barIconColor
          badgeColor: root.urgent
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
    focusTarget: panel.loadedContent
    contentWidth: panel.fittedContentWidth(Style.space(380))
    contentHeight: panel.fittedContentHeight(panel.loadedContentHeight, Style.space(560))

    content: PanelKeyCatcher {
      property alias viewport: flick
      // Avoid empty glyph boxes when the user has removed Nerd Fonts.
      readonly property string symbolFont: {
        var families = Qt.fontFamilies()
        var symbols = /Nerd Font|NerdFont|Symbols Nerd|Material Design Icons/i
        if (symbols.test(root.fontFamily)) return root.fontFamily
        return families.find(function(family) { return symbols.test(family) }) || ""
      }
      implicitHeight: column.implicitHeight
      anchors.fill: parent
      onMoveRequested: function(dx, dy) {
        if (!root.cursorActive) { root.cursorActive = true; return }
        root.moveCursor(dy || dx)
      }
      onActivateRequested: root.activateCursor()
      onCloseRequested: root.close()
      onTabRequested: function(direction) { root.switchPanel(direction) }
      onTextKey: function(t) {
        if (lumina.asking) return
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
        flickableDirection: Flickable.VerticalFlick
        interactive: contentHeight > height
        ScrollBar.vertical: ScrollBar { policy: ScrollBar.AsNeeded }

        Column {
          id: column
          width: flick.width
          spacing: Style.space(12)

          Item {
            id: header
            visible: !lumina.asking
            width: parent.width
            implicitHeight: hero.implicitHeight
            function focusHero() { root.cursorActive = true; root.cursor = root.rowIndex("toggle") }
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
                  color: hero.foreground
                  badgeColor: Commons.Color.accent
                  sharing: lumina.active
                  watched: lumina.viewers > 0
                }
              }
              trailingControl: Component {
                ToggleSwitch {
                  id: sharingSwitch
                  visible: lumina.installed
                  checked: lumina.active
                  busy: lumina.busy
                  hasCursor: header.ringVisible
                  foreground: hero.foreground
                  Accessible.role: Accessible.CheckBox
                  Accessible.name: "Share this computer"
                  Accessible.checked: checked
                  Accessible.onPressAction: if (!busy) lumina.toggleSharing()
                  onHovered: function(on) { if (on) header.focusHero() }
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

          ActionRow {
            visible: lumina.installed && !lumina.asking
            rowKey: "nearby"
            glyph: "󰖩"
            title: "Nearby discovery"
            subtitle: lumina.statusError !== "" ? "Status unavailable" : lumina.viewers > 0 ? "Available after the session ends"
              : !lumina.nearbyEnabled ? "Use an invitation or address"
              : !lumina.running ? "Visible when sharing starts"
              : lumina.nearbyReady ? "Visible on this network" : "Waiting for the network…"
            isSwitch: true
            switchedOn: lumina.nearbyEnabled
            enabled: lumina.statusError === "" && !lumina.busy && lumina.viewers === 0 && !lumina.answerPending
          }

          ConnectionRequest {
            width: parent.width
            visible: lumina.installed && !!lumina.asking
            question: lumina.asking
            waiting: lumina.askingCount
            busy: lumina.actionBusy
            grant: root.requestGrant
            foreground: root.foreground
            accent: root.accent
            fontFamily: root.fontFamily
            cursorKey: visible && root.cursorActive ? root.selectedRowKey() : ""
            onChoose: function(key) { root.activate(key) }
            onReveal: function(item) { if (item.hasCursor) root.reveal(item) }
          }

          Text {
            textFormat: Text.PlainText
            readonly property string problem: lumina.lastError || lumina.statusError || lumina.devicesError
            visible: lumina.actionStatus !== "" || problem !== ""
            width: parent.width
            text: lumina.actionStatus !== "" ? lumina.actionStatus : problem
            color: problem !== "" && lumina.actionStatus === "" ? root.urgent : root.dim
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
            visible: lumina.installed && lumina.statusError === "" && lumina.active && lumina.running && lumina.asking === null
            width: parent.width
            spacing: Style.space(10)
            topPadding: Style.space(4)

            Rectangle {
              id: qrCard
              readonly property int modules: lumina.pairRows.length
              readonly property real side: Math.min(parent.width, Style.space(248))
              width: Math.floor(side)
              height: modules > 0 || lumina.pairing ? width : Style.space(96)
              anchors.horizontalCenter: parent.horizontalCenter
              color: "transparent"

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
                wrapMode: Text.Wrap
                text: lumina.pairing ? "Making a code…" : lumina.pairLink ? "QR code unavailable. Copy the pairing link below." : (lumina.pairingError !== "" ? lumina.pairingError + "\nClick to try again" : "Click for a code")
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
            subtitle: "For trusted devices only"
            trailing: lumina.copied === "link" ? "Copied" : "Copy"
            trailingReserve: "Copied"
            trailingButton: true
          }

          ActionRow {
            visible: lumina.installed && lumina.active && root.address !== "" && lumina.asking === null
            rowKey: "address"
            glyph: lumina.tailscaleAddress !== "" ? "󰖂" : "󰈀"
            title: root.address
            subtitle: lumina.tailscaleAddress !== "" ? "Tailscale address" : "Local network address"
            trailing: lumina.copied === "address" ? "Copied" : "Copy"
            trailingReserve: "Copied"
            trailingButton: true
          }

          Text {
            visible: !lumina.asking && lumina.installed && !lumina.active
            width: parent.width
            text: "Turn sharing on, then scan the code with Lumina on your phone."
            color: root.dim
            font.family: root.fontFamily
            font.pixelSize: Style.font.bodySmall
            wrapMode: Text.WordWrap
          }

          // Who can connect, and a way to take that back.
          Column {
            visible: !lumina.asking && lumina.installed && lumina.devices.length > 0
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

          PanelSeparator { visible: !lumina.asking && lumina.installed && lumina.appInstalled; foreground: root.foreground }

          ActionRow {
            visible: !lumina.asking && lumina.installed && lumina.appInstalled
            rowKey: "app"
            glyph: "󰍹"
            title: "Open Lumina"
            subtitle: "Manage paired devices"
            trailing: ""
          }

          Text {
            visible: lumina.installed && lumina.statusError === "" && lumina.active && lumina.running && lumina.asking === null && lumina.shortFingerprint !== ""
            width: parent.width
            horizontalAlignment: Text.AlignHCenter
            textFormat: Text.PlainText
            wrapMode: Text.Wrap
            text: "Security code · " + lumina.shortFingerprint
            color: root.dim
            font.family: root.fontFamily
            font.pixelSize: Style.font.caption
          }

          PanelSeparator { visible: !lumina.asking && root.updateShown; foreground: root.foreground }

          ActionRow {
            visible: !lumina.asking && root.updateShown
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

  component ActionRow: CursorSurface {
    id: actionRow
    required property string rowKey
    property string glyph: ""
    property string title: ""
    property string subtitle: ""
    property string trailing: ""
    property string trailingReserve: ""
    property bool trailingButton: false
    property bool isSwitch: false
    property bool switchedOn: false

    width: parent ? parent.width : 0
    hasCursor: root.hasCursor(rowKey)
    onHasCursorChanged: if (hasCursor) Qt.callLater(function() { if (actionRow.hasCursor) root.reveal(actionRow) })
    Accessible.role: isSwitch ? Accessible.CheckBox : Accessible.Button
    Accessible.checkable: isSwitch
    Accessible.checked: switchedOn
    Accessible.name: title + (trailing ? ", " + trailing : "")
    Accessible.description: subtitle
    Accessible.onPressAction: if (enabled) root.activate(rowKey)
    foreground: root.foreground
    implicitHeight: inner.implicitHeight + Style.spacing.rowPaddingX
    opacity: enabled ? 1 : 0.6

    RowLayout {
      id: inner
      anchors.left: parent.left
      anchors.right: parent.right
      anchors.verticalCenter: parent.verticalCenter
      anchors.leftMargin: Style.space(10)
      anchors.rightMargin: Style.space(10)
      spacing: Style.space(10)

      Text {
        visible: panel.loadedContent !== null && panel.loadedContent.symbolFont !== ""
        text: actionRow.glyph
        color: actionRow.hasCursor ? root.foreground : root.dim
        font.family: panel.loadedContent ? panel.loadedContent.symbolFont : ""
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

      ToggleSwitch {
        visible: actionRow.isSwitch
        checked: actionRow.switchedOn
        interactive: false
        foreground: root.foreground
        Layout.alignment: Qt.AlignVCenter
        Accessible.ignored: true
      }

      // The row owns activation so its entire width remains clickable.
      Ui.Button {
        id: trailingAction
        visible: actionRow.trailingButton
        Layout.alignment: Qt.AlignVCenter
        Layout.minimumWidth: reserve.advanceWidth + horizontalPadding * 2
        text: actionRow.trailing
        fontFamily: root.fontFamily
        fontSize: Style.font.bodySmall
        foreground: root.foreground
        hasCursor: actionRow.hasCursor
        bordered: false
        Accessible.ignored: true

        TextMetrics {
          id: reserve
          font.family: trailingAction.fontFamily
          font.pixelSize: trailingAction.fontSize
          text: actionRow.trailingReserve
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
