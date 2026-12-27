import QtQuick

ScreenPage {
    id: screen
    objectName: "devices"
    full: true
    readonly property var devices: backend.profile.devices || []
    readonly property bool pairing: app?.page === "link"
    readonly property var device: {
        const id = app?.contextData?.device
        for (const d of devices)
            if (id ? d.id === id : !d.confirmed) return d
        return {}
    }
    readonly property bool active: !!device.id
    property bool shareHistory: true
    title: pairing ? qsTr("Get my chats here") : qsTr("Linked devices")

    function status(device, ready) {
        if (!device.confirmed) return qsTr("Finish linking")
        if (device.paused)
            return backend.torOnly ? qsTr("Connect directly to resume syncing.") : qsTr("Connect via Tor to resume syncing.")
        return device.waiting ? qsTr("Syncing chats…") : ready
    }

    ECard {
        visible: !screen.pairing
        width: parent.width
        EText { width: parent.width; text: qsTr("Your devices"); px: 20; strong: true }
        EText {
            visible: !screen.devices.length
            width: parent.width; muted: true
            text: qsTr("No other devices are linked.")
        }
        Repeater {
            model: screen.devices
            delegate: EOption {
                required property var modelData
                glyph: "laptop"
                text: modelData.label || qsTr("Waiting for the other device…")
                hint: screen.status(modelData, qsTr("Linked"))
                more: true
                onClicked: screen.app.go("link",{device:modelData.id})
            }
        }
        EButton {
            width: parent.width; kind: "primary"; glyph: "qr-code"
            text: qsTr("Link a device")
            onClicked: screen.app.show("scan",{device:true})
        }
        EButton {
            width: parent.width; glyph: "smartphone"
            text: qsTr("Get my chats from another device")
            onClicked: screen.app.go("link")
        }
    }

    ECard {
        visible: screen.pairing && !screen.active
        width: parent.width
        EText {
            width: parent.width
            text: qsTr("This device will receive your chats and their history from the device where you already use Echo. Keep it close at hand.")
        }
        EText { width: parent.width; strong: true; text: qsTr("Name of this device (seen by your contacts)") }
        EField {
            id: label
            objectName: "deviceLabel"
            width: parent.width
            maximumLength: 30
            text: "Omarchy"
            onAccepted: if (showCode.enabled) showCode.clicked()
        }
        EButton {
            id: showCode
            objectName: "showDeviceCode"
            width: parent.width; kind: "primary"
            text: qsTr("Show the code to scan")
            enabled: !backend.busy && !!label.text.trim()
            onClicked: backend.run("link",{name:label.text})
        }
    }
    ECard {
        visible: screen.pairing && !!screen.device.offer
        width: parent.width
        EText {
            width: parent.width
            text: qsTr("Open Echo on your other device. Tap the QR code button above your chats and scan this code.")
        }
        Image {
            objectName: "linkQR"
            width: Math.min(parent.width,260); height: width
            anchors.horizontalCenter: parent.horizontalCenter
            source: visible && screen.device.offer ? look.qr(screen.device.offer) : ""
            smooth: false
            cache: false
        }
        EText {
            width: parent.width; muted: true; px: 15
            text: qsTr("The code expires in ten minutes. Keep this link private.")
        }
        EButton {
            width: parent.width; glyph: "copy"; text: qsTr("Copy the link")
            onClicked: { backend.copy(screen.device.offer); screen.app.toast(qsTr("Link copied")) }
        }
        EButton {
            width: parent.width; kind: "quiet"; text: qsTr("Cancel")
            onClicked: backend.run("unlink",{device:screen.device.id})
        }
    }
    ECard {
        visible: screen.pairing && !!screen.device.code
        width: parent.width
        EText { text: screen.device.label || ""; width: parent.width; strong: true; px: 21 }
        EText { width: parent.width; text: qsTr("Is the code exactly the same on the other device?") }
        EText {
            width: parent.width; px: 32; strong: true
            color: look.colors.primary
            horizontalAlignment: Text.AlignHCenter
            text: screen.device.code || ""
        }
        EText {
            width: parent.width
            text: qsTr("Only link a device you own. It will be able to read your chats and send messages on your behalf.")
        }
        EOption {
            visible: !!screen.app?.started
            toggle: true; on: screen.shareHistory; compact: true
            text: qsTr("Include previous messages")
            onClicked: screen.shareHistory = !screen.shareHistory
        }
        EButton {
            width: parent.width; text: qsTr("Yes, the same"); kind: "primary"
            enabled: !backend.busy
            onClicked: backend.run("confirmDevice",{device:screen.device.id,value:screen.shareHistory})
        }
        EButton {
            width: parent.width; text: qsTr("No, different")
            onClicked: backend.run("unlink",{device:screen.device.id})
        }
    }
    ECard {
        visible: screen.pairing && !!screen.device.confirmed
        width: parent.width
        EText { width: parent.width; strong: true; px: 21; text: qsTr("“%1” is linked").arg(screen.device.label || "") }
        EText { width: parent.width; text: screen.status(screen.device, qsTr("Codes verified.")) }
        EText {
            width: parent.width; muted: true; px: 15
            text: qsTr("Each chat syncs in its original connection mode. For some chats the administrator needs to open Echo first.")
        }
        EButton {
            width: parent.width; kind: "primary"; text: qsTr("See my chats")
            onClicked: screen.app.tab("home")
        }
        EButton {
            width: parent.width; text: qsTr("Send my address book")
            onClicked: screen.app.show("book",screen.device)
        }
        EButton {
            width: parent.width; kind: "quiet"; ink: look.colors.danger; text: qsTr("Unlink this device")
            onClicked: screen.app.show("unlink",screen.device)
        }
    }
}
