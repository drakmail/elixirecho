import QtQuick
import QtQuick.Controls

Item {
    id: screen
    property var app: ApplicationWindow.window
    readonly property var chat: backend.chat
    readonly property var prefs: chat.prefs || {}
    readonly property var colors: look.hues[chat.hue || 0]
    readonly property bool strict: !!prefs.strict?.active
    readonly property bool off: !!chat.paused || !!prefs.refused || !!prefs.removed || !!prefs.blocked || !!prefs.left || !!chat.revoking
    readonly property real inner: Math.max(0, width - (app?.wide ? 32 : 24))
    readonly property int count: chat.people?.length || 0
    function status() {
        if (off) {
            if (chat.paused) return chat.net === "tor" ? qsTr("Tor chat") : qsTr("Regular chat")
            if (prefs.removed) return qsTr("You were removed from the group.")
            if (prefs.blocked) return qsTr("Blocked")
            if (chat.revoking) return qsTr("Waiting for the administrator to remove a device.")
            if (prefs.refused) return prefs.declined ? qsTr("Request declined") : qsTr("Link already used")
            return qsTr("You left this group.")
        }
        if (!chat.active)
            return prefs.outgoing ? qsTr("Hasn't opened your link yet") : prefs.approval ? qsTr("Waiting for approval") : qsTr("Waiting for %1 to open Echo").arg(chat.name || "")
        if (chat.group)
            return qsTr("%n members", "", count) + " · " + qsTr("end-to-end encrypted")
        if (chat.bot)
            return qsTr("Bot") + " · " + qsTr("end-to-end encrypted")
        return strict ? qsTr("Disappearing messages · %1 min").arg(prefs.strict.ttl/60) : qsTr("End-to-end encrypted")
    }
    function details() { if (chat.id) app.go("info") }
    function moveTo(uid) {
        const idx = backend.messages.locate(uid)
        if (idx >= 0) {
            messages.stick = false
            messages.positionViewAtIndex(idx,ListView.Center)
            messages.highlighted = uid
            highlight.restart()
        }
    }
    function settle() {
        if (app?.jump) {
            moveTo(app.jump)
            app.jump = ""
        } else if (messages.stick && !messages.moving) messages.positionViewAtEnd()
    }
    Component.onCompleted: Qt.callLater(settle)
    Connections {
        target: backend.messages
        function onModelReset() { messages.stick = true; Qt.callLater(screen.settle) }
        function onAppended() {
            if (messages.stick) Qt.callLater(screen.settle)
        }
    }
    Connections {
        target: screen.app
        function onJumpChanged() { if (screen.app.jump) Qt.callLater(screen.settle) }
    }
    Timer { id: highlight; interval: 1800; onTriggered: messages.highlighted = "" }
    Wallpaper { anchors.fill: parent }
    Rectangle {
        id: chatHeader
        width: parent.width
        height: bar.height + 12 + notice.height
        color: look.colors.bar
        Item {
            id: bar
            y: 6; height: Math.max(60,54*look.scale)
            anchors.horizontalCenter: parent.horizontalCenter
            width: screen.inner
            EIconButton {
                id: back
                visible: !screen.app?.wide
                anchors.verticalCenter: parent.verticalCenter
                anchors.left: parent.left; anchors.leftMargin: -6
                size: 38; glyph: "arrow-left"
                label: qsTr("Back")
                onClicked: screen.app.back()
            }
            Avatar {
                id: headIcon
                anchors.left: parent.left; anchors.leftMargin: back.visible ? 36 : 0
                anchors.verticalCenter: parent.verticalCenter
                size: 40
                group: !!screen.chat.group
                emoji: screen.chat.avatar || ""
                photo: screen.chat.photo || ""
                name: screen.chat.name || "?"
                pending: !screen.chat.active
                TapHandler { onTapped: screen.details() }
            }
            Column {
                anchors.left: headIcon.right
                anchors.leftMargin: back.visible ? 8 : 20
                anchors.right: buttons.left
                anchors.rightMargin: 4
                anchors.verticalCenter: parent.verticalCenter
                Row {
                    width: parent.width
                    spacing: 5
                    EText {
                        width: Math.min(parent.width - (shield.visible ? 24 : 0),implicitWidth)
                        single: true; px: 20; strong: true
                        text: screen.chat.name || qsTr("Invitation")
                    }
                    EIcon { id: shield; visible: !!screen.prefs.verified; glyph: "shield-check"; size: 18; tint: screen.colors.primary; anchors.verticalCenter: parent.verticalCenter }
                    TapHandler { onTapped: screen.details() }
                }
                AbstractButton {
                    width: parent.width
                    height: statusLine.implicitHeight + 3
                    Accessible.name: statusLine.text
                    contentItem: Row {
                        spacing: 4
                        EIcon {
                            size: 16
                            anchors.verticalCenter: parent.verticalCenter
                            glyph: screen.chat.paused ? (screen.chat.net === "tor" ? "shield" : "globe") :
                                   screen.off ? "ban" : screen.chat.active ? screen.strict ? "lock-keyhole" : "lock" : "clock"
                            tint: look.colors.textMuted
                        }
                        EText {
                            id: statusLine
                            width: parent.width - 20
                            text: screen.status()
                            single: true; muted: true; px: 13
                            anchors.verticalCenter: parent.verticalCenter
                        }
                    }
                    onClicked: screen.chat.group || screen.chat.bot || !screen.chat.writable ? screen.details() : screen.app.show("strict")
                }
            }
            Row {
                id: buttons
                anchors.right: parent.right
                anchors.verticalCenter: parent.verticalCenter
                EIconButton {
                    glyph: "phone"; label: qsTr("Audio call")
                    visible: !!screen.chat.callable && screen.width > 440
                    onClicked: screen.app.show("call",{video:false})
                }
                EIconButton {
                    glyph: "video"; label: qsTr("Video call")
                    visible: !!screen.chat.callable && screen.width > 540
                    onClicked: screen.app.show("call",{video:true})
                }
                EIconButton {
                    objectName: "chatInfo"
                    glyph: "ellipsis"; label: qsTr("Chat details")
                    onClicked: screen.details()
                }
            }
        }
        Column {
            id: notice
            anchors.top: bar.bottom
            anchors.horizontalCenter: parent.horizontalCenter
            width: screen.inner
            EOption {
                visible: !screen.chat.active && !screen.off
                compact: true
                text: screen.prefs.privateInvite ? qsTr("Private invitation sent") : screen.prefs.outgoing ? qsTr("Share the invitation link") : screen.status()
                glyph: screen.prefs.outgoing ? "link" : "clock"
                hint: qsTr("Messages will be sent when the invitation is accepted.")
                more: !!screen.prefs.outgoing && !screen.prefs.privateInvite
                onClicked: if (more) screen.app.show("share")
            }
            EOption {
                visible: !!screen.chat.writable && !!screen.prefs.strict && !!screen.prefs.strict.peer !== !!screen.prefs.strict.me
                compact: true
                glyph: "timer"
                text: qsTr("Change to disappearing messages pending")
                more: true
                onClicked: screen.app.show("strict")
            }
            EOption {
                visible: !!screen.chat.requests?.length
                compact: true
                glyph: "user-plus"
                text: qsTr("People waiting to join")
                more: true
                onClicked: screen.details()
            }
        }
    }
    ListView {
        id: messages
        objectName: "messages"
        anchors.top: chatHeader.bottom
        anchors.bottom: composer.top
        width: parent.width
        clip: true
        boundsBehavior: Flickable.StopAtBounds
        model: backend.messages
        property bool stick: true
        property string highlighted: ""
        onMovementStarted: stick = false
        onMovementEnded: stick = atYEnd
        onHeightChanged: if (stick) Qt.callLater(screen.settle)
        onContentHeightChanged: if (stick) Qt.callLater(screen.settle)
        ScrollBar.vertical: ScrollBar {
            onPressedChanged: messages.stick = !pressed && messages.atYEnd
        }
        header: Column {
            width: messages.width
            spacing: 16
            topPadding: 24
            bottomPadding: 10
            Rectangle {
                anchors.horizontalCenter: parent.horizontalCenter
                width: firstDay.width+24
                height: firstDay.height+6
                radius: 18
                color: look.colors.surface2
                EText { id: firstDay; anchors.centerIn: parent; text: backend.when(screen.chat.created || Date.now(),true); px: 13; muted: true; strong: true }
            }
            Rectangle {
                anchors.horizontalCenter: parent.horizontalCenter
                width: Math.min(screen.inner,systemText.implicitWidth+20)
                height: systemText.height+8
                radius: 14
                color: Qt.alpha(look.colors.surface,0.82)
                EText {
                    id: systemText
                    anchors.centerIn: parent
                    width: parent.width-20
                    muted: true; px: 15
                    horizontalAlignment: Text.AlignHCenter
                    text: !screen.chat.active ? screen.status() : screen.chat.group && screen.chat.admin ?
                          qsTr("Group “%1” created. Only you can add people to it.").arg(screen.chat.name || "") :
                          screen.chat.bot ? qsTr("This bot can read your messages. Its operator can save them.") :
                          qsTr("End-to-end encrypted")
                }
            }
        }
        delegate: MessageRow {
            required property var entry
            required property var previous
            width: messages.width
            inner: screen.inner
            chat: screen.chat
            colors: screen.colors
            message: entry
            before: previous
            highlighted: messages.highlighted === entry.uid
            onJumpTo: uid => screen.moveTo(uid)
        }
        footer: Column {
            width: messages.width
            bottomPadding: 12
            spacing: 4
            Repeater {
                model: screen.chat.scheduled || []
                delegate: EOption {
                    required property var modelData
                    width: screen.inner
                    anchors.horizontalCenter: parent.horizontalCenter
                    glyph: "calendar-clock"
                    text: modelData.text
                    hint: new Date(modelData.at).toLocaleString(Qt.locale(),Locale.ShortFormat)
                    background: Rectangle { color: look.colors.surface; radius: 16 }
                    onClicked: screen.app.show("scheduled",modelData)
                }
            }
        }
    }
    Composer {
        id: composer
        anchors.bottom: parent.bottom
        width: parent.width
        inner: screen.inner
        colors: screen.colors
        chat: screen.chat
        frozen: screen.off
        banner: screen.status()
        onSent: { messages.stick = true; Qt.callLater(screen.settle) }
    }
    EIconButton {
        visible: messages.contentHeight > messages.height && !messages.atYEnd
        anchors.bottom: composer.top; anchors.bottomMargin: 14
        anchors.right: parent.right; anchors.rightMargin: 16
        glyph: "chevron-right"; rotation: 90
        fill: look.colors.surface
        label: qsTr("Go to the latest message")
        onClicked: { messages.positionViewAtEnd(); messages.stick = true }
    }
}
