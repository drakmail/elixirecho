import QtQuick
import QtQuick.Controls

Item {
    id: view
    objectName: "torLog"
    required property string status
    EText {
        id: summary
        width: parent.width
        text: view.status + (backend.relayTotal || backend.online ? " · " + qsTr("%n relays connected","",backend.online) : "")
        px: 15
        strong: true
    }
    Rectangle {
        id: divider
        width: parent.width
        height: 1
        y: summary.height+12
        color: look.colors.line
    }
    ListView {
        id: events
        objectName: "torLogEntries"
        anchors.top: divider.bottom
        anchors.topMargin: 8
        anchors.bottom: parent.bottom
        width: parent.width
        clip: true
        boundsBehavior: Flickable.StopAtBounds
        model: backend.torLog
        ScrollBar.vertical: ScrollBar {
            onPressedChanged: events.follow = !pressed && events.atYEnd
        }

        // Follow the latest event only while the reader is at the end.
        property bool follow: true
        function showLatest() {
            if (follow && !atYEnd) positionViewAtEnd()
        }
        onMovementStarted: follow = false
        onMovementEnded: follow = atYEnd
        onCountChanged: Qt.callLater(showLatest)
        onHeightChanged: Qt.callLater(showLatest)
        onContentHeightChanged: Qt.callLater(showLatest)
        Component.onCompleted: positionViewAtEnd()

        delegate: Item {
            required property string stamp
            required property string description
            required property int tone
            width: ListView.view.width-10
            height: Math.max(timeLabel.height, message.height)+12
            EText {
                id: timeLabel
                y: 6
                text: parent.stamp
                font.family: "monospace"
                px: 13
                muted: true
            }
            EIcon {
                id: marker
                anchors.left: timeLabel.right
                anchors.leftMargin: 10
                y: 6+(timeLabel.height-height)/2
                size: 16
                glyph: parent.tone < 0 ? "circle-alert" : parent.tone > 0 ? "check" : "clock"
                tint: parent.tone < 0 ? look.colors.danger : parent.tone > 0 ? look.colors.primary : look.colors.textMuted
            }
            EText {
                id: message
                anchors.left: marker.right
                anchors.leftMargin: 8
                anchors.right: parent.right
                y: 5
                text: parent.description
                color: parent.tone < 0 ? look.colors.danger : look.colors.text
                px: 14
            }
        }
    }
}
