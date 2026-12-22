import QtQuick

ScreenPage {
    id: settings
    objectName: "settings"
    full: true
    title: qsTr("Profile and settings")
    readonly property var prefs: backend.profile.preferences || {}
    function set(key,value) { backend.run("pref",{key:key,value:value}) }
    ECard {
        width: parent.width
        spacing: 4
        EText { width: parent.width; text: qsTr("Connection"); strong: true; px: 20 }
        ConnectionOptions {}
        Row {
            width: parent.width
            spacing: 4
            EOption {
                objectName: "connectionStatus"
                width: parent.width - (reconnect.visible ? reconnect.width+4 : 0)
                glyph: backend.torOnly ? "shield" : backend.online ? "globe" : "wifi-off"
                text: backend.torOnly ? settings.app.torStatus : qsTr("%n relays connected","",backend.online)
                hint: backend.torOnly ? qsTr("Tor connection log") : qsTr("Reconnect")
                onClicked: backend.torOnly ? settings.app.show("torLog") : backend.reconnect()
            }
            EIconButton {
                id: reconnect
                objectName: "reconnect"
                anchors.verticalCenter: parent.verticalCenter
                visible: backend.torOnly && backend.torProgress !== -2
                glyph: "rotate-ccw"
                label: qsTr("Reconnect")
                onClicked: backend.reconnect()
            }
        }
    }
    ECard {
        width: parent.width
        Row {
            width: parent.width
            spacing: 14
            Avatar { name: profileName.text; emoji: picker.current; photo: picker.photo; size: 64 }
            Column {
                width: parent.width-80
                anchors.verticalCenter: parent.verticalCenter
                EText { width: parent.width; text: qsTr("Profile"); strong: true; px: 20 }
                EText { width: parent.width; text: qsTr("What your contacts see of you"); muted: true; px: 15 }
            }
        }
        EField {
            id: profileName
            width: parent.width
            text: backend.profile.name || ""
            maximumLength: 40
            placeholderText: qsTr("Your first name")
        }
        AvatarPicker { id: picker; allowInitial: true; allowPhoto: true; current: backend.profile.avatar || ""; photo: backend.profile.photo || "" }
        EButton {
            width: parent.width
            kind: "primary"
            text: qsTr("Save")
            enabled: !backend.busy && profileName.text.trim() !== "" && (profileName.text.trim() !== backend.profile.name ||
                      picker.current !== backend.profile.avatar || picker.photo !== (backend.profile.photo || ""))
            onClicked: backend.run("profile",{name:profileName.text,avatar:picker.current,photo:picker.photo})
        }
    }
    ECard {
        width: parent.width
        spacing: 2
        EOption { objectName: "appearanceButton"; glyph: "palette"; text: qsTr("Appearance"); more: true; onClicked: settings.app.go("appearance") }
        EOption { glyph: "laptop"; text: qsTr("Linked devices"); more: true; onClicked: settings.app.go("devices") }
        EOption {
            glyph: "key-round"; text: qsTr("Passphrase"); more: true
            hint: backend.profile.protected ? qsTr("Change or remove the passphrase") : qsTr("Require a passphrase when opening Echo")
            onClicked: settings.app.show("password")
        }
        EOption {
            visible: !!backend.profile.protected
            glyph: "lock"; text: qsTr("Lock Echo"); hint: "Ctrl+L"; onClicked: backend.lock()
        }
    }
    ECard {
        width: parent.width
        spacing: 4
        EText { width: parent.width; text: qsTr("Privacy"); strong: true; px: 20 }
        EOption {
            text: qsTr("Read receipts")
            hint: qsTr("Let others know when you read their messages")
            toggle: true; on: settings.prefs.receipts !== false
            onClicked: settings.set("receipts",!on)
        }
        EOption {
            text: qsTr("Notifications")
            hint: qsTr("Show notifications while Echo is running")
            toggle: true; on: settings.prefs.notifications !== false
            onClicked: settings.set("notifications",!on)
        }
        EOption {
            visible: settings.prefs.notifications !== false
            text: qsTr("Show message previews")
            toggle: true; on: !!settings.prefs.preview
            onClicked: settings.set("preview",!on)
        }
        EOption {
            text: qsTr("Post-quantum signatures in new chats")
            hint: on ? "ML-DSA-65" : "Ed25519"
            toggle: true; on: settings.prefs.pq !== false
            onClicked: settings.set("pq",!on)
        }
        EOption {
            text: qsTr("Post-quantum signatures in new groups")
            hint: on ? "ML-DSA-65" : "Ed25519"
            toggle: true; on: settings.prefs.pqGroup !== false
            onClicked: settings.set("pqGroup",!on)
        }
    }
    ECard {
        width: parent.width
        spacing: 0
        EOption { glyph: "info"; text: qsTr("Keyboard shortcuts"); hint: "F1"; onClicked: settings.app.show("help") }
        EText { x: 8; text: "Echo · " + Qt.application.version + "  ·  GPL-3.0"; muted: true; px: 14 }
    }
}
