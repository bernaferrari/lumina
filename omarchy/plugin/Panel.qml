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

  readonly property color foreground: bar ? bar.foreground : Commons.Color.foreground
  readonly property color urgent: bar ? bar.urgent : Commons.Color.urgent
  readonly property color accent: Commons.Color.accent
  readonly property color dim: Qt.darker(foreground, 1.55)
  readonly property string fontFamily: bar ? bar.fontFamily : Style.font.family
  readonly property color barIconColor: lumina.active ? barForeground : Qt.darker(barForeground, 1.55)

  // One flat list of actionable rows; the panel's sections are views over it.
  readonly property var rows: {
    var list = []
    if (!lumina.installed) return list
    list.push({ key: "toggle" })
    if (lumina.active) {
      if (lumina.tailscaleAddress !== "") list.push({ key: "tailscale" })
      if (lumina.lanAddress !== "") list.push({ key: "lan" })
    }
    list.push({ key: "nearby" })
    if (lumina.active) list.push({ key: lumina.pairLink !== "" ? "copyLink" : "pair" })
    list.push({ key: "app" })
    return list
  }

  function rowIndex(key) {
    for (var i = 0; i < rows.length; i++) if (rows[i].key === key) return i
    return -1
  }

  function hasCursor(key) {
    return cursorActive && rows.length > 0 && rows[Math.max(0, Math.min(cursor, rows.length - 1))].key === key
  }

  function activate(key) {
    if (key === "toggle") lumina.toggleSharing()
    else if (key === "tailscale") lumina.copy(lumina.tailscaleAddress)
    else if (key === "lan") lumina.copy(lumina.lanAddress)
    else if (key === "nearby") lumina.setNearby(!lumina.nearbyEnabled)
    else if (key === "pair") lumina.pair()
    else if (key === "copyLink") lumina.copy(lumina.pairLink)
    else if (key === "app") { lumina.openApp(); close() }
  }

  function moveCursor(dy) {
    if (rows.length === 0) return
    cursorActive = true
    cursor = Math.max(0, Math.min(rows.length - 1, cursor + dy))
  }

  implicitWidth: button.implicitWidth
  implicitHeight: button.implicitHeight

  onOpenedChanged: {
    if (opened) {
      cursorActive = false
      cursor = 0
      lumina.refresh()
      Qt.callLater(function() { keyCatcher.forceActiveFocus() })
    } else {
      // The pairing link is a credential: it never outlives the panel.
      lumina.clearPairing()
    }
  }

  Service {
    id: lumina
    settings: root.settings
  }

  ShellIpc {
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
    function status(): string { return lumina.summary }
  }

  BarIconButton {
    id: button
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
    contentHeight: panel.fittedContentHeight(column.implicitHeight, Style.space(640))

    PanelKeyCatcher {
      id: keyCatcher
      anchors.fill: parent
      onMoveRequested: function(dx, dy) {
        if (!root.cursorActive) { root.cursorActive = true; return }
        root.moveCursor(dy)
      }
      onActivateRequested: if (root.cursorActive && root.rows.length > 0) root.activate(root.rows[root.cursor].key)
      onCloseRequested: root.close()
      onTabRequested: function(direction) { root.switchPanel(direction) }
      onTextKey: function(t) {
        if (t === "t" || t === "T") lumina.toggleSharing()
        else if (t === "p" || t === "P") lumina.pair()
        else if (t === "c" || t === "C") lumina.copy(lumina.tailscaleAddress || lumina.lanAddress)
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

          Item {
            id: header
            width: parent.width
            implicitHeight: hero.implicitHeight
            readonly property bool ringVisible: root.hasCursor("toggle")

            PanelHero {
              id: hero
              width: parent.width
              title: "Lumina"
              meta: lumina.summary
              detail: lumina.active && lumina.shortFingerprint !== "" ? "Security code " + lumina.shortFingerprint : ""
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
                ToggleSwitch {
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

          PanelSeparator { visible: lumina.installed; foreground: root.foreground }

          Column {
            visible: lumina.installed
            width: parent.width
            spacing: Style.space(6)

            PanelSectionHeader {
              text: "REACH THIS COMPUTER"
              foreground: root.foreground
              fontFamily: root.fontFamily
            }

            ActionRow {
              visible: lumina.active && lumina.tailscaleAddress !== ""
              rowKey: "tailscale"
              glyph: "󰖂"
              title: lumina.tailscaleAddress
              subtitle: "Tailscale · from anywhere"
              trailing: "Copy"
            }
            ActionRow {
              visible: lumina.active && lumina.lanAddress !== ""
              rowKey: "lan"
              glyph: "󰈀"
              title: lumina.lanAddress
              subtitle: "This network"
              trailing: "Copy"
            }
            ActionRow {
              rowKey: "nearby"
              glyph: "󰀂"
              title: "Visible nearby"
              subtitle: lumina.nearbyEnabled ? "Lumina on this network lists this computer" : "Hidden; connect by address or pairing"
              trailing: lumina.nearbyEnabled ? "On" : "Off"
            }
            Text {
              visible: !lumina.active
              width: parent.width
              topPadding: Style.space(4)
              text: "Turn sharing on to see this computer’s addresses."
              color: root.dim
              font.family: root.fontFamily
              font.pixelSize: Style.font.bodySmall
              wrapMode: Text.WordWrap
            }
          }

          PanelSeparator { visible: lumina.installed && lumina.active; foreground: root.foreground }

          Column {
            visible: lumina.installed && lumina.active
            width: parent.width
            spacing: Style.space(8)

            PanelSectionHeader {
              text: "PAIR A DEVICE"
              foreground: root.foreground
              fontFamily: root.fontFamily
            }

            ActionRow {
              visible: lumina.pairLink === ""
              rowKey: "pair"
              glyph: "󰐲"
              title: lumina.pairing ? "Making a pairing code…" : "Show pairing code"
              subtitle: "Scan it with Lumina on your phone"
              trailing: "P"
            }

            // The QR, drawn as native squares like Omarchy's Wi‑Fi share card.
            Rectangle {
              id: qrCard
              visible: lumina.pairRows.length > 0
              readonly property int modules: lumina.pairRows.length
              readonly property real cell: modules > 0 ? Math.floor(Math.min(parent.width, Style.space(300)) / modules) : 0
              width: cell * modules
              height: width
              anchors.horizontalCenter: parent.horizontalCenter
              color: "white"

              Column {
                Repeater {
                  model: lumina.pairRows
                  Row {
                    id: qrRow
                    required property string modelData
                    Repeater {
                      model: qrRow.modelData.length
                      Rectangle {
                        required property int index
                        width: qrCard.cell
                        height: qrCard.cell
                        color: qrRow.modelData.charAt(index) === "1" ? "black" : "white"
                      }
                    }
                  }
                }
              }
            }

            ActionRow {
              visible: lumina.pairLink !== ""
              rowKey: "copyLink"
              glyph: "󰆏"
              title: "Copy pairing link"
              subtitle: "Send it privately: anyone with it can ask to connect"
              trailing: "Copy"
            }
          }

          PanelSeparator { visible: lumina.installed; foreground: root.foreground }

          ActionRow {
            visible: lumina.installed
            rowKey: "app"
            glyph: "󰍹"
            title: "Open Lumina"
            subtitle: "Connect to your other computers"
            trailing: ""
          }
        }
      }
    }
  }

  component ActionRow: CursorSurface {
    id: actionRow
    property string rowKey: ""
    property string glyph: ""
    property string title: ""
    property string subtitle: ""
    property string trailing: ""

    width: parent ? parent.width : 0
    hasCursor: root.hasCursor(rowKey)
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
        visible: actionRow.trailing !== ""
        text: actionRow.trailing
        color: root.dim
        font.family: root.fontFamily
        font.pixelSize: Style.font.caption
        Layout.alignment: Qt.AlignVCenter
      }
    }

    MouseArea {
      anchors.fill: parent
      hoverEnabled: true
      cursorShape: Qt.PointingHandCursor
      onEntered: { root.cursorActive = true; root.cursor = Math.max(0, root.rowIndex(actionRow.rowKey)) }
      onClicked: root.activate(actionRow.rowKey)
    }
  }
}
