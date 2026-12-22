import QtQuick
import QtQuick.Controls

Column {
    id: poll
    required property var message
    required property string self
    required property color ink
    required property color sub
    readonly property var votes: message.votes || {}
    readonly property var choices: votes[self] || []
    function vote(index) {
        const next = choices.includes(index) ? choices.filter(x => x !== index) :
                    message.multi ? choices.concat([index]) : [index]
        backend.run("control",{kind:"vote",uid:message.uid,value:next})
    }
    spacing: 6
    Repeater {
        model: poll.message.options || []
        delegate: AbstractButton {
            id: option
            required property int index
            required property string modelData
            readonly property bool picked: poll.choices.includes(index)
            readonly property int total: Object.values(poll.votes).filter(v => v.includes(index)).length
            width: parent.width
            height: Math.max(42,label.implicitHeight+16)
            hoverEnabled: true
            onClicked: poll.vote(index)
            background: Rectangle {
                radius: 10
                color: Qt.alpha(poll.ink, option.hovered ? .12 : .06)
                Rectangle {
                    radius: 10
                    anchors.left: parent.left
                    width: parent.width*option.total/Math.max(1,Object.keys(poll.votes).length)
                    height: parent.height
                    color: Qt.alpha(poll.ink,.12)
                }
            }
            contentItem: Item {
                EIcon { anchors.left: parent.left; anchors.leftMargin: 8; glyph: option.picked ? "check" : "seal-ring"; tint: poll.ink; size: 16; anchors.verticalCenter: parent.verticalCenter }
                EText {
                    id: label
                    text: option.modelData
                    color: poll.ink
                    strong: option.picked
                    px: 15
                    anchors.left: parent.left; anchors.leftMargin: 30; width: parent.width-66
                    anchors.verticalCenter: parent.verticalCenter
                }
                EText { anchors.right: parent.right; anchors.rightMargin: 10; anchors.verticalCenter: parent.verticalCenter; text: option.total; px: 14; color: poll.sub }
            }
        }
    }
    EText { width: parent.width; color: poll.sub; px: 13; text: message.closed ? qsTr("Poll closed") : qsTr("%n votes","",Object.keys(poll.votes).length) }
}
