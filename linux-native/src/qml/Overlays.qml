import QtQuick
import QtQuick.Controls
import QtMultimedia

FocusScope {
    id: sheetHost
    property var app: ApplicationWindow.window
    readonly property string kind: app?.dialog || ""
    readonly property var dataIn: app?.details || ({})
    readonly property var chat: backend.chat
    readonly property var prefs: chat.prefs || {}
    readonly property var peek: backend.profile.preview || {}
    readonly property bool narrow: width < 620
    signal qr(string value)
    focus: true
    function close() {
        if (kind === "accept") backend.run("dismiss")
        app.dialog = ""
    }
    function control(action,value) {
        backend.run("control",{kind:action,uid:dataIn.uid,value:value})
    }
    function option(key,value) {
        backend.run("chatPref",{chat:dataIn.id || chat.id,key:key,value:value})
        close()
    }
    function titleFor(type) {
        switch (type) {
        case "help": return qsTr("Keyboard shortcuts")
        case "torLog": return qsTr("Tor connection log")
        case "webLink": return qsTr("Open in browser?")
        case "scan": return dataIn.device ? qsTr("Link a device") : qsTr("Open an invitation")
        case "share": return qsTr("Invitation link")
        case "accept": return peek.group || qsTr("Invitation")
        case "message": return qsTr("Message actions")
        case "forward": return qsTr("Forward to")
        case "remove": return qsTr("Delete message?")
        case "strict": return qsTr("Disappearing messages")
        case "chatActions": return dataIn.name || qsTr("Chat details")
        case "forget": return qsTr("Delete chat?")
        case "rename": return qsTr("Rename")
        case "groupPicture": return qsTr("Group picture")
        case "inviteGroup": return qsTr("Invite contacts")
        case "kick": return qsTr("Remove member?")
        case "member": return dataIn.name || qsTr("Members")
        case "leaveGroup": return qsTr("Leave group?")
        case "handOver": return qsTr("Transfer administration?")
        case "unlink": return qsTr("Unlink this device?")
        case "book": return qsTr("Send address book?")
        case "reset": return qsTr("Reset the link?")
        case "password": return qsTr("Passphrase")
        case "search": return qsTr("Search")
        case "emoji": return qsTr("Emoji")
        case "contact": return dataIn.id ? qsTr("Edit contact") : qsTr("Add contact")
        case "attach": return qsTr("Attach")
        case "location": return qsTr("Location")
        case "payment": return dataIn.uid ? qsTr("Payment request") : qsTr("Request money")
        case "poll": return qsTr("New poll")
        case "schedule": return qsTr("Schedule message")
        case "scheduled": return qsTr("Scheduled message")
        case "removePost": return dataIn.replyId ? qsTr("Delete reply?") : qsTr("Delete post?")
        case "postMenu": return qsTr("Post actions")
        case "reportPost": return qsTr("Report to administrator")
        case "sharePost": return qsTr("Share with a group")
        case "postSettings": return qsTr("Feed settings")
        case "post": return qsTr("New post")
        case "postReplies": return qsTr("Replies")
        case "attachment": return qsTr("Attachment")
        case "upload": return qsTr("Send file")
        case "voice": return qsTr("Voice message")
        case "call": return dataIn.video ? qsTr("Video call") : qsTr("Audio call")
        default: return "Echo"
        }
    }
    Rectangle {
        anchors.fill: parent
        color: "#68000000"
        MouseArea { anchors.fill: parent; onClicked: sheetHost.close(); onWheel: wheel => wheel.accepted = true }
    }
    Rectangle {
        id: panel
        objectName: "sheet"
        width: Math.min(sheetHost.kind === "torLog" ? 680 : 480,sheetHost.width-(sheetHost.narrow ? 16 : 48))
        height: Math.min(sheetHost.height-36,76+body.height+22)
        anchors.horizontalCenter: parent.horizontalCenter
        y: sheetHost.narrow ? sheetHost.height-height-8 : (sheetHost.height-height)/2
        radius: 28
        color: look.colors.surface
        MouseArea { anchors.fill: parent }
        EText {
            objectName: "sheetTitle"
            anchors.left: parent.left; anchors.leftMargin: 22
            width: parent.width-88
            y: 20
            text: sheetHost.titleFor(sheetHost.kind)
            px: 22; font.weight: Font.Bold
            single: true
        }
        EIconButton {
            objectName: "closeSheet"
            y: 12; anchors.right: parent.right; anchors.rightMargin: 12
            glyph: "x"; label: qsTr("Close")
            onClicked: sheetHost.close()
        }
        Flickable {
            id: scroll
            interactive: sheetHost.kind !== "torLog"
            anchors.fill: parent
            anchors.topMargin: 70
            anchors.bottomMargin: 20
            clip: true
            boundsBehavior: Flickable.StopAtBounds
            contentWidth: width
            contentHeight: body.height
            ScrollBar.vertical: ScrollBar {}
            Loader {
                id: body
                anchors.horizontalCenter: parent.horizontalCenter
                width: Math.max(1,scroll.width-40)
                onLoaded: scroll.contentY = 0
                sourceComponent: {
                    switch (sheetHost.kind) {
                    case "help": return help
                    case "torLog": return torLog
                    case "webLink": return webLink
                    case "scan": return scan
                    case "share": return share
                    case "accept": return accept
                    case "message": return message
                    case "remove": return removeMessage
                    case "strict": return strict
                    case "chatActions": return chatMenu
                    case "forget": return forget
                    case "rename": return rename
                    case "groupPicture": return groupPicture
                    case "member": return member
                    case "kick": return kick
                    case "leaveGroup":
                    case "handOver":
                    case "unlink":
                    case "book": return confirmChange
                    case "reset": return reset
                    case "inviteGroup":
                    case "forward": return targetChat
                    case "password": return password
                    case "search": return search
                    case "emoji": return emoji
                    case "contact": return contact
                    case "attach": return attach
                    case "payment": return payment
                    case "location": return locationSheet
                    case "upload": return upload
                    case "attachment": return attachment
                    case "voice": return voice
                    case "call": return dial
                    case "poll": return poll
                    case "schedule": return schedule
                    case "scheduled": return scheduled
                    case "removePost": return removePost
                    case "post":
                    case "postMenu":
                    case "postSettings":
                    case "sharePost":
                    case "reportPost":
                    case "postReplies": return postSheet
                    default: return null
                    }
                }
            }
        }
    }
    Component {
        id: torLog
        TorLogView {
            height: Math.min(480,sheetHost.height-150)
            status: sheetHost.app.torStatus
        }
    }
    Component {
        id: webLink
        Column {
            spacing: 14
            EText {
                objectName: "linkHost"
                width: parent.width
                text: sheetHost.dataIn.host || ""
                strong: true
            }
            EText {
                width: parent.width
                text: sheetHost.dataIn.href || ""
                px: 15; muted: true
                maximumLineCount: 5; elide: Text.ElideRight
            }
            EButton {
                width: parent.width; kind: "primary"
                text: qsTr("Open in browser")
                onClicked: { backend.openLink(sheetHost.dataIn.href); sheetHost.close() }
            }
            EButton {
                width: parent.width
                text: qsTr("Copy the link"); glyph: "copy"
                onClicked: {
                    backend.copy(sheetHost.dataIn.href)
                    sheetHost.close()
                    sheetHost.app.toast(qsTr("Link copied"))
                }
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: help
        Column {
            spacing: 10
            Repeater {
                model: [["Ctrl+N", qsTr("New message")],["Ctrl+O",qsTr("Open an invitation")],
                    ["Ctrl+F",qsTr("Search")],["Ctrl+1 / 2 / 3",qsTr("Chats, contacts, posts")],
                    ["Ctrl+,",qsTr("Settings")],["Ctrl+L",qsTr("Lock Echo")],["Enter",qsTr("Send")],
                    ["Shift+Enter",qsTr("New line")],
                    [":smile",qsTr("Choose an emoji with the arrow keys. Enter or Tab inserts it. Esc cancels until the next colon.")],
                    ["Esc",qsTr("Back")],["F1",qsTr("Keyboard shortcuts")],
                    ["Ctrl+W / Q",qsTr("Quit")]]
                delegate: Row {
                    required property var modelData
                    width: parent.width
                    EText { width: Math.min(140,parent.width*0.44); text: modelData[0]; strong: true; px: 15 }
                    EText { width: parent.width-Math.min(140,parent.width*0.44); text: modelData[1]; px: 15 }
                }
            }
        }
    }
    Component {
        id: dial
        Column {
            spacing: 14
            readonly property var live: backend.calls.ongoing[sheetHost.chat.id || ""] || null
            readonly property bool video: live ? !!live.video : !!sheetHost.dataIn.video
            Avatar {
                anchors.horizontalCenter: parent.horizontalCenter
                name: sheetHost.chat.name || ""
                emoji: sheetHost.chat.avatar || ""
                photo: sheetHost.chat.photo || ""
                size: 84
            }
            EText { width: parent.width; text: sheetHost.chat.name || ""; strong: true; px: 23; horizontalAlignment: Text.AlignHCenter }
            EText {
                width: parent.width; muted: true
                text: parent.video ? qsTr("This call uses your microphone and camera.") : qsTr("This call uses your microphone.")
            }
            TorCallWarning {}
            EButton {
                objectName: "startCall"
                width: parent.width; kind: "primary"
                text: parent.live ? qsTr("Join the call") : qsTr("Start call")
                glyph: parent.video ? "video" : "phone"
                onClicked: backend.dial(parent.video)
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: scan
        Column {
            id: scanForm
            readonly property bool device: !!sheetHost.dataIn.device || link.text.includes("#l=")
            spacing: 12
            EText { width: parent.width; text: qsTr("Paste a link or choose an image with the Echo QR code."); muted: true }
            EField {
                id: link
                objectName: "invitation"
                width: parent.width
                placeholderText: scanForm.device ? "https://elixirecho.org/app/#l=…" : "https://elixirecho.org/app/#i=…"
                text: sheetHost.dataIn.text || ""
                Component.onCompleted: forceActiveFocus()
                onAccepted: if (open.enabled) open.clicked()
            }
            Connections {
                target: backend
                function onScanned(text) { cameraView.active = false; link.text = text }
            }
            EText {
                visible: scanForm.device; width: parent.width
                text: qsTr("Only scan a code shown on your own device. Do not use a link someone sent you.")
                color: look.colors.danger
            }
            EField {
                id: localName
                visible: scanForm.device; width: parent.width
                maximumLength: 30; text: "Omarchy"
                placeholderText: qsTr("Name of this device (seen by your contacts)")
            }
            EButton {
                id: open
                width: parent.width
                kind: "primary"
                text: scanForm.device ? qsTr("Compare codes") : qsTr("Open invitation")
                enabled: !!link.text.trim() && !backend.busy
                onClicked: backend.run(scanForm.device ? "link" : "inspect",{text:link.text.trim(),name:localName.text})
            }
            EButton { width: parent.width; text: qsTr("Paste"); glyph: "copy"; onClicked: link.text = backend.qrFromClipboard() }
            EButton { width: parent.width; text: qsTr("Scan with camera"); glyph: "camera"; onClicked: cameraView.active = !cameraView.active }
            Loader { id: cameraView; width: parent.width; active: false; visible: active; source: "Scanner.qml" }
            EButton { width: parent.width; text: qsTr("Choose a QR code"); glyph: "qr-code"; onClicked: backend.scanFile() }
        }
    }
    Component {
        id: share
        Column {
            id: shareBox
            spacing: 12
            property string url: sheetHost.chat.invite || ""
            Image {
                height: width
                width: Math.min(230,parent.width)
                anchors.horizontalCenter: parent.horizontalCenter
                source: look.qr(shareBox.url)
                cache: false
                smooth: false
            }
            EText {
                width: parent.width
                text: sheetHost.chat.group ? (sheetHost.chat.approve ? qsTr("You approve each person who opens this group link.") : qsTr("Anyone with this link can join the group.")) : qsTr("Anyone with the link can read the first message. Send it privately to the intended recipient.")
                px: 15; muted: true
            }
            EField { width: parent.width; readOnly: true; text: shareBox.url; onActiveFocusChanged: if (activeFocus) selectAll() }
            EButton {
                width: parent.width; kind: "primary"; text: qsTr("Copy the link"); glyph: "copy"
                onClicked: { backend.copy(shareBox.url); sheetHost.app.toast(qsTr("Link copied")); sheetHost.close() }
            }
            EButton {
                width: parent.width; glyph: "mail"; text: qsTr("Start by email")
                onClicked: backend.share("email",shareBox.url,sheetHost.prefs.email || "")
            }
            EButton {
                width: parent.width; glyph: "message-square"; text: qsTr("Start on WhatsApp")
                onClicked: backend.share("whatsapp",shareBox.url,sheetHost.prefs.phone || "")
            }
        }
    }
    Component {
        id: accept
        Column {
            spacing: 16
            Avatar {
                anchors.horizontalCenter: parent.horizontalCenter
                name: sheetHost.peek.name || "?"
                emoji: sheetHost.peek.avatar || ""
                size: 74
            }
            EText {
                width: parent.width; horizontalAlignment: Text.AlignHCenter
                text: sheetHost.peek.name || qsTr("Invitation")
                px: 22; strong: true
            }
            EText {
                width: parent.width; text: sheetHost.peek.verified ? qsTr("Invitation signature verified") : qsTr("Waiting for the signed introduction. You can accept now and connect when the sender opens Echo.")
                px: 15; muted: true
            }
            ECard {
                visible: !!sheetHost.peek.message
                width: parent.width; color: look.colors.surface2
                EText { width: parent.width; text: sheetHost.peek.message || "" }
            }
            BotInfo {
                visible: !!sheetHost.peek.bot
                width: parent.width
                info: sheetHost.peek.botInfo || {}
            }
            EText {
                width: parent.width
                visible: !!sheetHost.peek.approval
                text: qsTr("The administrator needs to approve your request.")
            }
            EField { id: answer; visible: !sheetHost.peek.group; width: parent.width; placeholderText: qsTr("Your reply (optional)") }
            EButton {
                objectName: "acceptInvitation"
                width: parent.width; kind: "primary"
                enabled: !backend.busy
                text: sheetHost.peek.approval ? qsTr("Request to join") : sheetHost.peek.group ? qsTr("Join group") : qsTr("Accept invitation")
                onClicked: backend.run("accept",{text:answer.visible ? answer.text : ""})
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: search
        Column {
            spacing: 4
            EField {
                id: query
                objectName: "searchField"
                width: parent.width
                Component.onCompleted: forceActiveFocus()
                placeholderText: qsTr("Search")
                maximumLength: 100
            }
            Repeater {
                id: hits
                model: backend.search(query.text, !!sheetHost.dataIn.all || !backend.selected)
                delegate: EOption {
                    required property var modelData
                    compact: true
                    glyph: modelData.uid ? "message-square" : "user-x"
                    text: modelData.name || qsTr("Invitation")
                    hint: modelData.preview || ""
                    onClicked: sheetHost.app.openChat(modelData.id, modelData.uid || "")
                }
            }
            EText { visible: !hits.count && query.text !== ""; text: qsTr("Nothing found"); px: 15; muted: true }
        }
    }
    Component {
        id: message
        Column {
            property var m: sheetHost.dataIn
            property bool mine: !!m.mine
            property bool valid: !!sheetHost.chat.writable && !m.deleted && m.type !== "dm-invite"
            Flow {
                visible: parent.valid
                width: parent.width
                spacing: 4
                Repeater {
                    model: backend.reactions
                    delegate: EButton {
                        required property string modelData
                        width: Math.min(62,(body.width-12)/6)
                        px: 24
                        text: modelData
                        kind: sheetHost.dataIn.reactions?.[sheetHost.chat.me] === modelData ? "soft" : "quiet"
                        onClicked: sheetHost.control("react",sheetHost.dataIn.reactions?.[sheetHost.chat.me] === modelData ? null : modelData)
                    }
                }
            }
            EOption {
                visible: parent.valid && parent.mine && !sheetHost.dataIn.type &&
                         ["undelivered","failed"].includes(sheetHost.dataIn.status) &&
                         sheetHost.dataIn.uid.startsWith(sheetHost.chat.leaf+":") &&
                         !!sheetHost.dataIn.expiresIn === !!sheetHost.prefs.strict?.active
                compact: true; glyph: "rotate-ccw"; text: qsTr("Send again")
                onClicked: sheetHost.control("resend",null)
            }
            EOption {
                visible: parent.valid; compact: true; glyph: "reply"; text: qsTr("Reply")
                onClicked: { sheetHost.app.respond(sheetHost.dataIn,false); sheetHost.close() }
            }
            EOption {
                visible: !!sheetHost.dataIn.text; compact: true; glyph: "copy"; text: qsTr("Copy")
                onClicked: { backend.copy(sheetHost.dataIn.text); sheetHost.app.toast(qsTr("Copied")); sheetHost.close() }
            }
            EOption {
                visible: parent.valid && parent.mine && !sheetHost.dataIn.type
                compact: true; glyph: "pencil"; text: qsTr("Edit message")
                onClicked: { sheetHost.app.respond(sheetHost.dataIn,true); sheetHost.close() }
            }
            EOption {
                visible: parent.valid && parent.mine && sheetHost.dataIn.type === "poll" && !sheetHost.dataIn.closed && sheetHost.dataIn.uid.startsWith(sheetHost.chat.leaf+":")
                compact: true; glyph: "chart-bar"; text: qsTr("Close poll")
                onClicked: sheetHost.control("poll-close",null)
            }
            EOption {
                visible: !!sheetHost.dataIn.forwardable
                compact: true; glyph: "forward"; text: qsTr("Forward")
                onClicked: sheetHost.app.show("forward",sheetHost.dataIn)
            }
            EOption {
                compact: true; glyph: "trash-2"; danger: true; text: qsTr("Delete")
                onClicked: sheetHost.app.show("remove",sheetHost.dataIn)
            }
        }
    }
    Component {
        id: removeMessage
        Column {
            spacing: 12
            EButton {
                visible: !!sheetHost.dataIn.mine && !!sheetHost.chat.writable && !sheetHost.dataIn.deleted
                width: parent.width
                text: qsTr("Delete for everyone"); kind: "danger"
                onClicked: sheetHost.control("del",null)
            }
            EButton { width: parent.width; text: qsTr("Delete for me"); onClicked: sheetHost.control("hide",null) }
            EButton { width: parent.width; kind: "quiet"; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: strict
        Column {
            id: strictBox
            spacing: 12
            property var policy: sheetHost.prefs.strict || {}
            property int ttl: policy.ttl || 300
            EText {
                width: parent.width
                text: qsTr("Both people must agree. New messages disappear after reading. If the other person is offline, a message may never arrive.")
                muted: true; px: 15
            }
            EText {
                width: parent.width
                text: strictBox.policy.active ? qsTr("Disappearing messages are on") : qsTr("Standard mode")
                strong: true
            }
            Row {
                width: parent.width
                spacing: 6
                Repeater {
                    model: [60,300,600]
                    delegate: EButton {
                        required property int modelData
                        width: (parent.width - 12)/3
                        text: qsTr("%1 min").arg(modelData/60)
                        kind: strictBox.ttl === modelData ? "primary" : "soft"
                        onClicked: strictBox.ttl = modelData
                    }
                }
            }
            EButton {
                width: parent.width; kind: "primary"
                text: strictBox.policy.peer ? qsTr("Accept") : qsTr("Ask to turn on")
                onClicked: backend.run("strict",{value:true,ttl:strictBox.ttl})
            }
            EButton {
                visible: !!strictBox.policy.me || !!strictBox.policy.active
                width: parent.width; text: qsTr("Turn off")
                onClicked: backend.run("strict",{value:false,ttl:strictBox.ttl})
            }
        }
    }
    Component {
        id: chatMenu
        Column {
            EOption {
                glyph: "info"; text: qsTr("Chat details"); compact: true
                onClicked: { sheetHost.app.openChat(sheetHost.dataIn.id); sheetHost.app.go("info") }
            }
            EOption {
                glyph: "archive"; text: sheetHost.dataIn.prefs?.archived ? qsTr("Unarchive") : qsTr("Archive")
                compact: true; onClicked: sheetHost.option("archived",!sheetHost.dataIn.prefs?.archived)
            }
            EOption {
                glyph: sheetHost.dataIn.prefs?.muted ? "bell" : "bell-off"; compact: true
                text: sheetHost.dataIn.prefs?.muted ? qsTr("Unmute") : qsTr("Mute")
                onClicked: sheetHost.option("muted",sheetHost.dataIn.prefs?.muted ? 0 : -1)
            }
            EOption {
                glyph: "check"; compact: true
                text: sheetHost.dataIn.prefs?.pinned ? qsTr("Unpin") : qsTr("Pin")
                onClicked: sheetHost.option("pinned",!sheetHost.dataIn.prefs?.pinned)
            }
            EOption {
                glyph: "trash-2"; compact: true; danger: true; text: qsTr("Delete chat")
                onClicked: sheetHost.app.show("forget",sheetHost.dataIn)
            }
        }
    }
    Component {
        id: forget
        Column {
            spacing: 14
            EText { width: parent.width; text: qsTr("Messages and keys for this chat will be deleted from this device. This cannot be undone.") }
            EButton { width: parent.width; kind: "danger"; text: qsTr("Delete chat"); onClicked: backend.run("forget",{chat:sheetHost.dataIn.id || backend.selected}) }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: rename
        Column {
            spacing: 12
            EField {
                id: title
                width: parent.width; text: sheetHost.chat.name || ""
                maximumLength: 60
                placeholderText: qsTr("Name")
                Component.onCompleted: {forceActiveFocus();selectAll()}
            }
            EButton { width: parent.width; kind: "primary"; text: qsTr("Save"); onClicked: backend.run("rename",{name:title.text}) }
        }
    }
    Component {
        id: groupPicture
        Column {
            spacing: 14
            Avatar {
                anchors.horizontalCenter: parent.horizontalCenter
                size: 88; group: true
                name: sheetHost.chat.name || ""
                emoji: icons.current; photo: icons.photo
            }
            AvatarPicker {
                id: icons
                allowInitial: true; allowPhoto: true
                current: sheetHost.chat.avatar || ""
                photo: sheetHost.chat.photo || ""
                anchors.horizontalCenter: parent.horizontalCenter
            }
            EButton {
                objectName: "saveGroupPicture"
                width: parent.width; kind: "primary"; text: qsTr("Save")
                onClicked: backend.run("groupPicture",{avatar:icons.current,photo:icons.photo})
            }
        }
    }
    Component {
        id: member
        Column {
            spacing: 12
            BotInfo {
                width: parent.width
                visible: !!sheetHost.dataIn.bot
                group: true
                info: sheetHost.dataIn.botInfo || {}
            }
            EText {
                visible: !sheetHost.dataIn.bot
                width: parent.width
                text: qsTr("Only %1 will be able to open this invitation.").arg(sheetHost.dataIn.name || "")
            }
            EButton {
                objectName: "privateInvite"
                visible: !sheetHost.dataIn.bot
                width: parent.width; glyph: "message-square"; kind: "primary"
                text: qsTr("Invite to a private chat")
                enabled: !backend.busy
                onClicked: backend.run("privateInvite",{person:sheetHost.dataIn.person})
            }
            EButton {
                visible: !!sheetHost.chat.admin && !sheetHost.dataIn.bot
                width: parent.width; text: qsTr("Make administrator")
                onClicked: sheetHost.app.show("handOver",sheetHost.dataIn)
            }
            EButton {
                visible: !!sheetHost.chat.admin
                width: parent.width; glyph: "user-minus"; kind: "danger"; text: qsTr("Remove")
                onClicked: sheetHost.app.show("kick",sheetHost.dataIn)
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: kick
        Column {
            spacing: 12
            EText { width: parent.width; text: qsTr("%1 will no longer receive messages from this group.").arg(sheetHost.dataIn.name || "") }
            EButton { width: parent.width; kind: "danger"; text: qsTr("Remove"); onClicked: backend.run("removeMember",{person:sheetHost.dataIn.person}) }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: confirmChange
        Column {
            spacing: 12
            EText {
                width: parent.width
                text: sheetHost.kind === "unlink" ? qsTr("“%1” will stop receiving new messages. Messages already saved there will remain.").arg(sheetHost.dataIn.label || "")
                    : sheetHost.kind === "book" ? qsTr("Send the names, phone numbers and email addresses of your local contacts to “%1”?").arg(sheetHost.dataIn.label || "")
                    : sheetHost.kind === "handOver" ? qsTr("%1 will manage invitations and membership. Existing invitation links will stop working.").arg(sheetHost.dataIn.name || "")
                    : qsTr("You will keep your history and stop receiving new messages.")
            }
            EOption {
                id: leave
                visible: sheetHost.kind === "handOver"
                text: qsTr("Also leave the group")
                toggle: true
                onClicked: on = !on
            }
            EButton {
                width: parent.width
                kind: sheetHost.kind === "book" ? "primary" : "danger"
                enabled: !backend.busy
                text: sheetHost.kind === "book" ? qsTr("Send") : qsTr("Confirm")
                onClicked: backend.run(sheetHost.kind === "book" ? "shareContacts" : sheetHost.kind,
                                       {device:sheetHost.dataIn.id || "",person:sheetHost.dataIn.person || "",value:leave.on})
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: reset
        Column {
            spacing: 12
            EText { width: parent.width; text: qsTr("The current link will stop working. Pending requests will be cleared.") }
            EButton {
                width: parent.width; kind: "danger"; text: qsTr("Reset the link")
                onClicked: { backend.run("resetLink",{value:true,approve:!!sheetHost.chat.approve}); sheetHost.close() }
            }
            EButton {
                width: parent.width; text: qsTr("Delete the link")
                onClicked: { backend.run("resetLink",{value:false}); sheetHost.close() }
            }
        }
    }
    Component {
        id: targetChat
        Column {
            Repeater {
                id: targets
                model: backend.chats.filter(c => c.writable && c.id !== backend.selected && (sheetHost.kind !== "inviteGroup" || !c.group))
                delegate: EOption {
                    required property var modelData
                    enabled: !backend.busy && !backend.transferring
                    text: modelData.name
                    iconText: modelData.avatar || modelData.name.slice(0,1).toUpperCase()
                    photo: modelData.photo || ""
                    onClicked: backend.run(sheetHost.kind === "forward" ? "forward" : "inviteToGroup",{target:modelData.id,uid:sheetHost.dataIn.uid || ""})
                }
            }
            EText { width: parent.width; visible: !targets.count; text: qsTr("No other chats available."); muted: true }
        }
    }
    Component {
        id: password
        Column {
            spacing: 14
            EText { width: parent.width; text: qsTr("Keep your passphrase somewhere safe. Echo cannot recover a lost passphrase."); px: 15; muted: true }
            EField { id: old; visible: !!backend.profile.protected; width: parent.width; placeholderText: qsTr("Current passphrase"); echoMode: TextInput.Password }
            EField { id: fresh; width: parent.width; placeholderText: qsTr("New passphrase"); echoMode: TextInput.Password }
            EField { id: confirm; width: parent.width; placeholderText: qsTr("Repeat passphrase"); echoMode: TextInput.Password }
            EButton {
                width: parent.width; kind: "primary"; text: qsTr("Save")
                enabled: !backend.busy && fresh.text.length > 0 && fresh.text === confirm.text && (!old.visible || !!old.text)
                onClicked: backend.password(old.text,fresh.text)
            }
            EButton {
                width: parent.width; visible: old.visible
                enabled: !backend.busy && !!old.text
                text: qsTr("Remove passphrase"); onClicked: backend.password(old.text,"")
            }
        }
    }
    Component {
        id: contact
        Column {
            spacing: 12
            EField { id: name; width: parent.width; placeholderText: qsTr("Name"); text: sheetHost.dataIn.name || ""; maximumLength: 40 }
            EField { id: phone; width: parent.width; placeholderText: qsTr("Phone"); text: sheetHost.dataIn.phone || ""; maximumLength: 40 }
            EField { id: email; width: parent.width; placeholderText: qsTr("Email"); text: sheetHost.dataIn.email || ""; maximumLength: 250 }
            ContactPicker {
                visible: !sheetHost.dataIn.id
                width: parent.width
                onSelected: contact => {
                    name.text = contact.name
                    phone.text = contact.phone
                    email.text = contact.email
                }
            }
            EButton {
                width: parent.width; text: qsTr("Save"); kind: "primary"; enabled: !!name.text.trim()
                onClicked: backend.run("contact",{contact:sheetHost.dataIn.id || "",name:name.text,phone:phone.text,email:email.text})
            }
            EButton {
                visible: !!sheetHost.dataIn.id; width: parent.width; kind: "danger"; text: qsTr("Delete contact")
                onClicked: backend.run("deleteContact",{contact:sheetHost.dataIn.id})
            }
        }
    }
    Component {
        id: emoji
        Flow {
            spacing: 3
            Repeater {
                model: "😀 😃 😄 😁 😆 😅 😂 🤣 🥲 ☺️ 😊 😇 🙂 🙃 😉 😌 😍 🥰 😘 😋 😛 😜 🤪 🤓 😎 🥳 🤩 🥹 😏 😞 😔 😟 😕 🙁 😣 😖 😫 🥺 😢 😭 😤 😠 😡 🤯 😳 🥵 🥶 😨 😰 😥 🤔 🤗 🫡 🫶 👍 👎 👋 👏 🤝 🙏 💪 👀 ❤️ 🩷 🧡 💛 💚 💙 💜 🖤 🤍 💔 ✨ 🔥 💯 🎉 🎁 🎂 🌻 🌙 ⭐ 🌞 🌧️ 🦊 🐻 🐱 🐶 🐼 🦁 🐸 🐙 🦉 🐝 🚀 🎸 ☕ 🍎 🍕 🍰 ⚽ 🚲 ✈️ ✅".split(" ")
                delegate: AbstractButton {
                    id: emojiButton
                    required property string modelData
                    width: 44; height: 44; hoverEnabled: true
                    Accessible.name: modelData
                    contentItem: EText { text: emojiButton.modelData; horizontalAlignment: Text.AlignHCenter; px: 24; font.family: "Noto Color Emoji" }
                    background: Rectangle { color: emojiButton.hovered || emojiButton.visualFocus ? look.colors.primarySoft : "transparent"; radius: 22 }
                    onClicked: { sheetHost.app.insertEmoji(modelData); sheetHost.close() }
                }
            }
        }
    }
    Component {
        id: attach
        Column {
            EOption {
                glyph: "paperclip"; text: qsTr("File or photo")
                onClicked: { backend.chooseFile(sheetHost.dataIn.caption || ""); sheetHost.close() }
            }
            EOption { glyph: "chart-bar"; text: qsTr("New poll"); onClicked: sheetHost.app.show("poll") }
            EOption { glyph: "map-pin"; text: qsTr("Location"); onClicked: sheetHost.app.show("location") }
            EOption { glyph: "banknote"; text: qsTr("Request money"); onClicked: sheetHost.app.show("payment") }
            EOption {
                glyph: "calendar-clock"; text: qsTr("Schedule message")
                onClicked: sheetHost.app.show("schedule",{text:sheetHost.dataIn.caption || ""})
            }
        }
    }
    Component { id: payment; PaymentSheet { message: sheetHost.dataIn } }
    Component { id: locationSheet; LocationSheet { message: sheetHost.dataIn } }
    Component {
        id: poll
        Column {
            id: pollBody
            spacing: 10
            property bool multi: false
            property int fields: 2
            EField { id: question; width: parent.width; placeholderText: qsTr("Question"); maximumLength: 300 }
            Repeater {
                id: options
                model: 10
                delegate: EField {
                    required property int index
                    objectName: "choice"+index
                    visible: index < pollBody.fields
                    width: parent.width
                    placeholderText: qsTr("Option %1").arg(index+1)
                    maximumLength: 80
                }
            }
            EButton {
                visible: pollBody.fields < 10; glyph: "plus"; text: qsTr("Add option")
                onClicked: { pollBody.fields++; options.itemAt(pollBody.fields-1).forceActiveFocus() }
            }
            EOption {
                text: qsTr("Allow multiple answers"); compact: true
                toggle: true; on: pollBody.multi
                onClicked: pollBody.multi = !pollBody.multi
            }
            EButton {
                width: parent.width; kind: "primary"; text: qsTr("Send poll")
                onClicked: {
                    const choices = []
                    for (let i=0;i<pollBody.fields;i++) {
                        const option = (options.itemAt(i) as EField).text.trim()
                        if (option) choices.push(option)
                    }
                    if (choices.length < 2 || !question.text.trim()) sheetHost.app.toast(qsTr("Enter a question and at least two answers."))
                    else backend.run("poll",{text:question.text.trim(),options:choices,multi:pollBody.multi})
                }
            }
        }
    }
    Component {
        id: schedule
        Column {
            spacing: 12
            EArea { id: scheduledText; width: parent.width; placeholderText: qsTr("Message"); text: sheetHost.dataIn.text || "" }
            EField {
                id: dateField
                width: parent.width; placeholderText: "YYYY-MM-DD"
                text: Qt.formatDate(new Date(Date.now()+3600000),"yyyy-MM-dd")
            }
            EField {
                id: timeField
                width: parent.width; placeholderText: "HH:mm"
                text: Qt.formatTime(new Date(Date.now()+3600000),"hh:mm")
            }
            EText { width: parent.width; muted: true; px: 15; text: qsTr("Echo will send the message at the selected local time or when this chat is next active.") }
            EButton {
                width: parent.width; kind: "primary"; text: qsTr("Schedule")
                enabled: !!scheduledText.text.trim() && !backend.busy
                onClicked: {
                    const stamp = Date.fromLocaleString(Qt.locale("C"),dateField.text+" "+timeField.text,"yyyy-MM-dd hh:mm")
                    if (!isFinite(stamp.getTime()) || stamp.getTime() <= Date.now()) sheetHost.app.toast(qsTr("Pick a time in the future."))
                    else backend.run("schedule",{text:scheduledText.text,at:stamp.getTime()})
                }
            }
        }
    }
    Component {
        id: scheduled
        Column {
            spacing: 12
            EText { width: parent.width; text: sheetHost.dataIn.text || "" }
            EButton {
                visible: !!sheetHost.chat.writable
                width: parent.width; kind: "primary"; text: qsTr("Send now")
                onClicked: { backend.run("cancelSchedule",{uid:sheetHost.dataIn.id,value:true}); sheetHost.close() }
            }
            EButton {
                width: parent.width; text: qsTr("Cancel scheduled message")
                onClicked: { backend.run("cancelSchedule",{uid:sheetHost.dataIn.id,value:false}); sheetHost.close() }
            }
        }
    }
    Component {
        id: postSheet
        PostSheet { host: sheetHost }
    }
    Component {
        id: removePost
        Column {
            spacing: 12
            EButton {
                width: parent.width; kind: "danger"; text: qsTr("Delete for everyone")
                onClicked: backend.run("control",{chat:sheetHost.dataIn.chat,uid:sheetHost.dataIn.uid,kind:"post-del",value:sheetHost.dataIn.replyId || null})
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
    Component {
        id: upload
        Column {
            spacing: 14
            EText { width: parent.width; text: sheetHost.dataIn.name || ""; strong: true }
            EText { width: parent.width; text: Qt.locale().formattedDataSize(sheetHost.dataIn.size || 0); px: 14; muted: true }
            EField { id: caption; width: parent.width; maximumLength: 4000; placeholderText: qsTr("Caption (optional)"); text: sheetHost.dataIn.caption || "" }
            EButton {
                width: parent.width; kind: "primary"; glyph: "send-horizontal"
                enabled: !backend.transferring
                text: backend.transferring ? qsTr("Uploading…") : qsTr("Send")
                onClicked: backend.sendFile(caption.text)
            }
        }
    }
    Component {
        id: attachment
        Column {
            id: viewer
            spacing: 12
            property var meta: sheetHost.dataIn.file || {}
            property bool video: ["video/mp4","video/webm","video/quicktime"].includes(meta.mime)
            function duration(ms) {
                const seconds = Math.max(0,Math.floor(ms/1000))
                return Math.floor(seconds/60) + ":" + String(seconds%60).padStart(2,"0")
            }
            Component.onDestruction: {
                backend.closePreview()
                backend.media.display(null)
            }
            EText { width: parent.width; text: parent.meta.name || ""; strong: true }
            EText { width: parent.width; text: Qt.locale().formattedDataSize(parent.meta.size || 0); px: 14; muted: true }
            Image {
                width: parent.width
                height: visible ? Math.min(400,Math.max(160,implicitHeight)) : 0
                fillMode: Image.PreserveAspectFit
                visible: !!backend.media.image
                source: backend.media.image
                cache: false
            }
            VideoOutput {
                visible: viewer.video && backend.media.loaded
                width: parent.width
                height: visible ? Math.min(width*0.75,346) : 0
                fillMode: VideoOutput.PreserveAspectFit
                Component.onCompleted: backend.media.display(videoSink)
            }
            Row {
                visible: backend.media.loaded
                width: parent.width
                spacing: 6
                EIconButton {
                    id: toggle
                    glyph: backend.media.playing ? "pause" : "play"
                    label: backend.media.playing ? qsTr("Pause") : qsTr("Play")
                    onClicked: backend.media.toggle()
                }
                Slider {
                    width: Math.max(40,parent.width-toggle.width-timeLabel.width-12)
                    anchors.verticalCenter: parent.verticalCenter
                    Accessible.name: qsTr("Playback position")
                    from: 0; to: Math.max(1,backend.media.length)
                    value: backend.media.elapsed
                    onMoved: backend.media.seek(Math.round(value))
                }
                EText {
                    id: timeLabel; px: 13
                    anchors.verticalCenter: parent.verticalCenter
                    text: viewer.duration(backend.media.elapsed) + " / " + viewer.duration(backend.media.length)
                }
            }
            EButton {
                visible: (viewer.video || /^(image|audio)\//.test(viewer.meta.mime || "")) && !backend.media.loaded && !backend.media.image
                width: parent.width; kind: "primary"; enabled: !backend.transferring
                text: backend.transferring ? qsTr("Downloading…") : viewer.video || viewer.meta.voice ? qsTr("Play") : qsTr("Preview")
                onClicked: backend.receiveFile(sheetHost.dataIn.uid,"",true,sheetHost.dataIn.chat || "")
            }
            EButton {
                width: parent.width; enabled: !backend.transferring
                text: qsTr("Save file")
                onClicked: backend.receiveFile(sheetHost.dataIn.uid,parent.meta.name || "",false,sheetHost.dataIn.chat || "")
            }
        }
    }
    Component {
        id: voice
        Column {
            spacing: 12
            Component.onDestruction: backend.media.finish(false)
            EIconButton {
                size: 76; iconSize: 34
                anchors.horizontalCenter: parent.horizontalCenter
                glyph: backend.media.recording ? "square" : "mic"
                fill: backend.media.recording ? look.colors.danger : look.colors.primarySoft
                tint: backend.media.recording ? look.colors.bg : look.colors.onPrimarySoft
                label: backend.media.recording ? qsTr("Stop") : qsTr("Record")
                enabled: !backend.transferring && !backend.media.recorded
                onClicked: backend.media.recording ? backend.media.endRecording() : backend.media.record(sheetHost.chat.id)
            }
            EText {
                anchors.horizontalCenter: parent.horizontalCenter
                text: Math.floor(backend.media.duration/60) + ":" + (backend.media.duration%60).toString().padStart(2,"0")
                strong: true; px: 24
            }
            EButton {
                width: parent.width; kind: "primary"
                enabled: !backend.transferring
                text: backend.transferring ? qsTr("Uploading…") : backend.media.recording || backend.media.recorded ? qsTr("Send voice message") : qsTr("Record")
                onClicked: backend.media.recording || backend.media.recorded ? backend.media.finish(true) : backend.media.record(sheetHost.chat.id)
            }
            EButton { width: parent.width; text: qsTr("Cancel"); onClicked: sheetHost.close() }
        }
    }
}
