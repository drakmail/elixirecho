import QtQuick

Item {
    Column {
        anchors.centerIn: parent
        width: Math.min(430,parent.width-40)
        spacing: 18
        Image {
            width: 64; height: 64
            source: "qrc:/echolinux.svg"
            sourceSize: Qt.size(128,128)
            anchors.horizontalCenter: parent.horizontalCenter
        }
        EText { text: qsTr("Unlock Echo"); font.weight: Font.Bold; px: 28; anchors.horizontalCenter: parent.horizontalCenter }
        ECard {
            width: parent.width
            EField {
                id: phrase
                width: parent.width
                objectName: "passphrase"
                placeholderText: qsTr("Passphrase")
                echoMode: TextInput.Password
                onAccepted: if (unlock.enabled) unlock.clicked()
                Component.onCompleted: forceActiveFocus()
            }
            EButton {
                id: unlock
                enabled: phrase.text !== "" && !backend.busy
                width: parent.width
                kind: "primary"
                text: qsTr("Unlock")
                onClicked: { backend.unlock(phrase.text); phrase.clear() }
            }
        }
    }
}
