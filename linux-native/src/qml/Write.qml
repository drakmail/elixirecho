import QtQuick

ScreenPage {
    id: screen
    title: qsTr("New message")
    spacing: 0
    function matches(text) { return !search.text || text.toLowerCase().includes(search.text.toLowerCase()) }
    EField {
        id: search
        objectName: "recipientSearch"
        width: parent.width
        placeholderText: qsTr("Search")
        onAccepted: screen.app.go("compose",{name: text})
    }
    EOption {
        objectName: "newContact"
        text: qsTr("New contact")
        glyph: "user-plus"
        onClicked: screen.app.go("compose",{name: search.text})
    }
    EOption { text: qsTr("New group"); glyph: "users"; onClicked: screen.app.go("group") }
    EOption { text: qsTr("Scan a QR code"); glyph: "qr-code"; onClicked: screen.app.show("scan") }
    Repeater {
        model: backend.profile.contacts || []
        delegate: EOption {
            required property var modelData
            visible: screen.matches(modelData.name)
            text: modelData.name
            hint: modelData.phone || modelData.email || ""
            iconText: modelData.name.slice(0,1).toUpperCase()
            onClicked: screen.app.go("compose",modelData)
        }
    }
    Repeater {
        model: backend.chats.filter(c => !c.paused)
        delegate: EOption {
            required property var modelData
            visible: screen.matches(text)
            text: modelData.name || qsTr("Invitation")
            iconText: modelData.avatar || text.slice(0,1).toUpperCase()
            photo: modelData.photo || ""
            onClicked: screen.app.openChat(modelData.id)
        }
    }
}
