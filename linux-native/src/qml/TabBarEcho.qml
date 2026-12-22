import QtQuick
import QtQuick.Controls

BottomBar {
    id: strip
    property var app: ApplicationWindow.window
    property string current: "home"
    color: look.colors.bg
    Row {
        anchors.fill: parent
        Repeater {
            model: [["home","message-square",qsTr("Chats")],["contacts","users",qsTr("Contacts")],
                    ["posts","file-text",qsTr("Posts")]]
            delegate: AbstractButton {
                id: button
                required property var modelData
                readonly property bool chosen: strip.current === modelData[0]
                width: strip.width/3
                height: strip.height
                hoverEnabled: true
                Accessible.name: modelData[2]
                Accessible.role: Accessible.PageTab
                Rectangle {
                    visible: button.modelData[0] === "posts" && backend.newPosts
                    width: 9; height: 9; radius: 5
                    x: parent.width/2 + 12; y: 6
                    color: look.colors.primary
                }
                background: Rectangle {
                    radius: 12
                    color: button.hovered || button.visualFocus ? look.colors.surface2 : "transparent"
                }
                contentItem: Column {
                    topPadding: 9
                    spacing: 4
                    EIcon {
                        size: 23
                        anchors.horizontalCenter: parent.horizontalCenter
                        glyph: button.modelData[1]
                        tint: button.chosen ? look.colors.primary : look.colors.textMuted
                    }
                    EText {
                        anchors.horizontalCenter: parent.horizontalCenter
                        text: button.modelData[2]
                        px: 13
                        strong: button.chosen
                        color: button.chosen ? look.colors.primary : look.colors.textMuted
                    }
                }
                onClicked: strip.app.tab(modelData[0])
            }
        }
    }
}
