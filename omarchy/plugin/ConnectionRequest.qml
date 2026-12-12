import QtQuick
import QtQuick.Layouts
import qs.Commons
import qs.Ui as Ui

Column {
  id: request
  required property var question
  required property int waiting
  required property string grant
  required property string cursorKey
  required property bool busy
  required property color foreground
  required property color accent
  required property string fontFamily
  signal choose(string key)
  signal reveal(Item item)

  readonly property color secondary: Qt.alpha(foreground, 0.75)
  spacing: Style.space(16)

  Column {
    width: parent.width
    spacing: Style.space(6)
    topPadding: Style.space(4)

    Text {
      width: parent.width
      text: request.question ? (String(request.question.name || "").replace(/\s+/g, " ").trim() || "A device") + " wants to connect" : ""
      textFormat: Text.PlainText
      horizontalAlignment: Text.AlignHCenter
      wrapMode: Text.Wrap
      maximumLineCount: 2
      elide: Text.ElideRight
      font.family: request.fontFamily
      font.pixelSize: Style.font.title
      font.bold: true
      color: request.foreground
    }

    Text {
      width: parent.width
      text: request.question ? "Unverified device · " + request.question.from
        + (request.waiting > 1 ? " · +" + (request.waiting - 1) + " waiting" : "") : ""
      textFormat: Text.PlainText
      horizontalAlignment: Text.AlignHCenter
      wrapMode: Text.Wrap
      font.family: request.fontFamily
      font.pixelSize: Style.font.bodySmall
      color: request.secondary
    }
  }

  Column {
    width: parent.width
    spacing: Style.space(6)
    bottomPadding: Style.space(4)

    RowLayout {
      width: parent.width
      spacing: Style.space(18)
      Ui.PanelSeparator { Layout.fillWidth: true; foreground: request.foreground }
      Text {
        text: request.question ? request.question.code : ""
        textFormat: Text.PlainText
        color: request.accent
        font.family: request.fontFamily
        font.pixelSize: Style.font.display
        font.letterSpacing: Style.space(2)
        font.bold: true
        fontSizeMode: Text.HorizontalFit
        minimumPixelSize: Style.font.heading
        Layout.maximumWidth: request.width
      }
      Ui.PanelSeparator { Layout.fillWidth: true; foreground: request.foreground }
    }

    Text {
      width: parent.width
      text: "Check that both devices show this code."
      horizontalAlignment: Text.AlignHCenter
      wrapMode: Text.WordWrap
      color: request.foreground
      font.family: request.fontFamily
      font.pixelSize: Style.font.bodySmall
    }
  }

  Column {
    width: parent.width
    spacing: Style.space(6)
    Permission {
      rowKey: "control"
      label: "Remote control"
      description: "Keyboard, mouse and clipboard"
      checked: request.grant !== "view"
    }
    Permission {
      rowKey: "files"
      label: "File transfer"
      description: request.grant === "view" ? "Requires remote control" : "Send and receive files"
      checked: request.grant === "control_with_files"
      enabled: !request.busy && request.grant !== "view"
    }
  }

  Column {
    width: parent.width
    spacing: Style.space(10)
    Text {
      width: parent.width
      text: "This device stays paired until you forget it."
      horizontalAlignment: Text.AlignHCenter
      wrapMode: Text.WordWrap
      color: request.secondary
      font.family: request.fontFamily
      font.pixelSize: Style.font.bodySmall
    }
    RowLayout {
      width: parent.width
      spacing: Style.space(10)
      Decision { rowKey: "decline"; text: "Decline"; bordered: true }
      Decision { rowKey: "pair"; text: request.grant === "view" ? "Allow viewing" : "Pair device"; selected: true }
    }
  }

  component Permission: Ui.Toggle {
    required property string rowKey
    width: parent.width
    foreground: request.foreground
    fontFamily: request.fontFamily
    titleSize: Style.font.body
    descriptionSize: Style.font.bodySmall
    enabled: !request.busy
    opacity: enabled ? 1 : 0.58
    hasCursor: request.cursorKey === rowKey
    onHasCursorChanged: if (hasCursor) request.reveal(this)
    onClicked: request.choose(rowKey)
    Accessible.role: Accessible.CheckBox
    Accessible.checked: checked
    Accessible.name: label
    Accessible.description: description
    Accessible.onPressAction: if (enabled) request.choose(rowKey)
  }

  component Decision: Ui.Button {
    required property string rowKey
    Layout.fillWidth: true
    Layout.preferredWidth: 1
    Layout.minimumWidth: 0
    Layout.minimumHeight: Style.spacing.controlHeight
    foreground: request.foreground
    fontFamily: request.fontFamily
    enabled: !request.busy
    hasCursor: request.cursorKey === rowKey
    onHasCursorChanged: if (hasCursor) request.reveal(this)
    onClicked: request.choose(rowKey)
    Accessible.role: Accessible.Button
    Accessible.name: text
    Accessible.onPressAction: if (enabled) request.choose(rowKey)
  }
}
