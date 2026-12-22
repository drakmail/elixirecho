import QtQuick
import QtQuick.Controls

Item {
    id: screen
    property var app: ApplicationWindow.window
    property string title
    property bool wall: false
    property bool full: false
    property int spacing: 16
    property int limit: full || !app?.wide ? 592 : 760
    property alias bar: header
    property alias scroll: scroll
    default property alias contents: column.data
    TopBar {
        id: header
        title: screen.title
        width: Math.min(screen.width - 32, screen.limit)
        anchors.horizontalCenter: parent.horizontalCenter
        y: screen.wall ? 0 : 4
    }
    Wallpaper {
        visible: screen.wall
        wall: visible ? look.wall : "none"
        anchors.fill: scroll
    }
    Flickable {
        id: scroll
        anchors.top: header.bottom
        anchors.bottom: parent.bottom
        anchors.left: parent.left
        anchors.right: parent.right
        boundsBehavior: Flickable.StopAtBounds
        clip: true
        contentWidth: width
        contentHeight: column.height + 36
        ScrollBar.vertical: ScrollBar {}
        Column {
            id: column
            width: header.width
            anchors.horizontalCenter: parent.horizontalCenter
            spacing: screen.spacing
        }
    }
}
