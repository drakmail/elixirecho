import QtQuick
import QtMultimedia

FocusScope {
    id: view
    objectName: "callView"
    focus: true
    readonly property var call: backend.calls.info || {}
    readonly property var people: call.participants || []
    readonly property bool incoming: call.status === "incoming"
    readonly property bool picture: !!call.video && !incoming
    readonly property bool connected: call.status === "connected"
    readonly property bool compact: width < 480 || height < 530
    readonly property var colors: look.colors
    Rectangle { anchors.fill: parent; color: view.colors.bg }
    Wallpaper { anchors.fill: parent; wall: look.wall }
    MouseArea { anchors.fill: parent; onWheel: wheel => wheel.accepted = true }

    Rectangle {
        id: panel
        anchors.centerIn: parent
        width: Math.max(1,Math.min(view.width-24,view.picture ? 872 : 400))
        height: Math.max(1,Math.min(view.height-24,view.picture ? 660 : 420))
        color: view.colors.surface
        radius: 28
        Column {
            id: title
            x: 18; width: parent.width-36
            y: view.compact ? 16 : 24
            spacing: 4
            EText {
                width: parent.width; px: 25; strong: true; single: true
                text: view.call.name || ""
                horizontalAlignment: Text.AlignHCenter
            }
            EText {
                width: parent.width; muted: true; single: true
                text: view.incoming ? (view.call.video ? qsTr("Incoming video call") : qsTr("Incoming audio call"))
                    : view.connected ? (view.call.time || "") : view.call.status === "ringing" ? qsTr("Ringing…") : qsTr("Connecting…")
                horizontalAlignment: Text.AlignHCenter
            }
            TorCallWarning {
                visible: view.incoming && backend.torOnly
                horizontalAlignment: Text.AlignHCenter
            }
        }
        Item {
            id: stage
            anchors.top: title.bottom
            anchors.bottom: controls.top
            anchors.left: parent.left
            anchors.right: parent.right
            anchors.margins: 15
            Column {
                anchors.centerIn: parent
                width: parent.width
                visible: !view.picture
                spacing: 10
                Avatar {
                    anchors.horizontalCenter: parent.horizontalCenter
                    name: view.call.caller || view.call.name || ""
                    size: Math.max(48,Math.min(114,stage.height-42))
                }
                EText {
                    width: parent.width; single: true
                    visible: !!view.call.group
                    horizontalAlignment: Text.AlignHCenter
                    text: view.incoming ? qsTr("%1 is calling").arg(view.call.caller || "")
                          : view.people.map(p=>p.name).join(", ")
                }
            }
            Grid {
                visible: view.picture
                anchors.fill: parent
                id: grid
                columns: view.people.length > 4 ? 3 : view.people.length > 1 ? 2 : 1
                spacing: 6
                Repeater {
                    model: view.picture ? view.people.length : 0
                    delegate: Rectangle {
                        required property int index
                        readonly property var participant: view.people[index] || {}
                        readonly property string peer: participant.key || ""
                        width: (stage.width+6)/grid.columns-6
                        height: (stage.height+6)/Math.max(1,Math.ceil(view.people.length/grid.columns))-6
                        color: "#181a1c"
                        radius: 12
                        onPeerChanged: if (peer && feed) backend.calls.display(peer,feed.videoSink)
                        VideoOutput {
                            id: feed
                            anchors.fill: parent
                            clip: true
                            fillMode: VideoOutput.PreserveAspectFit
                            Component.onCompleted: if (parent.peer) backend.calls.display(parent.peer,videoSink)
                        }
                        EText {
                            x: 10; y: parent.height-height-8; width: parent.width-20
                            text: parent.participant.name || ""; px: 14; color: "white"; single: true
                            style: Text.Outline; styleColor: "#80000000"
                        }
                    }
                }
            }
            Rectangle {
                id: self
                visible: view.picture && !!view.call.camera
                color: view.colors.surface2
                width: view.connected ? Math.min(stage.width*0.32,170) : stage.width
                height: view.connected ? width*0.66 : stage.height
                anchors.bottom: parent.bottom
                anchors.right: parent.right
                radius: 14
                VideoOutput {
                    id: preview
                    anchors.fill: parent
                    fillMode: VideoOutput.PreserveAspectFit
                    mirrored: true
                    clip: true
                    Component.onCompleted: if (view.picture) backend.calls.display("",videoSink)
                    Connections {
                        target: view
                        function onPictureChanged() { if (view.picture) backend.calls.display("",preview.videoSink) }
                    }
                }
            }
        }
        Row {
            id: controls
            anchors.horizontalCenter: parent.horizontalCenter
            anchors.bottom: parent.bottom
            anchors.bottomMargin: view.compact ? 18 : 30
            spacing: 16
            EIconButton {
                objectName: "answerCall"
                visible: view.incoming
                label: qsTr("Answer"); glyph: view.call.video ? "video" : "phone"; size: 60
                fill: view.colors.primary; tint: view.colors.onPrimary
                onClicked: backend.calls.accept()
            }
            EIconButton {
                visible: !view.incoming; size: 60
                label: view.call.muted ? qsTr("Unmute microphone") : qsTr("Mute microphone")
                glyph: view.call.muted ? "mic-off" : "mic"
                fill: view.call.muted ? view.colors.primary : view.colors.surface2
                tint: view.call.muted ? view.colors.onPrimary : view.colors.text
                onClicked: backend.calls.toggleMute()
            }
            EIconButton {
                visible: view.picture; size: 60
                label: view.call.camera ? qsTr("Turn off camera") : qsTr("Turn on camera")
                glyph: view.call.camera ? "video" : "video-off"
                fill: view.call.camera ? view.colors.surface2 : view.colors.primary
                tint: view.call.camera ? view.colors.text : view.colors.onPrimary
                onClicked: backend.calls.toggleCamera()
            }
            EIconButton {
                label: view.incoming ? qsTr("Decline") : qsTr("Hang up")
                glyph: "phone-off"; size: 60
                fill: view.colors.danger; tint: view.colors.bg
                onClicked: backend.calls.hangup()
            }
        }
    }
}
