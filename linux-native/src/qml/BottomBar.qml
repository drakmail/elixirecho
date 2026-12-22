import QtQuick

Rectangle {
    property real minimumHeight: 0
    implicitHeight: Math.max(66, Math.round(60*look.scale), minimumHeight)
    Rectangle { width: parent.width; height: 1; color: look.colors.line }
}
