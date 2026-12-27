import QtQuick
import QtQuick.Controls

Column {
    id: sheet
    property var app: ApplicationWindow.window
    required property var message
    readonly property var loc: message.loc || {}
    readonly property bool showing: !!message.uid
    readonly property bool sharing: !!backend.location.sharing
    readonly property bool live: backend.location.message === message.uid
    readonly property bool detected: backend.location.point.lat !== undefined && !sharing
    property int seconds: 0
    spacing: 12

    Component.onDestruction: if (!showing) backend.location.cancel()
    Connections {
        target: backend.location
        function onChanged() {
            if (sheet.showing || !sheet.detected) return
            latitude.text = backend.location.point.lat.toFixed(6)
            longitude.text = backend.location.point.lon.toFixed(6)
        }
    }
    EText {
        visible: sheet.showing
        width: parent.width
        text: ((sheet.loc.lat || 0).toFixed(6) + ", " + (sheet.loc.lon || 0).toFixed(6))
        strong: true
        px: 20
        horizontalAlignment: Text.AlignHCenter
    }
    EText {
        visible: sheet.showing && !backend.chat.paused
        width: parent.width
        text: qsTr("Opening OpenStreetMap shares these coordinates with the map service.")
        muted: true
    }
    EButton {
        visible: sheet.showing && !backend.chat.paused
        width: parent.width
        text: qsTr("Open in OpenStreetMap")
        kind: "primary"; glyph: "external-link"
        onClicked: backend.openMap(sheet.loc)
    }
    EButton {
        visible: sheet.showing
        width: parent.width
        text: qsTr("Copy coordinates")
        glyph: "copy"
        onClicked: {
            backend.copy(sheet.loc.lat.toFixed(6)+", "+sheet.loc.lon.toFixed(6))
            sheet.app.toast(qsTr("Copied"))
        }
    }
    EButton {
        visible: sheet.live
        width: parent.width
        kind: "danger"
        text: qsTr("Stop sharing")
        onClicked: { backend.location.stop(); sheet.app.dialog = "" }
    }
    EText {
        visible: !sheet.showing
        width: parent.width
        muted: true
        text: qsTr("Enter coordinates or use your device’s current location.")
    }
    EButton {
        visible: !sheet.showing && !sheet.sharing
        width: parent.width
        text: backend.location.waiting ? qsTr("Finding your location…") : qsTr("Use my location")
        enabled: !backend.location.waiting && !backend.busy
        glyph: "navigation"
        onClicked: backend.location.locate()
    }
    EField {
        id: latitude
        objectName: "latitude"
        visible: !sheet.showing
        width: parent.width
        placeholderText: qsTr("Latitude")
        maximumLength: 16
        inputMethodHints: Qt.ImhFormattedNumbersOnly
        onTextEdited: { backend.location.cancel(); sheet.seconds = 0 }
    }
    EField {
        id: longitude
        objectName: "longitude"
        visible: !sheet.showing
        width: parent.width
        placeholderText: qsTr("Longitude")
        maximumLength: 16
        inputMethodHints: Qt.ImhFormattedNumbersOnly
        onTextEdited: { backend.location.cancel(); sheet.seconds = 0 }
    }
    Column {
        visible: !sheet.showing && sheet.detected && !backend.chat.prefs?.strict?.active
        width: parent.width
        EText { text: qsTr("Share for"); strong: true }
        Flow {
            width: parent.width
            spacing: 4
            Repeater {
                model: [[0,qsTr("Just once")],[900,qsTr("15 min")],[3600,qsTr("1 hour")],[28800,qsTr("8 hours")]]
                delegate: EButton {
                    required property var modelData
                    text: modelData[1]
                    kind: sheet.seconds === modelData[0] ? "primary" : "quiet"
                    onClicked: sheet.seconds = modelData[0]
                }
            }
        }
        EText {
            visible: sheet.seconds > 0
            width: parent.width
            text: qsTr("Everyone in this chat can follow your location until the timer ends or you stop sharing.")
            muted: true; px: 15
        }
    }
    EButton {
        objectName: "sendLocation"
        visible: !sheet.showing
        width: parent.width
        text: sheet.seconds ? qsTr("Share live location") : qsTr("Send location")
        glyph: "map-pin"
        kind: "primary"
        enabled: !!latitude.text.trim() && !!longitude.text.trim() && !backend.location.waiting && !backend.busy
        onClicked: {
            if (sheet.detected) backend.location.sendPoint(backend.selected,sheet.seconds)
            else backend.run("location",{lat:Number(latitude.text.replace(",",".")),lon:Number(longitude.text.replace(",","."))})
        }
    }
}
