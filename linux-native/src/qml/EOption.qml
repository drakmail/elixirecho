import QtQuick
import QtQuick.Controls

AbstractButton {
    id: option
    property string glyph: ""
    property string hint: ""
    property string iconText: ""
    property string photo: ""
    property bool danger: false
    property bool more: false
    property bool compact: false
    property bool toggle: false
    property bool on: false
    property int iconSize: compact ? 40 : 52
    implicitHeight: Math.max(compact ? 56 : 72, labels.implicitHeight + 16)
    width: parent.width
    hoverEnabled: true
    opacity: enabled ? 1 : 0.5
    checkable: false
    Accessible.name: text
    Accessible.description: hint
    background: Rectangle {
        radius: 16
        color: option.down || option.hovered || option.visualFocus ? look.colors.surface2 : "transparent"
    }
    contentItem: Item {
        Rectangle {
            id: iconBox
            visible: option.glyph !== "" || option.iconText !== ""
            anchors.left: parent.left; anchors.leftMargin: 8
            anchors.verticalCenter: parent.verticalCenter
            width: visible ? option.iconSize : 0
            height: width
            radius: width/2
            color: option.danger ? look.colors.surface2 : look.colors.primarySoft
            EIcon {
                anchors.centerIn: parent
                glyph: option.glyph
                size: option.compact ? 20 : 24
                tint: option.danger ? look.colors.danger : look.colors.onPrimarySoft
            }
            EText { anchors.centerIn: parent; text: option.iconText; px: 23; visible: !option.photo }
            Avatar { anchors.centerIn: parent; visible: !!option.photo; photo: option.photo; size: option.iconSize }
        }
        Column {
            id: labels
            anchors.verticalCenter: parent.verticalCenter
            anchors.left: parent.left
            anchors.leftMargin: iconBox.visible ? iconBox.width + 20 : 8
            anchors.right: parent.right
            anchors.rightMargin: option.more || option.toggle ? 60 : 8
            EText {
                width: parent.width
                text: option.text
                strong: true
                color: option.danger ? look.colors.danger : look.colors.text
            }
            EText { width: parent.width; visible: text !== ""; text: option.hint; muted: true; px: 15 }
        }
        EIcon {
            visible: option.more
            glyph: "chevron-right"
            anchors.right: parent.right
            anchors.verticalCenter: parent.verticalCenter
            tint: look.colors.textMuted
        }
        Rectangle {
            visible: option.toggle
            width: 44; height: 26; radius: 13
            anchors.verticalCenter: parent.verticalCenter
            anchors.right: parent.right
            anchors.rightMargin: 8
            color: option.on ? look.colors.primary : look.colors.surface3
            border.color: option.on ? look.colors.primary : look.colors.textMuted
            Rectangle {
                width: 20; height: 20; radius: 10
                y: 3
                x: option.on !== translator.rtl ? 21 : 3
                color: option.on ? look.colors.onPrimary : look.colors.textMuted
                Behavior on x { NumberAnimation { duration: 100 } }
            }
        }
    }
}
