import QtQuick

Rectangle {
    property bool focused: false
    color: look.colors.surface3
    topLeftRadius: 16
    topRightRadius: 16
    bottomLeftRadius: 4
    bottomRightRadius: 4
    Rectangle {
        anchors.bottom: parent.bottom
        width: parent.width
        height: 2
        radius: 1
        color: parent.focused ? look.colors.primary : look.colors.textMuted
    }
}
