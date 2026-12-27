import QtQuick
import QtQuick.Controls

AbstractButton {
    id: control
    property string glyph: ""
    property color tint: look.colors.text
    property color fill: "transparent"
    property int size: 44
    property int iconSize: 24
    property string label
    implicitWidth: size
    implicitHeight: size
    Accessible.name: label
    hoverEnabled: true
    focusPolicy: Qt.StrongFocus
    opacity: enabled ? 1 : 0.45
    ToolTip.visible: hovered && label.length > 0
    ToolTip.text: label
    ToolTip.delay: 700
    background: Rectangle {
        radius: width/2
        color: control.fill
        border.width: control.visualFocus ? 2 : 0
        border.color: look.colors.primary
        Rectangle {
            anchors.fill: parent
            color: control.tint
            radius: parent.radius
            opacity: control.down ? 0.18 : control.hovered ? 0.08 : 0
            Behavior on opacity { NumberAnimation { duration: 100 } }
        }
    }
    contentItem: Item {
        EIcon { anchors.centerIn: parent; glyph: control.glyph; size: control.iconSize; tint: control.tint }
    }
}
