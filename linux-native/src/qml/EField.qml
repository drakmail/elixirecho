import QtQuick
import QtQuick.Controls.Basic as Basic

Basic.TextField {
    id: control
    implicitHeight: Math.max(52, contentHeight + 22)
    leftPadding: 16
    rightPadding: 16
    font.family: "Figtree Light"
    font.pixelSize: Math.round(17 * look.scale)
    color: look.colors.text
    placeholderTextColor: look.colors.textMuted
    selectionColor: look.colors.primary
    selectedTextColor: look.colors.onPrimary
    selectByMouse: true
    maximumLength: 4096
    Accessible.name: placeholderText
    background: FieldGround { focused: control.activeFocus }
}
