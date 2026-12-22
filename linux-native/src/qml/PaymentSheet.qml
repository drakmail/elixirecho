import QtQuick
import QtQuick.Controls

Column {
    id: sheet
    property var app: ApplicationWindow.window
    required property var message
    readonly property var p: message.pay || {}
    readonly property bool showing: !!message.uid
    readonly property bool open: showing && !p.st && !!backend.chat.writable
    readonly property bool paid: !!p.paid?.[backend.chat.me]
    readonly property bool owner: !!message.mine && message.uid?.startsWith(backend.chat.leaf+":")
    spacing: 12
    function change(kind,value) {
        backend.run("control",{uid:message.uid,kind:kind,value:value})
    }
    EText {
        visible: !sheet.showing
        width: parent.width
        text: qsTr("Everyone in this chat will see your name, IBAN and the amount requested.")
        muted: true
    }
    EField {
        id: amount
        objectName: "paymentAmount"
        visible: !sheet.showing
        width: parent.width
        placeholderText: qsTr("Amount in EUR")
        inputMethodHints: Qt.ImhFormattedNumbersOnly
        maximumLength: 12
    }
    EField {
        id: name
        objectName: "paymentName"
        visible: !sheet.showing
        width: parent.width
        maximumLength: 70
        placeholderText: qsTr("Account holder")
    }
    EField {
        id: iban
        objectName: "paymentIban"
        visible: !sheet.showing
        width: parent.width
        maximumLength: 80
        placeholderText: "IBAN"
    }
    EField {
        id: reason
        visible: !sheet.showing
        width: parent.width
        maximumLength: 140
        placeholderText: qsTr("Reason (optional)")
    }
    EButton {
        objectName: "sendPayment"
        visible: !sheet.showing
        width: parent.width
        enabled: !!name.text.trim() && !!amount.text.trim() && !!iban.text.trim() && !backend.busy
        text: qsTr("Send request")
        kind: "primary"; glyph: "banknote"
        onClicked: backend.run("pay",{amount:amount.text,name:name.text,iban:iban.text,why:reason.text})
    }
    Column {
        visible: sheet.showing
        width: parent.width
        spacing: 6
        EText { width: parent.width; px: 26; strong: true; text: backend.amount(sheet.p.amt || 0) }
        EText { width: parent.width; strong: true; text: sheet.p.name || "" }
        EText { width: parent.width; visible: !!text; text: sheet.p.why || "" }
        EText { width: parent.width; text: sheet.p.iban || ""; font.family: "monospace"; px: 15 }
        EText {
            visible: !!sheet.p.changed
            width: parent.width
            text: qsTr("The previous IBAN ended in %1. Check the new details with the sender.").arg(sheet.p.changed || "")
            color: look.colors.danger
            strong: true
        }
        EText {
            width: parent.width
            text: sheet.p.st === "done" ? qsTr("Settled") : sheet.p.st === "cancel" ? qsTr("Cancelled") : qsTr("Echo does not transfer money or verify payments.")
            muted: true; px: 15
        }
    }
    Image {
        objectName: "paymentQr"
        anchors.horizontalCenter: parent.horizontalCenter
        visible: !!source.toString()
        source: sheet.showing && !sheet.p.st ? backend.paymentQr(sheet.p) : ""
        width: Math.min(242,parent.width)
        height: width
        cache: false
        smooth: false
        Accessible.name: qsTr("SEPA payment QR code")
    }
    EButton {
        visible: sheet.showing
        width: parent.width
        text: qsTr("Copy IBAN"); glyph: "copy"
        onClicked: { backend.copy(sheet.p.iban); sheet.app.toast(qsTr("Copied")) }
    }
    EText {
        visible: sheet.showing && !!text
        width: parent.width
        text: (backend.chat.people || []).filter(person => sheet.p.paid?.[person.person]).map(person =>
              qsTr("%1 marked this as paid").arg(person.name)).join("\n")
        muted: true; px: 15
    }
    EButton {
        visible: sheet.open && !sheet.message.mine
        width: parent.width
        text: sheet.paid ? qsTr("Undo paid status") : qsTr("Mark as paid")
        kind: "primary"
        onClicked: sheet.change("paid",!sheet.paid)
    }
    EButton {
        visible: sheet.open && sheet.owner
        width: parent.width
        text: qsTr("Mark as settled"); kind: "primary"
        onClicked: sheet.change("pay-close","done")
    }
    EButton {
        visible: sheet.open && sheet.owner
        width: parent.width
        text: qsTr("Cancel request"); kind: "quiet"
        onClicked: sheet.change("pay-close","cancel")
    }
}
