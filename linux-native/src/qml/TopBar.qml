import QtQuick
import QtQuick.Controls

Item {
    id: bar
    required property string title
    property bool back: true
    property var app: ApplicationWindow.window
    default property alias contents: actions.data
    width: parent.width
    implicitHeight: Math.max(64, heading.implicitHeight + 16)
    EIconButton {
        id: nav
        visible: bar.back
        glyph: "arrow-left"
        label: qsTr("Back")
        anchors.left: parent.left; anchors.leftMargin: -8
        anchors.verticalCenter: parent.verticalCenter
        onClicked: bar.app.back()
    }
    EText {
        id: heading
        anchors.left: parent.left; anchors.leftMargin: bar.back ? 44 : 0
        anchors.verticalCenter: parent.verticalCenter
        anchors.right: actions.left
        text: bar.title
        single: true
        px: 26
        font.weight: Font.Bold
    }
    Row {
        id: actions
        anchors.right: parent.right
        anchors.verticalCenter: parent.verticalCenter
    }
}
