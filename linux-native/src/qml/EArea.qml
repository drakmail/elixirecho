import QtQuick
import QtQuick.Controls.Basic as Basic

Basic.TextArea {
    id: control
    implicitHeight: Math.max(126, contentHeight + 28 + emoji.height)
    padding: 14
    bottomPadding: 14 + emoji.height
    leftPadding: 16
    rightPadding: 16
    font.family: "Figtree Light"
    font.pixelSize: Math.round(17 * look.scale)
    color: look.colors.text
    placeholderTextColor: look.colors.textMuted
    selectionColor: look.colors.primary
    selectedTextColor: look.colors.onPrimary
    wrapMode: TextEdit.Wrap
    textFormat: TextEdit.PlainText
    selectByMouse: true
    Accessible.name: placeholderText
    background: FieldGround { focused: control.activeFocus }
    Keys.forwardTo: [emoji]
    Keys.onShortcutOverride: event => {
        if (event.key === Qt.Key_Escape && emoji.visible) event.accepted = true
    }
    EmojiSuggestions {
        id: emoji
        editor: control
        anchors.bottom: parent.bottom
        anchors.bottomMargin: 7
        anchors.horizontalCenter: parent.horizontalCenter
        width: Math.min(implicitWidth, parent.width - 14)
    }
}
