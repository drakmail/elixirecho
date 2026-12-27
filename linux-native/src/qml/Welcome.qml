import QtQuick
import QtQuick.Controls

Flickable {
    id: welcome
    objectName: "welcome"
    property var app: ApplicationWindow.window
    clip: true
    boundsBehavior: Flickable.StopAtBounds
    contentWidth: width
    contentHeight: body.height + 76
    ScrollBar.vertical: ScrollBar {}
    function submit() {
        if (name.text.trim().length === 0) {
            app.toast(qsTr("Enter a name."))
            name.forceActiveFocus()
        } else if (!backend.busy) {
            backend.run("profile", {name: name.text, avatar: picker.current})
        }
    }
    Column {
        id: body
        y: 36
        width: Math.min(592, welcome.width - 32)
        anchors.horizontalCenter: parent.horizontalCenter
        Image {
            width: 64; height: 64
            source: "qrc:/echolinux.svg"
            sourceSize: Qt.size(128,128)
        }
        Item { width: 1; height: 16 }
        EText {
            width: parent.width
            text: qsTr("Sealed messages, no account")
            font.weight: Font.Bold
            px: 32
            lineHeight: Math.round(38 * look.scale)
        }
        Item { width: 1; height: 8 }
        EText {
            width: parent.width
            muted: true
            text: qsTr("Write to anyone by text message or email. They can read your encrypted message in their browser and reply.")
        }
        Item { width: 1; height: 16 }
        Flow {
            width: parent.width
            spacing: 16
            Repeater {
                model: [[ "lock", qsTr("End-to-end encrypted") ], [ "user-x", qsTr("No account, no phone number") ],
                        [ "package-x", qsTr("Nothing to install") ]]
                delegate: Row {
                    required property var modelData
                    spacing: 4
                    EIcon { glyph: modelData[0]; tint: look.colors.textMuted; size: 16; anchors.verticalCenter: parent.verticalCenter }
                    EText { text: modelData[1]; px: 15; muted: true }
                }
            }
        }
        Item { width: 1; height: 17 }
        ECard {
            width: parent.width
            ConnectionOptions { showStartupOption: false }
            EText { width: parent.width; text: qsTr("What do your contacts call you?"); strong: true }
            EField {
                id: name
                objectName: "firstName"
                width: parent.width
                placeholderText: qsTr("Your first name")
                maximumLength: 40
                onAccepted: welcome.submit()
            }
            EText { width: parent.width; text: qsTr("An avatar? (optional)"); strong: true }
            AvatarPicker { id: picker }
            EButton {
                objectName: "start"
                width: parent.width
                text: qsTr("Let's go")
                kind: "primary"
                big: true
                enabled: !backend.busy
                onClicked: welcome.submit()
            }
            EText {
                width: parent.width
                px: 15
                muted: true
                text: qsTr("Your name stays on this device. Only the people you chat with see it.")
            }
        }
        Item { width: 1; height: 20 }
        EText { width: parent.width; text: qsTr("Already using Echo on another device?") }
        Item { width: 1; height: 12 }
        EButton {
            width: parent.width
            text: qsTr("Get my chats on this device")
            onClicked: welcome.app.go("link")
        }
    }
}
