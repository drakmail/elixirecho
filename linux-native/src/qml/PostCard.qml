import QtQuick
import QtQuick.Controls

ECard {
    id: card
    objectName: "postCard"
    required property var post
    required property var group
    required property var catalog
    property var app: ApplicationWindow.window
    property bool unfolded: false
    property bool choosing: false
    readonly property bool folded: !!post.folded && !unfolded && !post.reports?.length
    readonly property var member: group.people?.find(p => p.person === post.author) || ({})
    readonly property string ownTake: post.takes?.[group.me] || ""
    readonly property bool compact: width < 470 || look.scale > 1.15
    readonly property var takes: Object.entries(post.takes || {}).filter(([who,word]) =>
        who === group.me || (word !== "aggressive" && word !== "dubious"))
    inset: compact ? 14 : 20
    spacing: 12
    function act(kind,value) { backend.run("control",{chat:post.chat,uid:post.uid,kind:kind,value:value}) }
    EOption {
        visible: card.folded
        text: qsTr("Marked as %1").arg(card.catalog.word(card.post.folded)[2])
        hint: qsTr("Show post")
        glyph: "eye"
        onClicked: card.unfolded = true
    }
    Column {
        visible: !card.folded
        width: parent.width
        spacing: 12
        Column {
            visible: !!card.post.reports?.length
            width: parent.width
            spacing: 6
            EText { width: parent.width; text: qsTr("Reports for the administrator"); strong: true; color: look.colors.danger }
            Repeater {
                model: card.post.reports || []
                delegate: EText {
                    required property var modelData
                    width: parent.width
                    text: modelData.name + " · " + card.catalog.reason(modelData.r)
                    px: 15
                }
            }
            Row {
                width: parent.width
                spacing: 8
                EButton { width: (parent.width-8)/2; text: qsTr("Delete"); kind: "danger"; onClicked: card.app.show("removePost",card.post) }
                EButton { width: (parent.width-8)/2; text: qsTr("Dismiss reports"); onClicked: card.act("dismissReports",null) }
            }
        }
        EText {
            visible: !!card.post.share
            width: parent.width; px: 14; muted: true
            text: qsTr("Shared by %1, written by %2").arg(card.post.sender).arg(card.post.share?.n || "")
        }
        Row {
            width: parent.width; spacing: 10
            Avatar { name: card.post.sender || "?"; size: 42; emoji: card.member.avatar || ""; photo: card.member.photo || "" }
            Column {
                width: Math.max(10,parent.width-42-30-typeLabel.width-options.width)
                anchors.verticalCenter: parent.verticalCenter
                EText { width: parent.width; text: card.post.sender; strong: true; single: true }
                EText { width: parent.width; text: card.post.groupName + " · " + backend.when(card.post.ts,true); px: 14; muted: true; single: true }
                TapHandler { onTapped: card.app.openChat(card.post.chat) }
            }
            PostTag { id: typeLabel; enabled: false; category: card.catalog.type(card.post.category); iconOnly: card.compact; anchors.verticalCenter: parent.verticalCenter }
            EIconButton {
                id: options; objectName: "postMenu"
                glyph: "ellipsis"; label: qsTr("Post actions")
                onClicked: card.app.show("postMenu",card.post)
            }
        }
        LinkedText { visible: !!card.post.text; width: parent.width; content: card.post.text || "" }
        Image {
            visible: !!card.post.thumb
            width: parent.width
            height: visible ? Math.min(340,width*0.64) : 0
            fillMode: Image.PreserveAspectFit
            cache: false
            source: card.post.thumb || ""
            sourceSize: Qt.size(480,480)
            TapHandler { onTapped: card.app.show("attachment",card.post) }
        }
        EButton {
            visible: !!card.post.file
            width: parent.width
            glyph: "image"; text: qsTr("View photo")
            onClicked: card.app.show("attachment",card.post)
        }
        EText {
            visible: card.post.status === "queued" || card.post.status === "failed"
            text: card.post.status === "failed" ? qsTr("Not delivered") : qsTr("Sending…")
            width: parent.width; px: 14; muted: true
        }
        Repeater {
            model: card.takes
            delegate: EText {
                required property var modelData
                property var take: card.catalog.word(modelData[1])
                width: parent.width; px: 14; muted: true
                text: take[1] + " " + take[2] + " · " + (modelData[0] === card.group.me ? qsTr("You") : card.post.takeHistory?.[modelData[0]]?.name || "?")
            }
        }
        Flow {
            visible: card.choosing
            width: parent.width; spacing: 6
            Repeater {
                model: card.catalog.words
                delegate: EButton {
                    required property var modelData
                    readonly property bool chosen: card.ownTake === modelData[0]
                    px: 14; buttonHeight: 36
                    width: Math.min(implicitWidth,parent.width)
                    text: modelData[1] + " " + modelData[2]
                    kind: chosen ? "primary" : "soft"
                    onClicked: { card.choosing = false; card.act("post-take",chosen ? null : modelData[0]) }
                }
            }
        }
        Repeater {
            model: (card.post.replies || []).slice(-3)
            delegate: ECard {
                required property var modelData
                width: parent.width
                inset: 12; radius: 18; spacing: 2
                color: look.colors.surface2
                EText { width: parent.width; strong: true; px: 14; text: modelData.sender }
                LinkedText { width: parent.width; px: 15; content: modelData.text; maximumLineCount: 3; elide: Text.ElideRight }
                TapHandler { onTapped: card.app.show("postReplies",card.post) }
            }
        }
        Row {
            id: actions
            spacing: 6
            width: parent.width
            readonly property int buttons: (opinion.visible ? 1 : 0) + 1 + (share.visible ? 1 : 0)
            readonly property real span: (width-spacing*(buttons-1))/buttons
            EButton {
                id: opinion
                visible: !card.post.mine
                width: actions.span; px: 15; buttonHeight: 42
                kind: card.ownTake || card.choosing ? "soft" : "quiet"
                text: card.catalog.word(card.ownTake)[1] + (card.compact ? "" : " " + qsTr("Opinion"))
                Accessible.name: qsTr("Opinion")
                onClicked: card.choosing = !card.choosing
            }
            EButton {
                objectName: "replyPost"
                width: actions.span; kind: "quiet"; px: 15; buttonHeight: 42
                text: card.compact ? String(card.post.replies?.length || "") : qsTr("Replies") + " · " + (card.post.replies?.length || 0)
                glyph: "message-square"; Accessible.name: qsTr("Replies")
                onClicked: card.app.show("postReplies",card.post)
            }
            EButton {
                id: share
                visible: !!card.post.canShare
                width: actions.span; kind: "quiet"; px: 15; buttonHeight: 42
                text: card.compact ? "" : qsTr("Share"); glyph: "forward"; Accessible.name: qsTr("Share")
                onClicked: card.app.show("sharePost",card.post)
            }
        }
    }
}
