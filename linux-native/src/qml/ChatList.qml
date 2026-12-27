import QtQuick
import QtQuick.Controls

Item {
    id: sidebar
    property var app: ApplicationWindow.window
    property bool contacts
    property bool archived
    readonly property var rows: backend.chats.filter(c => !!c.prefs.archived === archived)
    readonly property var listed: contacts ? rows.filter(c => !c.group && title(c).toLowerCase().includes(filter.text.toLowerCase())) : rows
    readonly property var currentChats: listed.filter(c => !c.paused)
    readonly property var pausedChats: listed.filter(c => c.paused)
    readonly property int archivedCount: backend.chats.length - rows.length
    readonly property var book: backend.profile.contacts || []
    readonly property bool empty: rows.length === 0 && (archived || archivedCount === 0)
    function title(c) { return c?.name || qsTr("Invitation") }
    component NetworkHeading: Row {
        id: heading
        required property bool paused
        readonly property bool tor: paused !== backend.torOnly
        width: parent.width
        height: Math.max(38, label.implicitHeight + 12)
        leftPadding: 10
        spacing: 6
        EIcon {
            anchors.verticalCenter: parent.verticalCenter
            glyph: heading.tor ? "shield" : "globe"
            size: 16
            tint: label.color
        }
        EText {
            id: label
            anchors.verticalCenter: parent.verticalCenter
            width: parent.width - 40 - (pausedLabel.visible ? pausedLabel.width + 6 : 0)
            text: heading.tor ? qsTr("Tor chats") : qsTr("Regular chats")
            strong: true; single: true; px: 15
            color: heading.paused ? look.colors.textMuted : look.colors.primary
        }
        EText {
            id: pausedLabel
            visible: heading.paused
            anchors.verticalCenter: parent.verticalCenter
            text: qsTr("Paused")
            muted: true; px: 14
        }
    }
    function preview(c) {
        if (c.prefs.removed) return qsTr("You were removed from the group.")
        if (c.prefs.refused) return c.prefs.declined ? qsTr("Request declined") : qsTr("Link already used")
        if (c.prefs.blocked) return qsTr("Blocked")
        if (c.prefs.draft) return qsTr("Draft · %1").arg(c.prefs.draft)
        if (!c.active) return c.prefs.outgoing ? qsTr("Hasn't opened your link yet") :
                     c.prefs.approval ? qsTr("Waiting for approval") : qsTr("Waiting for %1 to open Echo").arg(c.name)
        const m = c.last
        if (!m) return c.group ? qsTr("Group created") : qsTr("Chat started")
        if (m.deleted) return qsTr("Message deleted")
        const prefix = c.group && !m.mine ? m.sender + " · " : ""
        if (m.type === "dm-invite") return qsTr("Private chat invitation")
        if (m.type === "pay") return prefix + qsTr("Payment request")
        if (m.type === "loc") return prefix + qsTr("Location")
        if (m.type === "group-invite") return qsTr("Invitation to “%1”").arg(m.text)
        if (m.type === "file") return prefix + (m.file.voice ? qsTr("Voice message") : m.file.name)
        return prefix + (m.text || "")
    }
    Item {
        id: content
        anchors.horizontalCenter: parent.horizontalCenter
        width: Math.min(640,parent.width)
        height: parent.height
        Item {
            id: bar
            x: 16
            y: 12
            width: parent.width-32
            height: Math.max(52, titleBlock.implicitHeight)
            AbstractButton {
                width: 40; height: 40
                visible: !sidebar.archived
                id: profileButton
                objectName: "profileButton"
                Accessible.name: qsTr("Settings")
                hoverEnabled: true
                anchors.left: parent.left
                anchors.verticalCenter: parent.verticalCenter
                contentItem: Avatar { name: backend.profile.name || ""; emoji: backend.profile.avatar || ""; photo: backend.profile.photo || ""; size: 40 }
                background: Rectangle { radius: 20; color: "transparent"; border.width: profileButton.visualFocus ? 2 : 0; border.color: look.colors.primary }
                onClicked: sidebar.app.go("settings")
            }
            EIconButton {
                id: back
                visible: sidebar.archived
                glyph: "arrow-left"
                label: qsTr("Back")
                anchors.left: parent.left
                anchors.verticalCenter: parent.verticalCenter
                onClicked: sidebar.app.back()
            }
            Column {
                id: titleBlock
                anchors.left: sidebar.archived ? back.right : profileButton.right
                anchors.leftMargin: 8
                anchors.right: actions.left
                anchors.rightMargin: 4
                anchors.verticalCenter: parent.verticalCenter
                EText {
                    width: parent.width; single: true
                    text: sidebar.archived ? qsTr("Archived") : sidebar.contacts ? qsTr("Contacts") : qsTr("Chats")
                    font.weight: Font.Bold
                    px: backend.torOnly ? 22 : 26
                }
                AbstractButton {
                    id: status
                    objectName: "torStatus"
                    width: parent.width
                    height: Math.max(22,statusLabel.implicitHeight)
                    visible: backend.torOnly
                    text: sidebar.app.torStatus
                    hoverEnabled: true
                    focusPolicy: Qt.StrongFocus
                    Accessible.description: qsTr("Tor connection log")
                    ToolTip.text: qsTr("Tor connection log")
                    ToolTip.visible: visible && hovered && !sidebar.app.dialog
                    ToolTip.delay: 600
                    onClicked: sidebar.app.show("torLog")
                    contentItem: Item {
                        EText {
                            id: statusLabel
                            width: Math.min(implicitWidth, parent.width-16)
                            anchors.verticalCenter: parent.verticalCenter
                            text: status.text
                            muted: !status.hovered && !status.visualFocus
                            font.underline: status.hovered || status.visualFocus
                            single: true
                            px: 13
                        }
                        EIcon {
                            anchors.left: statusLabel.right
                            anchors.verticalCenter: parent.verticalCenter
                            glyph: "chevron-right"
                            size: 15
                            tint: statusLabel.color
                        }
                    }
                }
            }
            Row {
                id: actions
                anchors.right: parent.right
                anchors.verticalCenter: parent.verticalCenter
                EIconButton {
                    visible: !sidebar.empty && !sidebar.contacts
                    glyph: "search"
                    label: qsTr("Search")
                    onClicked: sidebar.app.show("search",{all:true})
                }
                EIconButton {
                    objectName: "scanButton"
                    visible: !sidebar.archived
                    glyph: sidebar.contacts ? "user-plus" : "qr-code"
                    label: sidebar.contacts ? qsTr("Add contact") : qsTr("Scan a QR code")
                    onClicked: sidebar.app.show(sidebar.contacts ? "contact" : "scan")
                }
                EIconButton {
                    objectName: "write"
                    visible: !sidebar.archived
                    glyph: "square-pen"
                    label: qsTr("Write")
                    onClicked: sidebar.app.beginWrite()
                }
            }
        }
        Flickable {
            id: scroll
            y: bar.y + bar.height + 4
            width: parent.width
            height: tabs.y-y
            boundsBehavior: Flickable.StopAtBounds
            clip: true
            contentWidth: width
            contentHeight: list.height+8
            ScrollBar.vertical: ScrollBar {}
            Column {
                id: list
                x: 8
                width: scroll.width-16
                spacing: 2
                Column {
                    visible: sidebar.empty && !sidebar.contacts
                    width: parent.width - 32
                    x: 16
                    topPadding: 40
                    spacing: 12
                    Image {
                        visible: !sidebar.archived
                        anchors.horizontalCenter: parent.horizontalCenter
                        width: 56; height: 56
                        source: "qrc:/echolinux.svg"
                        sourceSize: Qt.size(112,112)
                    }
                    EText {
                        width: parent.width
                        horizontalAlignment: Text.AlignHCenter
                        text: sidebar.archived ? qsTr("No archived chats") : qsTr("Your first sealed message")
                        strong: true
                        px: 20
                    }
                    EText {
                        visible: !sidebar.archived
                        width: Math.min(416,parent.width-16)
                        anchors.horizontalCenter: parent.horizontalCenter
                        horizontalAlignment: Text.AlignHCenter
                        text: qsTr("Pick someone and write. They get a link by text or email, read your message in their browser and reply.")
                        muted: true
                        px: 15
                    }
                    EButton {
                        visible: !sidebar.archived
                        objectName: "writeFirst"
                        anchors.horizontalCenter: parent.horizontalCenter
                        kind: "primary"
                        big: true
                        text: qsTr("Write to someone")
                        onClicked: sidebar.app.beginWrite()
                    }
                }
                Column {
                    width: parent.width
                    visible: sidebar.contacts
                    EField {
                        id: filter
                        width: parent.width-16
                        x: 8
                        placeholderText: qsTr("Search")
                    }
                    EOption { glyph: "user-plus"; text: qsTr("New contact"); onClicked: sidebar.app.go("compose") }
                    EOption { glyph: "users"; text: qsTr("New group"); onClicked: sidebar.app.go("group") }
                    EOption { glyph: "qr-code"; text: qsTr("Scan a QR code"); onClicked: sidebar.app.show("scan") }
                    Repeater {
                        model: sidebar.contacts ? sidebar.book : []
                        delegate: EOption {
                            required property var modelData
                            visible: modelData.name.toLowerCase().includes(filter.text.toLowerCase())
                            text: modelData.name
                            hint: modelData.phone || modelData.email || ""
                            iconText: modelData.name.slice(0,1).toUpperCase()
                            onClicked: sidebar.app.go("compose",modelData)
                            onPressAndHold: sidebar.app.show("contact",modelData)
                        }
                    }
                }
                Component {
                    id: chatRow
                    AbstractButton {
                        id: row
                        required property var modelData
                        readonly property var c: modelData
                        readonly property bool unread: c.unread > 0
                        objectName: "chatRow_" + c.id
                        width: parent.width
                        height: Math.max(72,64*look.scale)
                        hoverEnabled: true
                        Accessible.name: sidebar.title(c)
                        Accessible.description: (c.paused ? qsTr("Paused") + " · " : "") + sidebar.preview(c)
                        background: Rectangle {
                            radius: 16
                            color: row.down || row.c.id === backend.selected ? look.colors.surface2 :
                                   row.visualFocus || row.hovered ? look.colors.surface : "transparent"
                        }
                        contentItem: Row {
                            leftPadding: 8
                            spacing: 12
                            Avatar {
                                anchors.verticalCenter: parent.verticalCenter
                                name: sidebar.title(row.c)
                                emoji: row.c.avatar
                                photo: row.c.photo || ""
                                group: row.c.group
                                pending: !row.c.active
                                hue: row.c.hue
                            }
                            Column {
                                width: row.width-80
                                anchors.verticalCenter: parent.verticalCenter
                                spacing: 2
                                Row {
                                    width: parent.width
                                    spacing: 4
                                    EText {
                                        width: Math.max(0,parent.width - time.width - (mutedIcon.visible ? 26 : 8) - (botBadge.visible ? botBadge.width+4 : 0))
                                        text: sidebar.title(row.c)
                                        strong: true
                                        single: true
                                    }
                                    EText {
                                        id: botBadge
                                        visible: !!row.c.bot
                                        anchors.verticalCenter: parent.verticalCenter
                                        px: 14; strong: true; color: look.colors.primary
                                        text: qsTr("Bot")
                                    }
                                    EIcon {
                                        id: mutedIcon
                                        visible: !!row.c.prefs.muted
                                        anchors.verticalCenter: parent.verticalCenter
                                        size: 15; glyph: "bell-off"; tint: look.colors.textMuted
                                    }
                                    EText {
                                        id: time
                                        text: new Date(row.c.latest).toDateString() === new Date().toDateString() ?
                                              backend.when(row.c.latest) : Qt.formatDate(new Date(row.c.latest),"dd.MM")
                                        anchors.verticalCenter: parent.verticalCenter
                                        color: row.unread ? look.colors.primary : look.colors.textMuted
                                        px: 13
                                        strong: row.unread
                                    }
                                }
                                Row {
                                    width: parent.width
                                    spacing: 4
                                    EIcon {
                                        id: check
                                        readonly property bool failed: ["undelivered","failed"].includes(row.c.last?.status)
                                        visible: !row.c.active || !!row.c.last?.mine
                                        anchors.verticalCenter: parent.verticalCenter
                                        size: 15
                                        glyph: failed ? "triangle-alert" : !row.c.active || row.c.last?.status === "queued" ? "clock" :
                                               row.c.last?.delivery ? "check-check" : "check"
                                        tint: failed ? look.colors.danger : row.c.last?.delivery === "r" ? look.colors.primary : look.colors.textMuted
                                    }
                                    EText {
                                        width: Math.max(0,parent.width - (check.visible ? 19 : 0) - (badge.visible ? badge.width+4 : 0))
                                        single: true
                                        text: sidebar.preview(row.c).replace(/\s+/g," ")
                                        muted: true
                                        px: 15
                                    }
                                    Rectangle {
                                        id: badge
                                        visible: row.unread
                                        width: Math.max(22,number.width+10)
                                        height: 22; radius: 11; color: look.colors.primary
                                        EText {
                                            id: number
                                            anchors.centerIn: parent
                                            text: (row.c.mentions ? "@ " : "") + row.c.unread
                                            strong: true; px: 13
                                            color: look.colors.onPrimary
                                        }
                                    }
                                }
                            }
                        }
                        onClicked: sidebar.app.openChat(c.id)
                        onPressAndHold: sidebar.app.show("chatActions",c)
                        TapHandler {
                            acceptedButtons: Qt.RightButton
                            onTapped: sidebar.app.show("chatActions",row.c)
                        }
                    }
                }
                NetworkHeading {
                    objectName: "currentNetwork"
                    visible: sidebar.currentChats.length > 0 && sidebar.pausedChats.length > 0
                    paused: false
                }
                Repeater { model: sidebar.currentChats; delegate: chatRow }
                NetworkHeading {
                    objectName: "pausedNetwork"
                    visible: sidebar.pausedChats.length > 0
                    paused: true
                }
                Repeater { model: sidebar.pausedChats; delegate: chatRow }
                EOption {
                    visible: !sidebar.contacts && !sidebar.archived && sidebar.archivedCount > 0
                    glyph: "archive"
                    text: qsTr("Archived (%1)").arg(sidebar.archivedCount)
                    onClicked: sidebar.app.go("archived")
                }
            }
        }
        TabBarEcho {
            id: tabs
            objectName: "chatTabs"
            anchors.bottom: parent.bottom
            width: parent.width
            current: sidebar.contacts || sidebar.app?.page === "write" || sidebar.app?.page === "compose" ? "contacts" : "home"
        }
    }
}
