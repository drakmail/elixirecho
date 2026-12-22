import QtQuick

ScreenPage {
    id: screen
    title: qsTr("New message")
    wall: true
    function create(how) {
        if (backend.busy) return
        screen.app.pendingShare = how
        backend.run("invite", {name: name.text.trim(), phone: phone.text.trim(),
                    email: email.text.trim(), text: message.text.trim()})
    }
    ECard {
        width: parent.width
        EText { text: qsTr("To whom?"); strong: true; width: parent.width }
        EField {
            id: name
            objectName: "recipientName"
            width: parent.width
            placeholderText: qsTr("First name or nickname")
            text: screen.app?.contextData.name || ""
            maximumLength: 40
            onAccepted: phone.forceActiveFocus()
        }
        EText { text: qsTr("Phone (for the text message)"); strong: true; width: parent.width }
        EField {
            id: phone
            objectName: "phone"
            width: parent.width
            placeholderText: "+1 555 …"
            text: screen.app?.contextData.phone || ""
            maximumLength: 40
            inputMethodHints: Qt.ImhDialableCharactersOnly
            onAccepted: email.forceActiveFocus()
        }
        EText { text: qsTr("And/or email"); strong: true; width: parent.width }
        EField {
            id: email
            width: parent.width
            placeholderText: "name@example.org"
            text: screen.app?.contextData.email || ""
            maximumLength: 250
            inputMethodHints: Qt.ImhEmailCharactersOnly
            onAccepted: message.forceActiveFocus()
        }
        ContactPicker {
            width: parent.width
            onSelected: contact => {
                name.text = contact.name
                phone.text = contact.phone
                email.text = contact.email
                message.forceActiveFocus()
            }
        }
        EText { text: qsTr("Message"); strong: true; width: parent.width }
        EArea {
            id: message
            objectName: "firstMessage"
            width: parent.width
            placeholderText: qsTr("Your message")
            Keys.onReturnPressed: event => {
                if (event.modifiers & Qt.ControlModifier) screen.create("show")
                else event.accepted = false
            }
        }
        EText {
            width: parent.width
            strong: true
            text: qsTr("Send the first message yourself. Echo opens the app you choose with the link ready. Press Send there, then come back to Echo.")
        }
        Column {
            width: parent.width
            spacing: 8
            EButton {
                width: parent.width
                kind: "primary"
                big: true
                enabled: !backend.busy
                text: qsTr("Start on WhatsApp")
                onClicked: screen.create("whatsapp")
            }
            EButton {
                visible: phone.text.replace(/\D/g,"").length >= 6
                width: parent.width
                enabled: !backend.busy
                text: qsTr("Start by text message")
                onClicked: screen.create("sms")
            }
            EButton {
                width: parent.width
                text: qsTr("Start by email")
                enabled: !backend.busy
                onClicked: screen.create("email")
            }
            EButton {
                objectName: "copyInvitation"
                width: parent.width
                text: qsTr("Copy the link")
                enabled: !backend.busy
                onClicked: screen.create("copy")
            }
            EButton {
                objectName: "makeInvitation"
                width: parent.width
                text: qsTr("Show QR code")
                glyph: "qr-code"
                kind: "quiet"
                enabled: !backend.busy
                onClicked: screen.create("show")
            }
        }
        EText {
            width: parent.width
            px: 15; muted: true
            text: qsTr("Anyone with the link can read the first message. Send it privately to the intended recipient.")
        }
    }
}
