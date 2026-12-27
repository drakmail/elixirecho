import QtQuick
import QtQuick.Controls

AbstractButton {
    id: control
    property string kind: "soft"
    property string glyph: ""
    property bool big: false
    property var colors: look.colors
    property color fill: kind === "primary" ? colors.primary : kind === "danger" ? colors.danger
                       : kind === "quiet" ? "transparent" : colors.primarySoft
    property color ink: kind === "primary" ? colors.onPrimary : kind === "danger" ? colors.bg
                      : kind === "quiet" ? colors.primary : colors.onPrimarySoft
    property int rounding: height/2
    property int px: 17
    property int buttonHeight: big ? 52 : 48
    implicitWidth: Math.max(48, body.implicitWidth + 40)
    implicitHeight: Math.max(buttonHeight, title.implicitHeight + 14)
    focusPolicy: Qt.StrongFocus
    hoverEnabled: true
    opacity: enabled ? 1 : 0.48
    background: Rectangle {
        radius: control.rounding
        color: control.fill
        border.width: control.visualFocus ? 2 : 0
        border.color: control.kind === "primary" ? control.ink : control.colors.primary
        Rectangle {
            anchors.fill: parent
            radius: parent.radius
            color: control.ink
            opacity: control.down ? 0.17 : control.hovered ? 0.08 : 0
            Behavior on opacity { NumberAnimation { duration: 120 } }
        }
    }
    contentItem: Item {
        Row {
            id: body
            anchors.centerIn: parent
            spacing: 8
            EIcon { visible: glyph.length > 0; glyph: control.glyph; tint: control.ink; anchors.verticalCenter: parent.verticalCenter }
            EText {
                id: title
                text: control.text
                color: control.ink
                px: control.px
                strong: true
                width: Math.min(implicitWidth, Math.max(12, control.width - (control.glyph.length > 0 ? 56 : 24)))
                horizontalAlignment: Text.AlignHCenter
                anchors.verticalCenter: parent.verticalCenter
            }
        }
    }
}
