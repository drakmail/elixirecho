import QtQuick

Column {
    id: picker
    property var cards: []
    signal selected(var contact)
    Connections {
        target: backend
        function onContactsSelected(entries) {
            if (!picker.visible || !picker.enabled) return
            if (entries.length === 1) {
                picker.cards = []
                picker.selected(entries[0])
            } else picker.cards = entries
        }
    }
    EButton {
        width: parent.width
        text: qsTr("Import a contact card")
        kind: "quiet"
        glyph: "user-plus"; buttonHeight: 36
        onClicked: backend.chooseContacts()
    }
    Repeater {
        model: picker.cards
        delegate: EOption {
            required property var modelData
            text: modelData.name || modelData.phone || modelData.email
            hint: modelData.name ? modelData.phone || modelData.email : ""
            compact: true
            onClicked: {
                picker.selected(modelData)
                picker.cards = []
            }
        }
    }
}
