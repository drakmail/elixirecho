import QtQuick
import QtQuick.Controls

Item {
    id: row
    property var app: ApplicationWindow.window
    required property var message
    required property var before
    required property var chat
    required property var colors
    required property real inner
    property bool highlighted
    readonly property bool mine: !!message.mine
    readonly property bool failed: mine && (message.status === "failed" || message.status === "undelivered")
    readonly property bool canRetry: failed && !!chat.writable && !message.type &&
                                     message.uid.startsWith(chat.leaf+":") &&
                                     !!message.expiresIn === !!chat.prefs?.strict?.active
    readonly property real previousTime: before.ts || chat.created || 0
    readonly property bool differentDay: !!previousTime && new Date(message.ts).toDateString() !== new Date(previousTime).toDateString()
    readonly property bool first: before.author !== message.author || differentDay || message.ts-before.ts > 300000
    readonly property bool showSender: !!chat.group && first && !mine
    readonly property bool mentioned: !mine && !!chat.group && !!message.mn?.includes(chat.me)
    readonly property bool rtl: translator.rtl
    readonly property color ink: mine ? colors.onBubbleMine : colors.onBubbleTheirs
    readonly property color sub: mine ? colors.bubbleMineMeta : colors.bubbleTheirsMeta
    readonly property bool plain: !message.reply && !message.type && !message.deleted
    readonly property var reactions: Object.values(message.reactions || {})
    readonly property bool compact: width < 540
    readonly property real cap: Math.max(142, inner - (compact ? 0 : more.width + 4))
    readonly property real inset: (width - inner)/2
    readonly property bool inlineTime: plain && !failed && copyText.implicitWidth+metadata.width+40 < cap && !copyText.content.includes("\n")
    required property var quote
    signal jumpTo(string uid)
    implicitHeight: bubble.y + bubble.height + (chips.visible ? chips.height-4 : 0) + 2
    height: implicitHeight
    function actions() { row.app.show("message",row.message) }
    function react(emoji) {
        backend.run("control",{kind:"react",uid:message.uid,value:message.reactions?.[chat.me] === emoji ? null : emoji})
    }
    Rectangle {
        id: day
        objectName: "messageDay"
        visible: row.differentDay
        y: 14
        anchors.horizontalCenter: parent.horizontalCenter
        width: dayTitle.width+20; height: dayTitle.height+6
        color: look.colors.surface2; radius: 12
        EText { id: dayTitle; anchors.centerIn: parent; px: 13; text: backend.when(row.message.ts,true) }
    }
    Rectangle {
        id: bubble
        objectName: "bubble"
        y: row.differentDay ? day.height+28 : row.first ? 8 : 0
        x: row.mine !== row.rtl ? parent.width-row.inset-width : row.inset
        width: Math.min(row.cap,Math.max(96, row.showSender ? author.implicitWidth+28 : 0,
                         !row.plain && !row.message.deleted ? Math.min(350,row.cap) : 0,
                         row.failed ? 248 : 0, metadata.width+28, copyText.implicitWidth+28+(row.inlineTime ? metadata.width+12 : 0)))
        height: body.implicitHeight + 18 + (row.inlineTime ? 0 : metadata.height+2)
        radius: 22
        bottomRightRadius: row.mine !== row.rtl ? 6 : 22
        bottomLeftRadius: row.mine !== row.rtl ? 22 : 6
        color: row.mine ? row.colors.bubbleMine : row.colors.bubbleTheirs
        border.width: row.highlighted || row.mentioned ? 2 : 0
        border.color: row.colors.primary
        Column {
            id: body
            x: 14; y: 9
            width: parent.width-28
            spacing: 4
            EText {
                id: author
                visible: row.showSender
                width: parent.width
                single: true
                color: row.colors["name"+look.avatarIndex(text)]
                text: (row.message.sender || "") + (row.chat.people?.some(p => p.bot && p.person === row.message.author) ? " · " + qsTr("Bot") : "")
                px: 14; strong: true
            }
            Rectangle {
                visible: !!row.message.reply
                color: Qt.alpha(row.ink,0.08)
                radius: 12
                width: parent.width
                height: quoteBody.height + 12
                Column {
                    id: quoteBody
                    x: 10; y: 6; width: parent.width-20
                    EText { text: row.quote.sender || qsTr("Reply"); px: 14; strong: true; color: row.ink }
                    EText {
                        width: parent.width
                        single: true; px: 14; color: row.sub
                        text: row.quote.deleted ? qsTr("Message deleted") : row.quote.text || row.quote.file?.name || "…"
                    }
                }
                TapHandler { onTapped: row.jumpTo(row.message.reply) }
            }
            LinkedText {
                id: copyText
                allowLinks: !row.chat.paused
                objectName: linked ? "linkedBubble" : "bubbleText"
                anchors.left: parent.left
                width: Math.max(1,parent.width - (row.inlineTime ? metadata.width+12 : 0))
                content: row.message.deleted ? qsTr("Message deleted") : row.message.text || ""
                visible: text !== ""
                strong: row.message.type === "poll"
                color: row.message.deleted ? row.sub : row.ink
                font.italic: !!row.message.deleted
            }
            Loader {
                width: parent.width
                active: row.message.type === "poll" && !row.message.deleted
                visible: active
                sourceComponent: Poll {
                    message: row.message
                    self: row.chat.me || ""
                    enabled: !!row.chat.writable && !row.message.closed
                    ink: row.ink
                    sub: row.sub
                }
            }
            EButton {
                visible: (row.message.type === "group-invite" || row.message.type === "dm-invite") && !row.message.deleted
                enabled: !row.chat.paused
                width: parent.width
                colors: row.colors
                glyph: row.message.type === "dm-invite" ? "message-square" : "users"
                kind: "primary"
                text: row.message.type === "dm-invite" ? qsTr("Private chat invitation") : qsTr("View invitation")
                onClicked: backend.run("inspect",{text:row.message.invite})
            }
            Loader {
                active: !!row.message.pay && !row.message.deleted
                visible: active
                width: parent.width
                sourceComponent: Column {
                spacing: 4
                EText { width: parent.width; text: backend.amount(row.message.pay?.amt || 0); strong: true; color: row.ink; px: 23 }
                EText { width: parent.width; text: row.message.pay?.why || row.message.pay?.name || ""; color: row.ink }
                EButton {
                    objectName: "paymentCard"
                    width: parent.width; glyph: "banknote"; colors: row.colors
                    text: row.message.pay?.st === "done" ? qsTr("Settled") : row.message.pay?.st === "cancel" ? qsTr("Cancelled") : qsTr("Payment request")
                    onClicked: row.app.show("payment",row.message)
                }
                }
            }
            Loader {
                active: !!row.message.loc && !row.message.deleted
                visible: active
                width: parent.width
                sourceComponent: Column {
                id: pin
                spacing: 4
                property double now: Date.now()
                Timer {
                    interval: 10000; repeat: true
                    running: pin.visible && row.message.loc?.until > pin.now
                    onTriggered: pin.now = Date.now()
                }
                EText {
                    width: parent.width
                    text: (row.message.loc?.lat || 0).toFixed(6) + ", " + (row.message.loc?.lon || 0).toFixed(6)
                    color: row.ink; strong: true
                }
                EButton {
                    objectName: "locationCard"
                    width: parent.width; glyph: "map-pin"; colors: row.colors
                    text: row.message.loc?.until > pin.now ? qsTr("Live until %1").arg(backend.when(row.message.loc.until)) : qsTr("Location")
                    onClicked: row.app.show("location",row.message)
                }
                }
            }
            Image {
                visible: !!row.message.thumb
                source: row.message.thumb || ""
                width: parent.width
                sourceSize: Qt.size(320,220)
                height: Math.min(220,implicitHeight)
                fillMode: Image.PreserveAspectFit
                cache: false
                TapHandler { enabled: !row.chat.paused; onTapped: row.app.show("attachment",row.message) }
            }
            EButton {
                visible: row.message.type === "file" && !row.message.deleted
                enabled: !row.chat.paused
                width: parent.width
                colors: row.colors
                glyph: row.message.file?.voice ? "play" : "file"
                kind: "quiet"
                text: row.message.file?.voice ? qsTr("Voice message") : row.message.file?.name || ""
                onClicked: row.app.show("attachment",row.message)
            }
            Repeater {
                model: row.message.buttons || []
                delegate: EButton {
                    required property var modelData
                    width: parent.width
                    colors: row.colors
                    text: modelData[0]
                    enabled: !!row.chat.writable && !backend.busy
                    glyph: row.message.pressed === modelData[1] ? "check" : ""
                    onClicked: backend.run("control",{uid:row.message.uid,kind:"press",value:modelData[1]})
                }
            }
            AbstractButton {
                id: retry
                visible: row.failed
                width: parent.width
                enabled: row.canRetry && !backend.busy
                text: row.canRetry ? qsTr("Not delivered. Send again") : qsTr("Not delivered")
                Accessible.name: text
                contentItem: EText {
                    text: retry.text
                    color: row.ink
                    strong: true
                    px: 14
                    font.underline: row.canRetry
                }
                onClicked: backend.run("control",{kind:"resend",uid:row.message.uid})
            }
        }
        Row {
            id: metadata
            objectName: "bubbleMetadata"
            anchors.right: parent.right
            anchors.rightMargin: 14
            anchors.bottom: parent.bottom
            anchors.bottomMargin: 8
            spacing: 4
            EIcon { visible: !!row.message.forwarded; glyph: "forward"; size: 14; tint: row.sub; anchors.verticalCenter: parent.verticalCenter }
            EIcon { visible: !!row.message.expiresIn; glyph: "timer"; size: 14; tint: row.sub; anchors.verticalCenter: parent.verticalCenter }
            EText { visible: !!row.message.editedAt; text: qsTr("Edited"); px: 12; color: row.sub }
            EText { text: backend.when(row.message.ts || 0); px: 12; color: row.sub }
            EIcon {
                visible: row.mine && !row.message.deleted
                anchors.verticalCenter: parent.verticalCenter
                size: 16
                glyph: row.failed ? "triangle-alert" :
                       row.message.status === "queued" ? "seal-ring" : row.message.status === "link" ? "link" :
                       row.message.delivery ? "check-check" : "check"
                tint: row.failed ? row.colors.danger : row.message.delivery === "r" ? row.colors.tickRead : row.sub
            }
        }
        HoverHandler { id: hover }
        TapHandler {
            acceptedButtons: Qt.RightButton
            onTapped: row.actions()
        }
        TapHandler {
            onLongPressed: row.actions()
            onDoubleTapped: if (row.chat.writable && !row.message.deleted && row.message.type !== "dm-invite") row.react("❤️")
            onTapped: point => {
                if (!row.compact || row.message.type) return
                const position = copyText.mapFromItem(bubble,point.position)
                if (!copyText.linkAt(position.x,position.y)) row.actions()
            }
        }
    }
    EIconButton {
        id: more
        visible: !row.compact && (hover.hovered || hovered || handleArea.hovered || visualFocus)
        glyph: "ellipsis"; size: 34; iconSize: 19
        label: qsTr("Message actions")
        x: row.mine !== row.rtl ? bubble.x-width-4 : bubble.x+bubble.width+4
        y: bubble.y + Math.min(12,(bubble.height-height)/2)
        fill: look.colors.surface
        onClicked: row.actions()
        HoverHandler { id: handleArea; margin: 8 }
    }
    Rectangle {
        id: chips
        visible: row.reactions.length > 0
        x: row.mine !== row.rtl ? bubble.x + bubble.width-width-8 : bubble.x+8
        y: bubble.y+bubble.height-4
        width: reactionText.width + 18
        height: 28
        color: look.colors.surface; radius: 14
        EText {
            id: reactionText
            anchors.centerIn: parent
            // A lone emoji sits slightly higher than one sharing a line with the count.
            anchors.verticalCenterOffset: row.reactions.length === 1 ? 0.5 : 0
            px: 14
            lineHeightMode: Text.ProportionalHeight
            lineHeight: 1
            text: row.reactions.filter((v,i,a) => a.indexOf(v) === i).join(" ") + (row.reactions.length > 1 ? " "+row.reactions.length : "")
        }
        TapHandler { onTapped: row.actions() }
    }
}
