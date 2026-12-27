import QtQuick
import QtQuick.Controls

Item {
    id: workspace
    property var app: ApplicationWindow.window
    readonly property string route: app?.page || "home"
    readonly property bool indexPage: ["home","contacts","archived"].indexOf(route) !== -1
    readonly property bool split: !!app?.wide && (indexPage || ["write","compose","chat","info","verify"].indexOf(route) !== -1)
    readonly property bool listVisible: split || indexPage
    ChatList {
        id: sidebar
        anchors.left: parent.left
        anchors.top: parent.top
        anchors.bottom: parent.bottom
        width: workspace.split ? 360 : workspace.width
        visible: workspace.listVisible
        enabled: visible
        clip: true
        contacts: workspace.route === "contacts"
        archived: workspace.route === "archived"
    }
    Rectangle {
        anchors.left: sidebar.right
        width: 1
        height: parent.height
        color: look.colors.line
        visible: workspace.split
    }
    Item {
        id: right
        anchors.right: parent.right
        width: parent.width - (workspace.split ? 361 : 0)
        height: parent.height
        clip: true
        visible: workspace.split || !workspace.indexPage
        Column {
            visible: workspace.indexPage && workspace.split
            anchors.centerIn: parent
            spacing: 12
            Image {
                anchors.horizontalCenter: parent.horizontalCenter
                width: 56; height: 56
                source: "qrc:/echolinux.svg"
                sourceSize: Qt.size(112,112)
            }
            EText { text: qsTr("Pick a chat, or write to someone."); muted: true }
        }
        Loader {
            anchors.fill: parent
            source: {
                switch (workspace.route) {
                case "write": return "Write.qml"
                case "compose": return "Compose.qml"
                case "group": return "NewGroup.qml"
                case "chat": return "Conversation.qml"
                case "info":
                case "verify": return "Details.qml"
                case "settings": return "Settings.qml"
                case "appearance": return "Appearance.qml"
                case "posts": return "Posts.qml"
                case "link":
                case "devices": return "Devices.qml"
                default: return ""
                }
            }
        }
    }
}
