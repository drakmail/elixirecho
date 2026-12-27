import QtQuick

EText {
    objectName: "torCallWarning"
    width: parent.width
    visible: backend.torOnly
    text: qsTr("This call will bypass Tor. Participants may see your IP address.")
    strong: true
    px: 15
    color: look.colors.danger
}
