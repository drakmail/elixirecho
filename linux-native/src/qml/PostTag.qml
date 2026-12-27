import QtQuick
import QtQuick.Controls

AbstractButton {
    id: tag
    required property var category
    property bool chosen: true
    property bool iconOnly: false
    readonly property color accent: category[3]
    implicitWidth: label.implicitWidth+24
    implicitHeight: Math.max(36,label.implicitHeight+10)
    text: category[1] + (iconOnly ? "" : " " + category[2])
    Accessible.name: category[2]
    Accessible.checked: chosen
    hoverEnabled: true
    background: Rectangle {
        radius: height/2
        color: tag.chosen ? Qt.tint(look.colors.surface,Qt.alpha(tag.accent,0.16)) : look.colors.bg
        border.width: tag.visualFocus || tag.hovered ? 2 : 1
        border.color: tag.chosen || tag.visualFocus ? Qt.alpha(tag.accent,0.48) : look.colors.line
    }
    contentItem: EText {
        id: label
        text: tag.text
        strong: tag.chosen
        single: true
        px: 14
        color: tag.chosen ? Qt.tint(look.colors.text,Qt.alpha(tag.accent,0.48)) : look.colors.textMuted
        horizontalAlignment: Text.AlignHCenter
    }
}
