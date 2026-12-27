import QtQuick
import QtQuick.Controls

Flickable {
    id: setup
    objectName: "connectionSetup"
    clip: true
    boundsBehavior: Flickable.StopAtBounds
    contentWidth: width
    contentHeight: body.height + 32
    ScrollBar.vertical: ScrollBar {}
    Column {
        id: body
        width: Math.min(492, setup.width - 32)
        anchors.horizontalCenter: parent.horizontalCenter
        y: Math.max(16, (setup.height - height) / 2)
        spacing: 16
        Image {
            width: 60; height: 60
            visible: setup.height >= 540
            source: "qrc:/echolinux.svg"
            sourceSize: Qt.size(120,120)
            anchors.horizontalCenter: parent.horizontalCenter
        }
        EText {
            width: parent.width
            text: qsTr("How should Echo connect?")
            horizontalAlignment: Text.AlignHCenter
            font.weight: Font.Bold
            px: setup.width < 420 ? 22 : 28
        }
        ECard {
            width: parent.width
            inset: setup.width < 420 ? 12 : 20
            ConnectionOptions {
                id: options
                confirmFirst: true
                enabled: !backend.busy
            }
            EButton {
                objectName: "confirmConnection"
                width: parent.width
                enabled: !backend.busy
                kind: "primary"
                text: options.torOnly ? qsTr("Connect via Tor") : qsTr("Connect directly")
                onClicked: backend.confirmConnection(options.torOnly, options.askAtStartup)
            }
        }
    }
}
